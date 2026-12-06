package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class LedgerApplicationIT {

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ApiClientService clients;

    /** Cliente de API (admin) novo a cada teste; as contas criadas pertencem a ele. */
    Caller caller;
    String bearer;

    @BeforeEach
    void registerApiClient() {
        ApiClientService.Issued issued = clients.register("teste", true);
        caller = issued.caller();
        bearer = "Bearer " + issued.apiKey();
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", bearer).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void migrationsRunOnStartup() {
        String currency = jdbc.sql("SELECT value FROM ledger_info WHERE key = 'currency'")
            .query(String.class)
            .single();
        assertThat(currency).isEqualTo("BRL");
    }

    @Test
    void readinessIncludesDatabase() throws Exception {
        HttpResponse<String> response = get("/actuator/health/readiness");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"").contains("\"db\"");
    }

    @Test
    void livenessIsUp() throws Exception {
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
    }

    @Test
    void unknownRouteReturnsProblemDetails() throws Exception {
        HttpResponse<String> response = get("/v1/nao-existe");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
            type -> assertThat(type).startsWith("application/problem+json"));
    }
}
