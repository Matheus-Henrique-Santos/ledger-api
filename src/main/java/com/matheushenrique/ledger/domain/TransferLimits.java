package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;

/**
 * Limites de saída por transferência de uma conta de cliente: total do dia local e total da noite.
 * Como na regra do Pix noturno, o limite noturno nunca passa do diário.
 */
public record TransferLimits(Money daily, Money nightly) {

    public TransferLimits {
        if (daily == null || nightly == null || !daily.isPositive() || !nightly.isPositive()) {
            throw new LedgerRuleViolation(Code.INVALID_LIMITS, "limites devem ser maiores que zero");
        }
        if (nightly.compareTo(daily) > 0) {
            throw new LedgerRuleViolation(Code.INVALID_LIMITS, "limite noturno não pode ser maior que o diário");
        }
    }

    /**
     * Confere se a nova saída cabe nos limites.
     *
     * @param usedToday   saídas já feitas no dia local, sem a atual
     * @param usedTonight saídas já feitas na noite corrente, sem a atual; null se agora não é noite
     */
    public void ensureAllows(Money amount, Money usedToday, Money usedTonight) {
        Money dailyLeft = daily.minus(usedToday);
        if (amount.compareTo(dailyLeft) > 0) {
            throw exceeded("diário", daily, dailyLeft);
        }
        if (usedTonight != null) {
            Money nightlyLeft = nightly.minus(usedTonight);
            if (amount.compareTo(nightlyLeft) > 0) {
                throw exceeded("noturno", nightly, nightlyLeft);
            }
        }
    }

    private static LedgerRuleViolation exceeded(String kind, Money limit, Money left) {
        Money available = left.isNegative() ? Money.ZERO : left;
        return new LedgerRuleViolation(Code.LIMIT_EXCEEDED, "limite " + kind + " de R$ " + limit.toDecimalString()
            + " excedido (disponível R$ " + available.toDecimalString() + ")");
    }
}
