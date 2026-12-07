package com.matheushenrique.ledger.infrastructure;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
 * chega aqui). Cada lote trava as linhas pendentes com SKIP LOCKED (várias instâncias não publicam o mesmo
 * evento ao mesmo tempo), dispara todos os envios de uma vez e só marca published_at depois do ack do broker.
 * Se o processo cair entre o ack e o COMMIT, o evento sai de novo: a entrega é at-least-once e o consumidor
 * deduplica pelo header event-id. A ordem por chave (conta de origem) vem do produtor idempotente.
 *
 * <p>Falhas:
 * <ul>
 *   <li>temporárias (broker fora, timeout): o evento fica pendente e o lote para; sai quando o broker volta,
 *       sem gastar tentativas;</li>
 *   <li>definitivas (ex.: mensagem maior que o limite do broker): conta uma tentativa; depois de
 *       {@code max-attempts} o evento é marcado como venenoso (failed_at) e sai da fila sem travar os outros.</li>
 * </ul>
 * Publicados há mais de {@code retention-days} são apagados em lotes.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("ledger.outbox.relay.enabled")
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int PURGE_BATCH = 1_000;

    private record Pending(long id, String eventId, String type, String key, String payload) {}

    private record BatchResult(int published, boolean brokerDown) {}

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final String topic;
    private final int batchSize;
    private final int maxAttempts;
    private final int retentionDays;

    OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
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
        List<Pending> pending = jdbc.sql("""
                SELECT id, event_id, event_type, partition_key, payload::text AS payload
                FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL
                ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED
                """)
            .param("limit", batchSize)
            .query((rs, row) -> new Pending(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"),
                rs.getString("partition_key"), rs.getString("payload")))
            .list();
        // Dispara o lote inteiro antes de esperar: um ack lento não serializa os outros envios.
        List<CompletableFuture<?>> sent = new ArrayList<>(pending.size());
        for (Pending event : pending) {
            sent.add(send(event));
        }
        int published = 0;
        boolean brokerDown = false;
        for (int i = 0; i < pending.size(); i++) {
            Pending event = pending.get(i);
            Throwable failure = await(sent.get(i));
            if (failure == null) {
                jdbc.sql("UPDATE outbox_events SET published_at = now(), last_error = NULL WHERE id = :id")
                    .param("id", event.id()).update();
                published++;
            } else if (isTransient(failure)) {
                brokerDown = true;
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

    private void recordPermanentFailure(Pending event, Throwable failure) {
        Integer attempts = jdbc.sql("""
                UPDATE outbox_events SET attempts = attempts + 1, last_error = :error,
                       failed_at = CASE WHEN attempts + 1 >= :max THEN now() END
                WHERE id = :id RETURNING attempts
                """)
            .param("id", event.id()).param("error", describe(failure)).param("max", maxAttempts)
            .query(Integer.class).single();
        if (attempts >= maxAttempts) {
            log.error("outbox: evento {} ({}) marcado como venenoso após {} tentativas: {}",
                event.eventId(), event.type(), attempts, describe(failure));
        }
    }

    private CompletableFuture<?> send(Pending event) {
        ProducerRecord<String, String> message = new ProducerRecord<>(topic, event.key(), event.payload());
        message.headers().add("event-id", event.eventId().getBytes(StandardCharsets.UTF_8));
        message.headers().add("event-type", event.type().getBytes(StandardCharsets.UTF_8));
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
