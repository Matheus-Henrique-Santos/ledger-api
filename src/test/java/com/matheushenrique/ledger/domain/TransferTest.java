package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();

    @Test
    void fingerprintDependsOnContentNotOnKeyOrIds() {
        Transfer first = Transfer.request("pedido-0001", a, b, Money.ofCents(100), "Aluguel", NOW);
        Transfer retry = Transfer.request("pedido-0001", a, b, Money.ofCents(100), " Aluguel ", NOW);
        Transfer other = Transfer.request("pedido-0001", a, b, Money.ofCents(101), "Aluguel", NOW);

        assertThat(first.fingerprint()).isEqualTo(retry.fingerprint()).hasSize(64);
        assertThat(first.fingerprint()).isNotEqualTo(other.fingerprint());
    }

    @Test
    void entryDebitsOriginAndCreditsDestination() {
        Transfer transfer = Transfer.request("pedido-0002", a, b, Money.ofCents(250), "Pix", NOW);

        JournalEntry entry = transfer.toEntry();

        assertThat(entry.id()).isEqualTo(transfer.entryId());
        assertThat(entry.netEffectByAccount()).containsEntry(a, Money.ofCents(-250)).containsEntry(b, Money.ofCents(250));
    }

    @Test
    void rejectsBadKeySameAccountAndNonPositiveAmount() {
        assertThatThrownBy(() -> Transfer.request("curta", a, b, Money.ofCents(1), "x", NOW))
            .extracting(e -> ((LedgerRuleViolation) e).code()).isEqualTo(LedgerRuleViolation.Code.INVALID_IDEMPOTENCY_KEY);
        assertThatThrownBy(() -> Transfer.request("chave com espaço", a, b, Money.ofCents(1), "x", NOW))
            .extracting(e -> ((LedgerRuleViolation) e).code()).isEqualTo(LedgerRuleViolation.Code.INVALID_IDEMPOTENCY_KEY);
        assertThatThrownBy(() -> Transfer.request("pedido-0003", a, a, Money.ofCents(1), "x", NOW))
            .extracting(e -> ((LedgerRuleViolation) e).code()).isEqualTo(LedgerRuleViolation.Code.INVALID_POSTING);
        assertThatThrownBy(() -> Transfer.request("pedido-0004", a, b, Money.ZERO, "x", NOW))
            .extracting(e -> ((LedgerRuleViolation) e).code()).isEqualTo(LedgerRuleViolation.Code.INVALID_POSTING);
    }
}
