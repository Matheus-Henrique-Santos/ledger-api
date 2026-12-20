package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Sem o profile dev (como em produção), a chave pública de desenvolvimento não autentica nem pode ser criada. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class DevKeyOutsideDevIT {

    private static final String DEV_KEY = "lg_dev_matheus_123";

    @Value("${local.server.port}")
    int port;

    @Autowired
    ApiClientService clients;

    @Autowired
    JdbcClient jdbc;

    @Test
    void devKeyRestoredFromADevDatabaseIsRejected() throws Exception {
        // Banco restaurado de desenvolvimento: a chave existe, ativa e admin.
        UUID clientId = UUID.randomUUID();
        jdbc.sql("INSERT INTO api_clients (id, name, active, created_at) VALUES (?, 'Matheus', true, now())")
            .param(clientId)
            .update();
        jdbc.sql("INSERT INTO api_keys (id, client_id, name, key_hash, admin, created_at) VALUES (?, ?, 'principal', ?, true, now())")
            .params(UUID.randomUUID(), clientId, sha256(DEV_KEY))
            .update();

        assertThat(clients.authenticate(DEV_KEY)).isEmpty();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/reconciliation"))
                    .header("Authorization", "Bearer " + DEV_KEY).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(401);
        }
        // Chaves normais seguem funcionando.
        assertThat(clients.authenticate(clients.register("Banco C", true).apiKey())).isPresent();
    }

    @Test
    void devKeyCannotBeSeededOutsideDev() {
        assertThatThrownBy(() -> clients.ensure("Matheus", "lg_dev_outra_chave_123", true))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("profile dev");
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
