package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.LedgerService.TransferResult;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Transfer;
import com.matheushenrique.ledger.api.OperationMetrics.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/transfers")
class TransferController {

    record TransferRequest(@NotNull UUID fromAccountId, @NotNull UUID toAccountId, @Positive @Max(Money.MAX_CENTS) long amountCents,
                           @NotBlank @Size(max = 140) String description) {}

    record TransferResponse(UUID id, UUID fromAccountId, UUID toAccountId, long amountCents, String amount,
                            String description, UUID entryId, Instant createdAt) {

        static TransferResponse of(Transfer t) {
            return new TransferResponse(t.id(), t.fromAccountId(), t.toAccountId(), t.amount().cents(),
                t.amount().toDecimalString(), t.description(), t.entryId(), t.createdAt());
        }
    }

    private static final Logger log = LoggerFactory.getLogger(TransferController.class);

    private final LedgerService ledger;
    private final OperationMetrics metrics;

    TransferController(LedgerService ledger, OperationMetrics metrics) {
        this.ledger = ledger;
        this.metrics = metrics;
    }

    /** Pedido repetido com a mesma chave devolve 200 com a transferência original e Idempotent-Replayed: true. */
    @ResponseStatus(HttpStatus.CREATED)
    @ApiResponse(responseCode = "200", description = "Repetição com a mesma Idempotency-Key e o mesmo corpo: devolve a "
        + "transferência original com o header Idempotent-Replayed: true")
    @PostMapping
    ResponseEntity<TransferResponse> transfer(@AuthenticationPrincipal Caller caller,
                                              @Parameter(description = "Chave única por cliente, 8 a 64 caracteres (letras, números, . _ : -)",
                                                  example = "pix-2026-12-06-0001")
                                              @RequestHeader("Idempotency-Key") String idempotencyKey,
                                              @Valid @RequestBody TransferRequest request) {
        TransferResult result = metrics.record(Operation.TRANSFER, () -> ledger.transfer(caller, idempotencyKey,
            request.fromAccountId(), request.toAccountId(), Money.ofCents(request.amountCents()), request.description()),
            TransferResult::replayed);
        Transfer transfer = result.transfer();
        // Só ids: o log leva trace_id/span_id do pedido e liga a transferência ao rastreio de quem chamou.
        log.info("transferência {} {}", transfer.id(), result.replayed() ? "repetida (idempotente)" : "registrada");
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
            .location(URI.create("/v1/transfers/" + transfer.id()))
            .header("Idempotent-Replayed", Boolean.toString(result.replayed()))
            .body(TransferResponse.of(transfer));
    }

    @GetMapping("/{id}")
    TransferResponse get(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return TransferResponse.of(ledger.findTransfer(caller, id));
    }
}
