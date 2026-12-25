package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.application.ApiClientService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Rastreio W3C e métricas com a aplicação subida como em produção (profile metrics), fora do @SpringBootTest:
 * o teste do Spring desliga tracing e exportação de métricas, e aqui é exatamente isso que se quer ver.
 * Sem o @SpringBootTest, o component scan acharia as @TestConfiguration dos outros testes (relógios, containers
 * com @ServiceConnection): o filtro abaixo faz o papel do filtro de testes do Spring.
 */
@ExtendWith(OutputCaptureExtension.class)
class ApiObservabilityIT {

    private static final String SETTLEMENT = "00000000-0000-0000-0000-000000000001";
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

    static PostgreSQLContainer postgres;
    static ConfigurableApplicationContext app;
    static int apiPort;
    static int managementPort;
    static String admin;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer("postgres:17-alpine");
        postgres.start();
        // Argumentos de linha de comando: ganham do application.yml e do profile, como no container.
        app = new SpringApplicationBuilder(LedgerApplication.class)
            .profiles("metrics")
            .initializers(context -> context.getBeanFactory().registerSingleton("ignoreTestConfigurations",
                new IgnoreTestConfigurations()))
            .run("--server.port=0", "--management.server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword());
        apiPort = app.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        managementPort = app.getEnvironment().getRequiredProperty("local.management.port", Integer.class);
        admin = app.getBean(ApiClientService.class).register("Banco Observado", true).apiKey();
    }

    /** Mesmo efeito do filtro do @SpringBootTest: @TestConfiguration (inclusive aninhada) fora do scan. */
    static final class IgnoreTestConfigurations extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
            return reader.getAnnotationMetadata().isAnnotated(TestConfiguration.class.getName());
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IgnoreTestConfigurations;
        }

        @Override
        public int hashCode() {
            return IgnoreTestConfigurations.class.hashCode();
        }
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static HttpResponse<String> call(int port, String method, String path, String key, String json,
                                             Map<String, String> headers) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
            if (key != null) {
                request.header("Authorization", "Bearer " + key);
            }
            headers.forEach(request::header);
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String idOf(HttpResponse<String> response) {
        Matcher matcher = ID.matcher(response.body());
        assertThat(matcher.find()).as("id em %s", response.body()).isTrue();
        return matcher.group(1);
    }

    private static String openAccount(String name, String document) throws Exception {
        return idOf(call(apiPort, "POST", "/v1/accounts", admin,
            "{\"holderName\":\"" + name + "\",\"document\":\"" + document + "\"}", Map.of()));
    }

    @Test
    void traceparentOfTheCallerReachesTheLogAndTheOutbox(CapturedOutput output) throws Exception {
        String ana = openAccount("Ana", "529.982.247-25");
        String bia = openAccount("Bia", "11.222.333/0001-81");
        HttpResponse<String> deposit = call(apiPort, "POST", "/v1/entries", admin, """
            {"description":"Deposito","postings":[{"accountId":"%s","direction":"DEBIT","amountCents":1000},
            {"accountId":"%s","direction":"CREDIT","amountCents":1000}]}""".formatted(SETTLEMENT, ana), Map.of());
        assertThat(deposit.statusCode()).as(deposit.body()).isEqualTo(201);

        HttpResponse<String> transfer = call(apiPort, "POST", "/v1/transfers", admin, """
            {"fromAccountId":"%s","toAccountId":"%s","amountCents":250,"description":"Pix"}""".formatted(ana, bia),
            Map.of("Idempotency-Key", "obs-" + UUID.randomUUID(), "traceparent", PARENT));
        assertThat(transfer.statusCode()).isEqualTo(201);
        String transferId = idOf(transfer);

        // Filtra só pelo id (sem o texto acentuado, que depende do charset do console).
        assertThat(output.getAll().lines().filter(line -> line.contains(transferId) && line.contains("trace_id=")))
            .singleElement().asString().contains("trace_id=" + TRACE_ID).doesNotContain("span_id=00f067aa0ba902b7");

        String recorded = app.getBean(JdbcClient.class)
            .sql("SELECT traceparent FROM outbox_events WHERE aggregate_id = CAST(:id AS uuid)")
            .param("id", transferId).query(String.class).single();
        // Mesmo trace, span novo (o do servidor), amostrado como veio.
        assertThat(recorded).matches("00-" + TRACE_ID + "-[0-9a-f]{16}-01").doesNotContain("00f067aa0ba902b7");
    }

    @Test
    void metricsOnlyOnTheManagementPortAndWithoutAccountOrClient() throws Exception {
        String ana = openAccount("Caio", "529.982.247-25");
        String bia = openAccount("Duda", "11.222.333/0001-81");
        HttpResponse<String> refused = call(apiPort, "POST", "/v1/transfers", admin, """
            {"fromAccountId":"%s","toAccountId":"%s","amountCents":2000,"description":"Sem saldo"}""".formatted(ana, bia),
            Map.of("Idempotency-Key", "obs-" + UUID.randomUUID()));
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).contains("insufficient_funds");

        // Na porta da API não há actuator além de /livez e /readyz (nem com chave admin).
        assertThat(call(apiPort, "GET", "/actuator/prometheus", admin, null, Map.of()).statusCode()).isEqualTo(404);
        assertThat(call(apiPort, "GET", "/readyz", null, null, Map.of()).statusCode()).isEqualTo(200);
        assertThat(call(apiPort, "GET", "/livez", null, null, Map.of()).statusCode()).isEqualTo(200);
        // Na porta de gestão só saúde, info e Prometheus ficam abertos; o resto é recusado mesmo se exposto.
        assertThat(call(managementPort, "GET", "/actuator/health/readiness", null, null, Map.of()).statusCode())
            .isEqualTo(200);
        assertThat(call(managementPort, "GET", "/actuator/env", null, null, Map.of()).statusCode()).isIn(401, 403);

        HttpResponse<String> scrape = call(managementPort, "GET", "/actuator/prometheus", null, null, Map.of());
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body())
            .contains("ledger_operations_total{operation=\"transfer\",result=\"insufficient_funds\"}")
            .contains("ledger_outbox_events{state=\"pending\"}")
            .contains("ledger_operations_total{operation=\"reversal\",result=\"posted\"} 0.0")
            .contains("ledger_outbox_queue_up 1.0")
            .contains("ledger_outbox_oldest_pending_seconds")
            .containsPattern("http_server_requests_seconds_bucket\\{[^}]*uri=\"/v1/transfers\"")
            .doesNotContain(ana).doesNotContain(bia).doesNotContain("Banco Observado").doesNotContain("lg_");
    }
}
