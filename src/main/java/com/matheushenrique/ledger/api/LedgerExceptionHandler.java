package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Traduz erros para RFC 9457 com um "code" estável que o cliente pode tratar, inclusive os erros
 * de protocolo do Spring MVC (corpo inválido, header ausente, parâmetro com tipo errado).
 */
@RestControllerAdvice
class LedgerExceptionHandler extends ResponseEntityExceptionHandler {

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem) {
            problem.setProperty("code", protocolCode(ex, statusCode));
            if (ex instanceof MethodArgumentNotValidException invalid) {
                List<String> errors = invalid.getBindingResult().getFieldErrors().stream()
                    .map(error -> error.getField() + ": " + error.getDefaultMessage())
                    .toList();
                problem.setProperty("errors", errors);
            }
        }
        return response;
    }

    private static String protocolCode(Exception ex, HttpStatusCode status) {
        if (ex instanceof MethodArgumentNotValidException || ex instanceof HandlerMethodValidationException) {
            return "validation_failed";
        }
        if (ex instanceof MissingRequestHeaderException) {
            return "missing_header";
        }
        if (ex instanceof HttpMessageNotReadableException) {
            return "malformed_body";
        }
        if (ex instanceof TypeMismatchException) {
            return "invalid_parameter";
        }
        if (ex instanceof NoResourceFoundException) {
            return "not_found";
        }
        if (ex instanceof HttpRequestMethodNotSupportedException) {
            return "method_not_allowed";
        }
        return "http_" + status.value();
    }

    @ExceptionHandler(LedgerRuleViolation.class)
    ProblemDetail ruleViolated(LedgerRuleViolation violation) {
        HttpStatus status = switch (violation.code()) {
            case ACCOUNT_NOT_FOUND, ENTRY_NOT_FOUND, TRANSFER_NOT_FOUND, API_KEY_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case ALREADY_REVERSED -> HttpStatus.CONFLICT;
            case INVALID_IDEMPOTENCY_KEY, INVALID_CURSOR, INVALID_LIMIT -> HttpStatus.BAD_REQUEST;
            case SCOPE_REQUIRED -> HttpStatus.FORBIDDEN;
            case INVALID_DOCUMENT, INVALID_POSTING, UNBALANCED_ENTRY, INSUFFICIENT_FUNDS, ACCOUNT_BLOCKED,
                 IDEMPOTENCY_KEY_REUSED, LIMIT_EXCEEDED, INVALID_LIMITS, AMOUNT_TOO_LARGE, NOT_REVERSIBLE,
                 LAST_ADMIN_KEY -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, violation.getMessage());
        problem.setTitle(violation.code().name().toLowerCase(Locale.ROOT).replace('_', ' '));
        problem.setProperty("code", violation.code().name().toLowerCase(Locale.ROOT));
        return problem;
    }

    /** Soma de centavos que estouraria o long (Math.addExact): recusa em vez de virar 500. */
    @ExceptionHandler(ArithmeticException.class)
    ProblemDetail amountTooLarge(ArithmeticException exception) {
        return ruleViolated(new LedgerRuleViolation(LedgerRuleViolation.Code.AMOUNT_TOO_LARGE,
            "valor grande demais: a soma dos centavos passa do limite aceito"));
    }

    /** SQLSTATE do PostgreSQL para texto que ele não guarda (o caractere nulo). */
    private static final String UNSTORABLE_TEXT = "22021";

    /** Última barreira: corrida que passou pelas regras mas bateu numa constraint do banco. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail conflict(DataIntegrityViolationException exception) {
        if (exception.getMostSpecificCause() instanceof SQLException sql && UNSTORABLE_TEXT.equals(sql.getSQLState())) {
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "o corpo tem um caractere que não pode ser gravado (nulo)");
            problem.setProperty("code", "malformed_body");
            return problem;
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
            "a operação conflita com o estado atual do razão; consulte e tente de novo");
        problem.setProperty("code", "conflict");
        return problem;
    }
}
