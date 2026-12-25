package com.matheushenrique.ledger.infrastructure;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RetriableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publica o outbox no Kafka, fora da transação de negócio (o lançamento já foi confirmado quando o evento
 * chega aqui). Um relay por vez publica, sob trava consultiva do PostgreSQL: com várias instâncias, duas
 * publicando lotes diferentes trocariam a ordem dos eventos de uma mesma conta. O published_at só é gravado
 * depois do ack do broker. Se o processo cair entre o ack e o COMMIT, o evento sai de novo: a entrega é
 * at-least-once e o consumidor deduplica pelo header event-id. Eventos da mesma chave (conta de origem) saem
 * um depois do ack do outro, então chegam ao tópico na ordem em que foram gravados.
 *
 * <p>Falhas:
 * <ul>
 *   <li>temporárias (broker fora, timeout): o evento fica pendente e o lote para, sem enviar os seguintes; sai
 *       quando o broker volta, sem gastar tentativas;</li>
 *   <li>definitivas (ex.: mensagem maior que o limite do broker): conta uma tentativa e segura os
 *       próximos da mesma chave; depois de
 *       {@code max-attempts} o evento é marcado como venenoso (failed_at) e sai da fila e libera os seguintes.
 *       Outras chaves não esperam.</li>
 * </ul>
 * Publicados há mais de {@code retention-days} são apagados em lotes. Cada mensagem leva o traceparent do pedido
 * que gerou o evento (header {@code traceparent}), e cada envio é contado em
 * {@code ledger_outbox_publish_total{result}}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("ledger.outbox.relay.enabled")
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int PURGE_BATCH = 1_000;
    /** Trava consultiva que deixa um relay publicar por vez, mesmo com várias instâncias no ar. */
    private static final long RELAY_LOCK = 4_815_160_001L;
    /** Depois disto o lote não abre rodada nova: confirma o que saiu e solta a trava; o resto fica para o próximo. */
    private static final Duration BATCH_BUDGET = Duration.ofSeconds(30);

    record Pending(long id, String eventId, String type, String key, String payload, String traceparent) {

        Pending(long id, String eventId, String type, String key, String payload) {
            this(id, eventId, type, key, payload, null);
        }
    }

    /** Evento enviado e a falha, ou null se o broker confirmou. */
    record Outcome(Pending event, Throwable failure) {}

    private record BatchResult(int published, boolean brokerDown) {}

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final String topic;
    private final int batchSize;
    private final int maxAttempts;
    private final int retentionDays;
    private final Counter publishedCounter;
    private final Counter transientErrors;
    private final Counter permanentErrors;
    private final Counter poisoned;

    OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx, MeterRegistry registry,
                @Value("${ledger.outbox.topic}") String topic, @Value("${ledger.outbox.batch-size}") int batchSize,
                @Value("${ledger.outbox.max-attempts:10}") int maxAttempts,
                @Value("${ledger.outbox.retention-days:7}") int retentionDays) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.topic = topic;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.retentionDays = retentionDays;
        this.publishedCounter = publishCounter(registry, "published");
        this.transientErrors = publishCounter(registry, "transient_error");
        this.permanentErrors = publishCounter(registry, "permanent_error");
        this.poisoned = publishCounter(registry, "poisoned");
    }

    private static Counter publishCounter(MeterRegistry registry, String result) {
        return Counter.builder("ledger.outbox.publish")
            .description("Envios do outbox ao Kafka por resultado (poisoned: desistiu do evento)")
            .tag("result", result)
            .register(registry);
    }

    @Bean
    NewTopic ledgerTransfersTopic() {
        return new NewTopic(topic, 3, (short) 1);
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.poll-interval-ms}")
    void publishPending() {
        try {
            BatchResult result;
            do {
                result = tx.execute(status -> publishBatch());
            } while (result != null && !result.brokerDown() && result.published() == batchSize);
        } catch (RuntimeException e) {
            log.warn("outbox: falha ao publicar, nova tentativa no próximo ciclo: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.cleanup-interval-ms:3600000}", initialDelayString = "${ledger.outbox.cleanup-interval-ms:3600000}")
    void purgePublished() {
        int deleted;
        int total = 0;
        do {
            deleted = jdbc.sql("""
                    DELETE FROM outbox_events WHERE id IN (
                        SELECT id FROM outbox_events
                        WHERE published_at < now() - make_interval(days => :days)
                        ORDER BY published_at LIMIT :limit)
                    """)
                .param("days", retentionDays)
                .param("limit", PURGE_BATCH)
                .update();
            total += deleted;
        } while (deleted == PURGE_BATCH);
        if (total > 0) {
            log.info("outbox: {} eventos publicados há mais de {} dias apagados", total, retentionDays);
        }
    }

    private BatchResult publishBatch() {
        boolean alone = jdbc.sql("SELECT pg_try_advisory_xact_lock(:key)")
            .param("key", RELAY_LOCK).query(Boolean.class).single();
        if (!alone) {
            return new BatchResult(0, false);
        }
        // Se a máquina sumir no meio do lote sem fechar a conexão, o banco encerra a sessão e solta a trava;
        // sem isto, as outras instâncias ficariam sem publicar até o keepalive do TCP (horas).
        jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = '180s'").update();
        long deadline = System.nanoTime() + BATCH_BUDGET.toNanos();
        List<Pending> pending = jdbc.sql("""
                SELECT id, event_id, event_type, partition_key, payload::text AS payload, traceparent
                FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL
                ORDER BY id LIMIT :limit FOR UPDATE
                """)
            .param("limit", batchSize)
            .query((rs, row) -> new Pending(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"),
                rs.getString("partition_key"), rs.getString("payload"), rs.getString("traceparent")))
            .list();
        int published = 0;
        boolean brokerDown = false;
        for (Outcome outcome : sendInOrder(pending, this::send, () -> System.nanoTime() - deadline > 0)) {
            Pending event = outcome.event();
            Throwable failure = outcome.failure();
            if (failure == null) {
                jdbc.sql("UPDATE outbox_events SET published_at = now(), last_error = NULL WHERE id = :id")
                    .param("id", event.id()).update();
                published++;
                publishedCounter.increment();
            } else if (isTransient(failure)) {
                brokerDown = true;
                transientErrors.increment();
                jdbc.sql("UPDATE outbox_events SET last_error = :error WHERE id = :id")
                    .param("id", event.id()).param("error", describe(failure)).update();
            } else {
                recordPermanentFailure(event, failure);
            }
        }
        if (brokerDown) {
            log.warn("outbox: broker indisponível; {} de {} eventos publicados, o resto sai no próximo ciclo", published, pending.size());
        }
        return new BatchResult(published, brokerDown);
    }

    /**
     * Envia em rodadas com no máximo um evento por chave: os de chaves diferentes saem juntos, e o próximo da
     * mesma chave só depois do ack do anterior. Assim uma falha no meio não deixa o estorno passar à frente da
     * transferência: depois de qualquer falha, os seguintes daquela chave esperam o próximo lote. Na primeira falha
     * temporária, ou com {@code timeUp}, nada mais é enviado. Os que não saíram não voltam no resultado.
     */
    static List<Outcome> sendInOrder(List<Pending> pending, Function<Pending, CompletableFuture<?>> sender,
                                     BooleanSupplier timeUp) {
        List<Outcome> outcomes = new ArrayList<>(pending.size());
        List<Pending> remaining = pending;
        Set<String> held = new HashSet<>();
        boolean stop = false;
        while (!remaining.isEmpty() && !stop) {
            Set<String> keys = new HashSet<>();
            List<Pending> later = new ArrayList<>();
            List<Pending> round = new ArrayList<>();
            List<CompletableFuture<?>> sent = new ArrayList<>();
            for (Pending event : remaining) {
                if (held.contains(event.key())) {
                    continue;
                }
                if (!keys.add(event.key())) {
                    later.add(event);
                } else if (!stop) {
                    CompletableFuture<?> future = sender.apply(event);
                    round.add(event);
                    sent.add(future);
                    // Sem metadata do broker, cada envio esperaria o max.block.ms inteiro: o primeiro já basta.
                    stop = future.isCompletedExceptionally() && isTransient(await(future));
                }
            }
            for (int i = 0; i < round.size(); i++) {
                Throwable failure = await(sent.get(i));
                if (failure != null) {
                    held.add(round.get(i).key());
                    stop |= isTransient(failure);
                }
                outcomes.add(new Outcome(round.get(i), failure));
            }
            remaining = later;
            stop |= timeUp.getAsBoolean();
        }
        return outcomes;
    }

    private void recordPermanentFailure(Pending event, Throwable failure) {
        Integer attempts = jdbc.sql("""
                UPDATE outbox_events SET attempts = attempts + 1, last_error = :error,
                       failed_at = CASE WHEN attempts + 1 >= :max THEN now() END
                WHERE id = :id RETURNING attempts
                """)
            .param("id", event.id()).param("error", describe(failure)).param("max", maxAttempts)
            .query(Integer.class).single();
        permanentErrors.increment();
        if (attempts >= maxAttempts) {
            poisoned.increment();
            log.error("outbox: evento {} ({}) marcado como venenoso após {} tentativas: {}",
                event.eventId(), event.type(), attempts, describe(failure));
        }
    }

    private CompletableFuture<?> send(Pending event) {
        ProducerRecord<String, String> message = new ProducerRecord<>(topic, event.key(), event.payload());
        message.headers().add("event-id", event.eventId().getBytes(StandardCharsets.UTF_8));
        message.headers().add("event-type", event.type().getBytes(StandardCharsets.UTF_8));
        // Só repassa o que tem o formato do W3C: o consumidor confia no header para continuar o trace.
        if (Traceparent.isValid(event.traceparent())) {
            message.headers().add("traceparent", event.traceparent().getBytes(StandardCharsets.UTF_8));
        }
        try {
            return kafka.send(message);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static Throwable await(CompletableFuture<?> future) {
        try {
            future.get(20, TimeUnit.SECONDS);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("publicação interrompida", e);
        } catch (ExecutionException e) {
            return e.getCause() != null ? e.getCause() : e;
        } catch (TimeoutException e) {
            return e;
        }
    }

    /** Broker fora, timeout ou erro que o próprio Kafka classifica como retentável. */
    static boolean isTransient(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof RetriableException || t instanceof TimeoutException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static String describe(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String text = root.getClass().getSimpleName() + ": " + root.getMessage();
        return text.length() > 500 ? text.substring(0, 500) : text;
    }
}
