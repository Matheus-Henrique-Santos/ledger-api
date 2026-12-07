package com.matheushenrique.ledger.domain;

import java.util.Objects;

/**
 * Valor monetário em centavos (long), sempre em reais.
 *
 * <p>O razão nunca usa ponto flutuante para dinheiro: toda soma e subtração é exata e
 * estouro de {@code long} vira erro em vez de dar a volta silenciosamente.
 */
public record Money(long cents) implements Comparable<Money> {

    /** Maior valor aceito pela API num único lançamento ou limite: R$ 1 trilhão, longe do teto de long. */
    public static final long MAX_CENTS = 100_000_000_000_000L;


    public static final Money ZERO = new Money(0);

    public static Money ofCents(long cents) {
        return cents == 0 ? ZERO : new Money(cents);
    }

    /**
     * Converte um texto decimal como "1234.56" ou "-0,01" para centavos, sem passar por double.
     * Aceita no máximo duas casas decimais.
     */
    public static Money parse(String amount) {
        Objects.requireNonNull(amount, "amount");
        String text = amount.strip().replace(',', '.');
        if (!text.matches("-?\\d{1,17}(\\.\\d{1,2})?")) {
            throw new IllegalArgumentException("valor inválido: \"" + amount + "\" (use até 2 casas decimais)");
        }
        boolean negative = text.startsWith("-");
        String digits = negative ? text.substring(1) : text;
        int dot = digits.indexOf('.');
        String units = dot < 0 ? digits : digits.substring(0, dot);
        String fraction = dot < 0 ? "" : digits.substring(dot + 1);
        fraction = (fraction + "00").substring(0, 2);
        long cents = Math.addExact(Math.multiplyExact(Long.parseLong(units), 100L), Long.parseLong(fraction));
        return ofCents(negative ? Math.negateExact(cents) : cents);
    }

    public Money plus(Money other) {
        return ofCents(Math.addExact(cents, other.cents));
    }

    public Money minus(Money other) {
        return ofCents(Math.subtractExact(cents, other.cents));
    }

    public Money negate() {
        return ofCents(Math.negateExact(cents));
    }

    public boolean isPositive() {
        return cents > 0;
    }

    public boolean isNegative() {
        return cents < 0;
    }

    public boolean isZero() {
        return cents == 0;
    }

    @Override
    public int compareTo(Money other) {
        return Long.compare(cents, other.cents);
    }

    /** Representação decimal com ponto e duas casas, por exemplo "-1234.05". */
    public String toDecimalString() {
        String sign = cents < 0 ? "-" : "";
        long units = Math.abs(cents / 100);
        long fraction = Math.abs(cents % 100);
        return sign + units + "." + (fraction < 10 ? "0" : "") + fraction;
    }

    @Override
    public String toString() {
        return "R$ " + toDecimalString();
    }
}
