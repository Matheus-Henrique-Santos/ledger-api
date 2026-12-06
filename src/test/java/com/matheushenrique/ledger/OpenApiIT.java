package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** O contrato e a Swagger UI são públicos e descrevem todas as rotas e a autenticação Bearer. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class OpenApiIT {

    @Value("${local.server.port}")
    int port;

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void openApiDocumentListsRoutesAndBearerScheme() throws Exception {
        HttpResponse<String> docs = get("/v3/api-docs");
        assertThat(docs.statusCode()).isEqualTo(200);
        assertThat(docs.body())
            .contains("\"openapi\":\"3.1")
            .contains("/v1/accounts", "/v1/accounts/{id}/statement", "/v1/transfers", "/v1/entries/{id}/reversal",
                "/v1/reconciliation")
            .contains("\"scheme\":\"bearer\"")
            .contains("\"201\"", "\"application/problem+json\"", "#/components/schemas/Problem", "Idempotency-Key")
            .doesNotContain("lg_dev_matheus");
    }

    @Test
    void swaggerUiIsPublic() throws Exception {
        HttpResponse<String> ui = get("/swagger-ui.html");
        assertThat(ui.statusCode()).isEqualTo(200);
        assertThat(ui.body()).containsIgnoringCase("swagger");
    }
}
