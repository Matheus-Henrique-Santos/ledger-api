package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DocumentTest {

    @ParameterizedTest
    @ValueSource(strings = {"529.982.247-25", "52998224725", "11.222.333/0001-81", "11222333000181"})
    void acceptsValidCpfAndCnpjWithOrWithoutMask(String text) {
        assertThat(Document.of(text).digits()).matches("\\d{11}|\\d{14}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"52998224724", "11111111111", "11222333000182", "00000000000000", "123", "abc", ""})
    void rejectsWrongCheckDigitsRepeatedDigitsAndBadLength(String text) {
        assertThatThrownBy(() -> Document.of(text))
            .isInstanceOf(LedgerRuleViolation.class)
            .extracting(e -> ((LedgerRuleViolation) e).code())
            .isEqualTo(LedgerRuleViolation.Code.INVALID_DOCUMENT);
    }
}
