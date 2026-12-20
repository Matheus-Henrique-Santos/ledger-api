package com.matheushenrique.ledger.domain;

/** Regra de negócio do razão violada. O código vira o campo "code" da resposta de erro. */
public final class LedgerRuleViolation extends RuntimeException {

    public enum Code {
        INVALID_DOCUMENT,
        INVALID_POSTING,
        UNBALANCED_ENTRY,
        INSUFFICIENT_FUNDS,
        ACCOUNT_BLOCKED,
        ACCOUNT_NOT_FOUND,
        ENTRY_NOT_FOUND,
        ALREADY_REVERSED,
        NOT_REVERSIBLE,
        TRANSFER_NOT_FOUND,
        INVALID_IDEMPOTENCY_KEY,
        IDEMPOTENCY_KEY_REUSED,
        LIMIT_EXCEEDED,
        INVALID_LIMITS,
        INVALID_CURSOR,
        INVALID_LIMIT,
        AMOUNT_TOO_LARGE,
        SCOPE_REQUIRED,
        API_KEY_NOT_FOUND,
        LAST_ADMIN_KEY
    }

    private static final long serialVersionUID = 1L;

    private final Code code;

    public LedgerRuleViolation(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
