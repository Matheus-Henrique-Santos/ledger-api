package com.matheushenrique.ledger.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.infrastructure.OutboxRelay.Outcome;
import com.matheushenrique.ledger.infrastructure.OutboxRelay.Pending;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;

/** Ordem de envio do relay: dentro de uma chave, um evento só sai depois do ack do anterior. */
class OutboxRelayOrderTest {

    private static final Pending TRANSFER = event(1, "ana");
    private static final Pending OTHER = event(2, "bia");
    private static final Pending REVERSAL = event(3, "ana");

    private final List<Long> sent = new ArrayList<>();

    private static Pending event(long id, String key) {
        return new Pending(id, "evento-" + id, "Tipo", key, "{}");
    }

    private List<Outcome> send(Pending failing, Throwable failure) {
        return OutboxRelay.sendInOrder(List.of(TRANSFER, OTHER, REVERSAL), event -> {
            sent.add(event.id());
            return event == failing ? CompletableFuture.failedFuture(failure) : CompletableFuture.completedFuture(null);
        }, () -> false);
    }

    @Test
    void everyEventIsSentAndKeysKeepTheirOrder() {
        List<Outcome> outcomes = send(null, null);

        assertThat(sent).containsExactly(1L, 2L, 3L);
        assertThat(outcomes).extracting(Outcome::failure).containsOnlyNulls();
    }

    @Test
    void brokerDownStopsTheBatchAtTheFirstEvent() {
        List<Outcome> outcomes = send(TRANSFER, new TimeoutException("sem metadata"));

        assertThat(sent).as("nada depois da falha, nem o estorno").containsExactly(1L);
        assertThat(outcomes).singleElement().extracting(Outcome::event).isEqualTo(TRANSFER);
    }

    @Test
    void failureReportedLaterStillHoldsTheNextEventOfTheKey() {
        CompletableFuture<Object> ack = new CompletableFuture<>();
        List<Outcome> outcomes = OutboxRelay.sendInOrder(List.of(TRANSFER, OTHER, REVERSAL), event -> {
            sent.add(event.id());
            if (event == OTHER) {
                // O ack da transferência só falha depois que o outro evento já saiu.
                ack.completeExceptionally(new TimeoutException("ack perdido"));
            }
            return event == TRANSFER ? ack : CompletableFuture.completedFuture(null);
        }, () -> false);

        assertThat(sent).containsExactly(1L, 2L);
        assertThat(outcomes).hasSize(2);
        assertThat(outcomes.get(0).failure()).isInstanceOf(TimeoutException.class);
        assertThat(outcomes.get(1).failure()).isNull();
    }

    @Test
    void refusedEventHoldsItsOwnKeyButNotTheOthers() {
        List<Outcome> outcomes = send(TRANSFER, new RecordTooLargeException("grande demais"));

        assertThat(sent).as("o estorno espera a transferência sair ou ser descartada").containsExactly(1L, 2L);
        assertThat(outcomes).extracting(Outcome::event).containsExactly(TRANSFER, OTHER);
    }

    @Test
    void slowBatchStopsBetweenRoundsAndKeepsWhatWasAcknowledged() {
        List<Outcome> outcomes = OutboxRelay.sendInOrder(List.of(TRANSFER, OTHER, REVERSAL), event -> {
            sent.add(event.id());
            return CompletableFuture.completedFuture(null);
        }, () -> true);

        assertThat(sent).containsExactly(1L, 2L);
        assertThat(outcomes).extracting(Outcome::failure).containsOnlyNulls();
    }
}
