package com.matheushenrique.ledger.api;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.stereotype.Component;

/** Documenta em toda rota /v1 os erros RFC 9457 (application/problem+json) com o campo "code". */
@Component
class ProblemResponsesCustomizer implements OpenApiCustomizer {

    private static final Map<String, String> ERRORS = Map.of(
        "400", "Pedido inválido: validation_failed, malformed_body, missing_header, invalid_parameter, "
            + "invalid_idempotency_key, invalid_cursor, invalid_limit",
        "401", "unauthorized: sem chave de API ou chave inválida, inativa ou revogada",
        "403", "scope_required: operação de backoffice sem escopo admin",
        "404", "account_not_found, entry_not_found, transfer_not_found, api_key_not_found (inclui recurso de outro cliente)",
        "409", "already_reversed ou conflict (corrida que bateu numa constraint do banco)",
        "422", "Regra de negócio: insufficient_funds, limit_exceeded, invalid_limits, unbalanced_entry, invalid_posting, "
            + "invalid_document, account_blocked, idempotency_key_reused, not_reversible, amount_too_large, last_admin_key");

    @Override
    public void customise(OpenAPI openApi) {
        @SuppressWarnings({"rawtypes", "unchecked"})
        Schema problem = new ObjectSchema()
            .addProperty("type", new StringSchema().example("about:blank"))
            .addProperty("title", new StringSchema())
            .addProperty("status", new IntegerSchema())
            .addProperty("detail", new StringSchema())
            .addProperty("code", new StringSchema().example("insufficient_funds"));
        openApi.getComponents().addSchemas("Problem", problem);
        if (openApi.getPaths() == null) {
            return;
        }
        openApi.getPaths().forEach((path, item) -> {
            if (path.startsWith("/v1/")) {
                item.readOperations().forEach(this::addProblems);
            }
        });
    }

    private void addProblems(Operation operation) {
        ApiResponses responses = operation.getResponses();
        ERRORS.forEach((status, description) -> {
            if (!responses.containsKey(status)) {
                responses.addApiResponse(status, new ApiResponse().description(description)
                    .content(new Content().addMediaType("application/problem+json",
                        new MediaType().schema(new Schema<>().$ref("#/components/schemas/Problem")))));
            }
        });
    }
}
