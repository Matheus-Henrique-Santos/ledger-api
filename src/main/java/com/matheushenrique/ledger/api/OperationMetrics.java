package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataIntegrityViolationException;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Conta transferências e lançamentos por resultado em {@code ledger_operations_total{operation, result}}.
 * Rótulos só de conjuntos fechados (operação e código de erro estável): nunca conta, cliente, chave ou valor.
 * A latência por rota vem do {@code http_server_requests_seconds} do Spring, que usa o modelo da rota
 * ({@code /v1/transfers/{id}}), não o caminho com o id.
 */
@Component
class OperationMetrics {

    enum Operation { TRANSFER, ENTRY, REVERSAL }

    private final MeterRegistry registry;

    OperationMetrics(MeterRegistry registry) {
        this.registry = registry;
        // As séries principais existem desde a subida (com 0), para alertas de taxa não verem "sem dado".
        for (Operation operation : Operation.values()) {
            for (String result : new String[] {"posted", "replayed", "error"}) {
                counter(operation, result);
            }
        }
    }

    /**
     * Roda a operação e conta o resultado: {@code posted}, {@code replayed}, o código da regra violada
     * ({@code insufficient_funds}, {@code limit_exceeded}…), os mesmos códigos que o {@code LedgerExceptionHandler}
     * dá para estouro de valor ({@code amount_too_large}) e conflito no banco ({@code conflict}), ou {@code error}.
     */
    <T> T record(Operation operation, Supplier<T> call, Predicate<T> replayed) {
        String result = "error";
        try {
            T value = call.get();
            result = replayed.test(value) ? "replayed" : "posted";
            return value;
        } catch (LedgerRuleViolation violation) {
            result = violation.code().name().toLowerCase(Locale.ROOT);
            throw violation;
        } catch (ArithmeticException overflow) {
            result = "amount_too_large";
            throw overflow;
        } catch (DataIntegrityViolationException conflict) {
            result = "conflict";
            throw conflict;
        } finally {
            counter(operation, result).increment();
        }
    }

    private Counter counter(Operation operation, String result) {
        return Counter.builder("ledger.operations")
            .description("Transferências, lançamentos manuais e estornos por resultado")
            .tag("operation", operation.name().toLowerCase(Locale.ROOT))
            .tag("result", result)
            .register(registry);
    }
}
