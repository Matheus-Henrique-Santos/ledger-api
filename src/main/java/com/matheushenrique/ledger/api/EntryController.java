package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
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

    EntryController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping
    ResponseEntity<EntryResponse> post(@AuthenticationPrincipal Caller caller, @Valid @RequestBody PostEntryRequest request) {
        List<Posting> postings = request.postings().stream()
            .map(p -> new Posting(p.accountId(), p.direction(), Money.ofCents(p.amountCents())))
            .toList();
        return created(ledger.post(caller, request.description(), postings));
    }

    @GetMapping("/{id}")
    EntryResponse get(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return EntryResponse.of(ledger.entry(caller, id));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/{id}/reversal")
    ResponseEntity<EntryResponse> reverse(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return created(ledger.reverse(caller, id));
    }

    private static ResponseEntity<EntryResponse> created(JournalEntry entry) {
        return ResponseEntity.created(URI.create("/v1/entries/" + entry.id())).body(EntryResponse.of(entry));
    }
}
