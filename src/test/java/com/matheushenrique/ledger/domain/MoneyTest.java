package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

    @ParameterizedTest
    @CsvSource({
        "0, 0",
        "0.01, 1",
        "'0,1', 10",
        "1234.56, 123456",
        "-0.01, -1",
        "' 10 ', 1000",
        "92233720368547758.07, 9223372036854775807"
    })
    void parsesDecimalTextWithoutFloatingPoint(String text, long cents) {
        assertThat(Money.parse(text).cents()).isEqualTo(cents);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "1.234", "1e3", "--1", "1.", ".5", "92233720368547758.08"})
    void rejectsInvalidOrOverflowingText(String text) {
        assertThatThrownBy(() -> Money.parse(text)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void arithmeticIsExactAndFailsOnOverflow() {
        assertThat(Money.parse("0.10").plus(Money.parse("0.20"))).isEqualTo(Money.parse("0.30"));
        assertThat(Money.ofCents(5).minus(Money.ofCents(7)).cents()).isEqualTo(-2);
        assertThatThrownBy(() -> Money.ofCents(Long.MAX_VALUE).plus(Money.ofCents(1)))
            .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.ofCents(Long.MIN_VALUE).negate())
            .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void formatsWithTwoDecimals() {
        assertThat(Money.ofCents(-123405).toDecimalString()).isEqualTo("-1234.05");
        assertThat(Money.ofCents(-5).toDecimalString()).isEqualTo("-0.05");
        assertThat(Money.ofCents(Long.MIN_VALUE).toDecimalString()).isEqualTo("-92233720368547758.08");
        assertThat(Money.ofCents(100).toString()).isEqualTo("R$ 1.00");
    }

    @Test
    void ordersAndClassifiesSign() {
        assertThat(Money.ofCents(1)).isGreaterThan(Money.ZERO);
        assertThat(Money.ofCents(-1).isNegative()).isTrue();
        assertThat(Money.ofCents(0)).isSameAs(Money.ZERO);
    }
}
