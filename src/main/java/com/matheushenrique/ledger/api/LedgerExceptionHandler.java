package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import java.util.Locale;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Traduz regras violadas para RFC 9457, com um "code" estável que o cliente pode tratar. */
@RestControllerAdvice
class LedgerExceptionHandler {

    @ExceptionHandler(LedgerRuleViolation.class)
    ProblemDetail ruleViolated(LedgerRuleViolation violation) {
        HttpStatus status = switch (violation.code()) {
            case ACCOUNT_NOT_FOUND, ENTRY_NOT_FOUND, TRANSFER_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case ALREADY_REVERSED -> HttpStatus.CONFLICT;
            case INVALID_IDEMPOTENCY_KEY, INVALID_CURSOR -> HttpStatus.BAD_REQUEST;
            case SCOPE_REQUIRED -> HttpStatus.FORBIDDEN;
            case INVALID_DOCUMENT, INVALID_POSTING, UNBALANCED_ENTRY, INSUFFICIENT_FUNDS, ACCOUNT_BLOCKED,
                 IDEMPOTENCY_KEY_REUSED, LIMIT_EXCEEDED, INVALID_LIMITS -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, violation.getMessage());
        problem.setTitle(violation.code().name().toLowerCase(Locale.ROOT).replace('_', ' '));
        problem.setProperty("code", violation.code().name().toLowerCase(Locale.ROOT));
        return problem;
    }

    /** Última barreira: corrida que passou pelas regras mas bateu numa constraint do banco. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail conflict(DataIntegrityViolationException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
            "a operação conflita com o estado atual do razão; consulte e tente de novo");
        problem.setProperty("code", "conflict");
        return problem;
    }
}
