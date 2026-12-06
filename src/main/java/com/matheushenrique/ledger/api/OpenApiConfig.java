package com.matheushenrique.ledger.api;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Contrato OpenAPI 3.1 gerado do código; Swagger UI em /swagger-ui.html já com o esquema Bearer. */
@Configuration
class OpenApiConfig {

    static final String API_KEY = "apiKey";

    @Bean
    OpenAPI ledgerOpenApi() {
        return new OpenAPI()
            .info(new Info()
                .title("ledger-api")
                .version("0.1.0")
                .description("""
                    Razão contábil em partida dobrada para contas digitais: contas, lançamentos imutáveis, \
                    transferências idempotentes com limites diário e noturno, extrato por cursor e conciliação. \
                    Valores sempre em centavos. Erros no formato RFC 9457 com um campo `code` estável.""")
                .license(new License().name("MIT")))
            .components(new Components().addSecuritySchemes(API_KEY, new SecurityScheme()
                .type(SecurityScheme.Type.HTTP)
                .scheme("bearer")
                .bearerFormat("lg_…")
                .description("Chave de API do cliente (Authorization: Bearer lg_…). Ambiente local: veja o README.")))
            .addSecurityItem(new SecurityRequirement().addList(API_KEY));
    }
}
