package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JournalEntryTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID c = UUID.randomUUID();

    private static Code codeOf(Throwable t) {
        return ((LedgerRuleViolation) t).code();
    }

    @Test
    void balancedEntryWithSplitCreditsIsAccepted() {
        JournalEntry entry = JournalEntry.post(UUID.randomUUID(), " Pagamento com tarifa ", List.of(
            Posting.debit(a, Money.ofCents(1000)),
            Posting.credit(b, Money.ofCents(990)),
            Posting.credit(c, Money.ofCents(10))), NOW);

        assertThat(entry.description()).isEqualTo("Pagamento com tarifa");
        assertThat(entry.netEffectByAccount()).containsEntry(a, Money.ofCents(-1000)).containsEntry(c, Money.ofCents(10));
    }

    @Test
    void unbalancedEntryIsRejected() {
        assertThatThrownBy(() -> JournalEntry.post(UUID.randomUUID(), "x", List.of(
                Posting.debit(a, Money.ofCents(1000)), Posting.credit(b, Money.ofCents(999))), NOW))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.UNBALANCED_ENTRY));
    }

    @Test
    void singlePostingOrSingleAccountIsRejected() {
        assertThatThrownBy(() -> JournalEntry.post(UUID.randomUUID(), "x", List.of(Posting.debit(a, Money.ofCents(1))), NOW))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.INVALID_POSTING));
        assertThatThrownBy(() -> JournalEntry.post(UUID.randomUUID(), "x", List.of(
                Posting.debit(a, Money.ofCents(5)), Posting.credit(a, Money.ofCents(5))), NOW))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.INVALID_POSTING));
    }

    @Test
    void zeroOrNegativeAmountIsRejected() {
        assertThatThrownBy(() -> Posting.debit(a, Money.ZERO))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.INVALID_POSTING));
        assertThatThrownBy(() -> Posting.credit(a, Money.ofCents(-1)))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.INVALID_POSTING));
    }

    @Test
    void reversalSwapsDirectionsAndPointsToOriginal() {
        JournalEntry original = JournalEntry.post(UUID.randomUUID(), "Depósito", List.of(
            Posting.debit(a, Money.ofCents(500)), Posting.credit(b, Money.ofCents(500))), NOW);

        JournalEntry reversal = original.reversal(UUID.randomUUID(), NOW);

        assertThat(reversal.reversalOf()).isEqualTo(original.id());
        assertThat(reversal.description()).isEqualTo("Estorno: Depósito");
        assertThat(reversal.netEffectByAccount()).containsEntry(a, Money.ofCents(500)).containsEntry(b, Money.ofCents(-500));
    }

    @Test
    void customerAccountCannotGoNegativeButSystemAccountCan() {
        Account customer = Account.openCustomer(a, "Ana", Document.of("52998224725"), NOW);
        Account system = new Account(b, "Liquidação", null, Account.Type.SYSTEM, Account.Status.ACTIVE, NOW);

        customer.ensureCanMove(Money.ofCents(100), Money.ofCents(-100));
        assertThatThrownBy(() -> customer.ensureCanMove(Money.ofCents(100), Money.ofCents(-101)))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.INSUFFICIENT_FUNDS));
        system.ensureCanMove(Money.ZERO, Money.ofCents(-1_000_000));
    }

    @Test
    void blockedAccountDoesNotMove() {
        Account blocked = new Account(a, "Ana", Document.of("52998224725"), Account.Type.CUSTOMER, Account.Status.BLOCKED, NOW);
        assertThatThrownBy(() -> blocked.ensureCanMove(Money.ofCents(100), Money.ofCents(10)))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.ACCOUNT_BLOCKED));
    }

    @Test
    void aReversalCannotBeReversed() {
        JournalEntry original = JournalEntry.post(UUID.randomUUID(), "Depósito", List.of(
            Posting.debit(UUID.randomUUID(), Money.ofCents(500)), Posting.credit(UUID.randomUUID(), Money.ofCents(500))), NOW);
        JournalEntry reversal = original.reversal(UUID.randomUUID(), NOW);

        assertThatThrownBy(() -> reversal.reversal(UUID.randomUUID(), NOW))
            .isInstanceOf(LedgerRuleViolation.class)
            .extracting(e -> ((LedgerRuleViolation) e).code())
            .isEqualTo(LedgerRuleViolation.Code.NOT_REVERSIBLE);
    }
}
