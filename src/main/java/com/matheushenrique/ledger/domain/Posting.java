package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.util.Objects;
import java.util.UUID;

/** Uma perna do lançamento: débito ou crédito de valor positivo numa conta. */
public record Posting(UUID accountId, Direction direction, Money amount) {

    public enum Direction {
        DEBIT, CREDIT;

        public Direction opposite() {
            return this == DEBIT ? CREDIT : DEBIT;
        }
    }

    public Posting {
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(direction, "direction");
        if (amount == null || !amount.isPositive()) {
            throw new LedgerRuleViolation(Code.INVALID_POSTING, "valor da partida deve ser maior que zero");
        }
    }

    public static Posting debit(UUID accountId, Money amount) {
        return new Posting(accountId, Direction.DEBIT, amount);
    }

    public static Posting credit(UUID accountId, Money amount) {
        return new Posting(accountId, Direction.CREDIT, amount);
    }

    /** Efeito no saldo da conta: crédito soma, débito subtrai. */
    public Money balanceEffect() {
        return direction == Direction.CREDIT ? amount : amount.negate();
    }

    public Posting inverted() {
        return new Posting(accountId, direction.opposite(), amount);
    }
}
