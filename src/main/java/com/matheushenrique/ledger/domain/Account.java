package com.matheushenrique.ledger.domain;

import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Conta do razão. Contas de cliente são passivo do banco: crédito aumenta o saldo, débito diminui,
 * e o saldo nunca fica negativo. Contas de sistema (liquidação, tarifas) podem ficar negativas.
 */
public record Account(UUID id, String holderName, Document document, Type type, Status status, Instant createdAt) {

    public enum Type { CUSTOMER, SYSTEM }

    public enum Status { ACTIVE, BLOCKED }

    public Account {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        if (holderName == null || holderName.isBlank() || holderName.length() > 120) {
            throw new IllegalArgumentException("nome do titular obrigatório (até 120 caracteres)");
        }
        if (type == Type.CUSTOMER && document == null) {
            throw new LedgerRuleViolation(Code.INVALID_DOCUMENT, "conta de cliente exige CPF ou CNPJ");
        }
    }

    public static Account openCustomer(UUID id, String holderName, Document document, Instant now) {
        return new Account(id, holderName.strip(), document, Type.CUSTOMER, Status.ACTIVE, now);
    }

    public boolean mayGoNegative() {
        return type == Type.SYSTEM;
    }

    /** Confere se a conta aceita a variação de saldo pedida, dado o saldo atual. */
    public void ensureCanMove(Money currentBalance, Money delta) {
        if (status == Status.BLOCKED) {
            throw new LedgerRuleViolation(Code.ACCOUNT_BLOCKED, "conta " + id + " bloqueada");
        }
        if (!mayGoNegative() && currentBalance.plus(delta).isNegative()) {
            throw new LedgerRuleViolation(Code.INSUFFICIENT_FUNDS,
                "saldo insuficiente na conta " + id + " (saldo " + currentBalance.toDecimalString() + ")");
        }
    }
}
