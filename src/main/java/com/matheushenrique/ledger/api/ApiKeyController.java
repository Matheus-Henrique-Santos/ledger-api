package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.ApiKey;
import com.matheushenrique.ledger.application.Caller;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Chaves do próprio cliente (admin): o aplicativo usa uma comum e o backoffice, uma admin, nas mesmas contas. */
@RestController
@RequestMapping("/v1/api-keys")
class ApiKeyController {

    /** Sem "admin" a chave nasce comum: o escopo maior precisa ser pedido. */
    record IssueKeyRequest(@NotBlank @Size(max = 80) String name, Boolean admin) {

        /** Apara antes da validação: @NotBlank não conhece todos os espaços do Unicode. */
        IssueKeyRequest {
            name = name == null ? null : name.strip();
        }
    }

    record IssuedKeyResponse(UUID id, String name, boolean admin, Instant createdAt, String apiKey) {}

    record KeyResponse(UUID id, String name, boolean admin, Instant createdAt, Instant revokedAt) {

        static KeyResponse of(ApiKey key) {
            return new KeyResponse(key.id(), key.name(), key.admin(), key.createdAt(), key.revokedAt());
        }
    }

    record KeysResponse(List<KeyResponse> keys) {}

    private final ApiClientService clients;

    ApiKeyController(ApiClientService clients) {
        this.clients = clients;
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping
    @ApiResponse(responseCode = "201", description = "Chave emitida; `apiKey` só aparece nesta resposta")
    ResponseEntity<IssuedKeyResponse> issue(@AuthenticationPrincipal Caller caller, @Valid @RequestBody IssueKeyRequest request) {
        ApiClientService.IssuedKey issued = clients.issueKey(caller, request.name(), Boolean.TRUE.equals(request.admin()));
        ApiKey key = issued.key();
        return ResponseEntity.created(URI.create("/v1/api-keys/" + key.id()))
            .body(new IssuedKeyResponse(key.id(), key.name(), key.admin(), key.createdAt(), issued.apiKey()));
    }

    /** Todas as chaves do cliente, inclusive as revogadas, sem o valor. */
    @GetMapping
    KeysResponse list(@AuthenticationPrincipal Caller caller) {
        return new KeysResponse(clients.keys(caller).stream().map(KeyResponse::of).toList());
    }

    /** A chave para de autenticar na hora; repetir a chamada também responde 204. */
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/{id}")
    void revoke(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        clients.revokeKey(caller, id);
    }
}
