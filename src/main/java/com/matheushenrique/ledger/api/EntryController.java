package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.api.OperationMetrics.Operation;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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
@RequestMapping("/v1/entries")
class EntryController {

    record PostingRequest(@NotNull UUID accountId, @NotNull Posting.Direction direction, @Positive @Max(Money.MAX_CENTS) long amountCents) {}

    record PostEntryRequest(@NotBlank @Size(max = 200) String description,
                            @NotNull @Size(min = 2, max = JournalEntry.MAX_POSTINGS) List<@Valid @NotNull PostingRequest> postings) {}

    record PostingResponse(UUID accountId, String direction, long amountCents) {}

    record EntryResponse(UUID id, String description, UUID reversalOf, Instant createdAt, List<PostingResponse> postings) {

        static EntryResponse of(JournalEntry entry) {
            return new EntryResponse(entry.id(), entry.description(), entry.reversalOf(), entry.createdAt(),
                entry.postings().stream()
                    .map(p -> new PostingResponse(p.accountId(), p.direction().name(), p.amount().cents()))
                    .toList());
        }
    }

    private final LedgerService ledger;
    private final OperationMetrics metrics;

    EntryController(LedgerService ledger, OperationMetrics metrics) {
        this.ledger = ledger;
        this.metrics = metrics;
    }

    /** Idempotency-Key opcional: repetição com o mesmo corpo devolve 200 com o lançamento original e Idempotent-Replayed: true. */
    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping
    @ApiResponse(responseCode = "201", description = "Lançamento criado")
    @ApiResponse(responseCode = "200", description = "Repetição com a mesma Idempotency-Key e o mesmo corpo: devolve o "
        + "lançamento original com o header Idempotent-Replayed: true")
    ResponseEntity<EntryResponse> post(@AuthenticationPrincipal Caller caller,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                       @Valid @RequestBody PostEntryRequest request) {
        // Montar as partidas dentro do record: valor fora do limite (AMOUNT_TOO_LARGE) também é contado.
        LedgerService.EntryResult result = metrics.record(Operation.ENTRY, () -> {
            List<Posting> postings = request.postings().stream()
                .map(p -> new Posting(p.accountId(), p.direction(), Money.ofCents(p.amountCents())))
                .toList();
            return ledger.post(caller, idempotencyKey, request.description(), postings);
        }, LedgerService.EntryResult::replayed);
        JournalEntry entry = result.entry();
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
            .location(URI.create("/v1/entries/" + entry.id()))
            .header("Idempotent-Replayed", Boolean.toString(result.replayed()))
            .body(EntryResponse.of(entry));
    }

    @GetMapping("/{id}")
    EntryResponse get(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return EntryResponse.of(ledger.entry(caller, id));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/{id}/reversal")
    ResponseEntity<EntryResponse> reverse(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return created(metrics.record(Operation.REVERSAL, () -> ledger.reverse(caller, id), entry -> false));
    }

    private static ResponseEntity<EntryResponse> created(JournalEntry entry) {
        return ResponseEntity.created(URI.create("/v1/entries/" + entry.id())).body(EntryResponse.of(entry));
    }
}
