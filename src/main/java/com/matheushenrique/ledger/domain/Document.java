package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.util.Locale;

/**
 * CPF (11 dígitos) ou CNPJ (14 posições), guardado sem máscara e com os dígitos verificadores conferidos.
 * O CNPJ pode ter letras maiúsculas nas 12 primeiras posições (IN RFB 2.229/2024); os 2 últimos são números.
 */
public record Document(String digits) {

    public Document {
        if (digits == null || !(isCpf(digits) || isCnpj(digits))) {
            throw new LedgerRuleViolation(Code.INVALID_DOCUMENT, "CPF ou CNPJ inválido");
        }
    }

    public static Document of(String text) {
        return new Document(text == null ? null : text.replaceAll("[.\\-/\\s]", "").toUpperCase(Locale.ROOT));
    }

    public boolean isCpf() {
        return digits.length() == 11;
    }

    private static boolean isCpf(String d) {
        if (!d.matches("\\d{11}") || d.chars().distinct().count() == 1) {
            return false;
        }
        return checkDigit(d, 9, 10) == d.charAt(9) - '0' && checkDigit(d, 10, 11) == d.charAt(10) - '0';
    }

    private static int checkDigit(String d, int length, int firstWeight) {
        int sum = 0;
        for (int i = 0; i < length; i++) {
            sum += (d.charAt(i) - '0') * (firstWeight - i);
        }
        int rest = (sum * 10) % 11;
        return rest == 10 ? 0 : rest;
    }

    private static boolean isCnpj(String d) {
        if (!d.matches("[0-9A-Z]{12}[0-9]{2}") || d.chars().distinct().count() == 1) {
            return false;
        }
        int[] w1 = {5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2};
        int[] w2 = {6, 5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2};
        return cnpjDigit(d, w1) == d.charAt(12) - '0' && cnpjDigit(d, w2) == d.charAt(13) - '0';
    }

    /** Cada posição vale o código ASCII menos 48: '0' a '9' valem 0 a 9 e 'A' vale 17, como na regra da Receita. */
    private static int cnpjDigit(String d, int[] weights) {
        int sum = 0;
        for (int i = 0; i < weights.length; i++) {
            sum += (d.charAt(i) - '0') * weights[i];
        }
        int rest = sum % 11;
        return rest < 2 ? 0 : 11 - rest;
    }
}
