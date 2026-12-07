package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.LedgerService.StatementPage;
import com.matheushenrique.ledger.application.ReconciliationRepository.Report;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class StatementController {

    private static final String CURSOR_PREFIX = "seq:";

    record LineResponse(UUID entryId, String direction, long amountCents, String description, Instant createdAt,
                        long balanceAfterCents) {}

    record StatementResponse(List<LineResponse> lines, String nextCursor) {}

    record ReconciliationResponse(boolean consistent, long postingsTotalCents, long unbalancedEntries,
                                  List<UUID> unbalancedSample, long entriesWithoutPostings, long mismatchedTransfers,
                                  long mismatchedBalances) {}

    private final LedgerService ledger;

    StatementController(LedgerService ledger) {
        this.ledger = ledger;
    }

    /** Extrato do mais recente para o mais antigo. nextCursor é opaco: devolva-o em ?cursor= para a próxima página. */
    @GetMapping("/v1/accounts/{id}/statement")
    StatementResponse statement(@AuthenticationPrincipal Caller caller, @PathVariable UUID id,
                                @RequestParam(defaultValue = "20") int limit,
                                @RequestParam(required = false) String cursor) {
        if (limit < 1 || limit > 100) {
            throw new LedgerRuleViolation(Code.INVALID_CURSOR, "limit deve estar entre 1 e 100");
        }
        StatementPage page = ledger.statement(caller, id, decode(cursor), limit);
        List<LineResponse> lines = page.lines().stream()
            .map(l -> new LineResponse(l.entryId(), l.direction().name(), l.amount().cents(), l.description(),
                l.createdAt(), l.balanceAfter().cents()))
            .toList();
        return new StatementResponse(lines, page.nextBeforeSeq() == null ? null : encode(page.nextBeforeSeq()));
    }

    /** Conferência do razão inteiro; 200 se consistente, 409 se algo diverge. */
    @ApiResponse(responseCode = "409", description = "O razão diverge; o corpo diz onde")
    @GetMapping("/v1/reconciliation")
    ResponseEntity<ReconciliationResponse> reconciliation() {
        Report r = ledger.reconcile();
        ReconciliationResponse body = new ReconciliationResponse(r.consistent(), r.postingsTotalCents(), r.unbalancedEntries(),
            r.unbalancedSample(), r.entriesWithoutPostings(), r.mismatchedTransfers(), r.mismatchedBalances());
        return ResponseEntity.status(r.consistent() ? HttpStatus.OK : HttpStatus.CONFLICT).body(body);
    }

    private static String encode(long seq) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((CURSOR_PREFIX + seq).getBytes(StandardCharsets.UTF_8));
    }

    private static Long decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!text.startsWith(CURSOR_PREFIX)) {
                throw new IllegalArgumentException(text);
            }
            long seq = Long.parseLong(text.substring(CURSOR_PREFIX.length()));
            if (seq < 1) {
                throw new IllegalArgumentException(text);
            }
            return seq;
        } catch (IllegalArgumentException e) {
            throw new LedgerRuleViolation(Code.INVALID_CURSOR, "cursor inválido");
        }
    }
}
