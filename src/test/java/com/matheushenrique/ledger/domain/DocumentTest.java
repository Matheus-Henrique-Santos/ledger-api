package com.matheushenrique.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DocumentTest {

    @ParameterizedTest
    @ValueSource(strings = {"529.982.247-25", "52998224725", "11.222.333/0001-81", "11222333000181"})
    void acceptsValidCpfAndCnpjWithOrWithoutMask(String text) {
        assertThat(Document.of(text).digits()).matches("\\d{11}|\\d{14}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"12.ABC.345/01DE-35", "12abc34501de35", "00000000E08G12", "AA345678000A29"})
    void acceptsCnpjWithLettersAndStoresItInUpperCase(String text) {
        assertThat(Document.of(text).digits()).isEqualTo(text.replaceAll("[./-]", "").toUpperCase(Locale.ROOT));
        assertThat(Document.of(text).isCpf()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"12ABC34501DE34", "12ABC34501DEA5", "12ÁBC34501DE35", "5299822472A", "52998224724", "11111111111", "11222333000182", "00000000000000", "123", "abc", ""})
    void rejectsWrongCheckDigitsRepeatedDigitsAndBadLength(String text) {
        assertThatThrownBy(() -> Document.of(text))
            .isInstanceOf(LedgerRuleViolation.class)
            .extracting(e -> ((LedgerRuleViolation) e).code())
            .isEqualTo(LedgerRuleViolation.Code.INVALID_DOCUMENT);
    }
}
