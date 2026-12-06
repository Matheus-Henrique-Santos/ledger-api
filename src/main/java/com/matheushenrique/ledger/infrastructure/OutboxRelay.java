package com.matheushenrique.ledger.infrastructure;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publica o outbox no Kafka. Cada lote trava as linhas pendentes com SKIP LOCKED (várias instâncias não
 * publicam o mesmo evento ao mesmo tempo) e só marca published_at depois do ack do broker. Se o processo
 * cair entre o ack e o COMMIT, o evento sai de novo: a entrega é at-least-once e o consumidor deduplica
 * pelo header event-id.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty("ledger.outbox.relay.enabled")
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private record Pending(long id, String eventId, String type, String key, String payload) {}

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final String topic;
    private final int batchSize;

    OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
                @Value("${ledger.outbox.topic}") String topic, @Value("${ledger.outbox.batch-size}") int batchSize) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.topic = topic;
        this.batchSize = batchSize;
    }

    @Bean
    NewTopic ledgerTransfersTopic() {
        return new NewTopic(topic, 3, (short) 1);
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.poll-interval-ms}")
    void publishPending() {
        try {
            Integer published;
            do {
                published = tx.execute(status -> publishBatch());
            } while (published != null && published == batchSize);
        } catch (RuntimeException e) {
            log.warn("outbox: falha ao publicar, nova tentativa no próximo ciclo: {}", e.getMessage());
        }
    }

    private int publishBatch() {
        List<Pending> pending = jdbc.sql("""
                SELECT id, event_id, event_type, partition_key, payload::text AS payload
                FROM outbox_events WHERE published_at IS NULL
                ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED
                """)
            .param("limit", batchSize)
            .query((rs, row) -> new Pending(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"),
                rs.getString("partition_key"), rs.getString("payload")))
            .list();
        for (Pending event : pending) {
            send(event);
            jdbc.sql("UPDATE outbox_events SET published_at = now() WHERE id = :id").param("id", event.id()).update();
        }
        return pending.size();
    }

    private void send(Pending event) {
        ProducerRecord<String, String> message = new ProducerRecord<>(topic, event.key(), event.payload());
        message.headers().add("event-id", event.eventId().getBytes(StandardCharsets.UTF_8));
        message.headers().add("event-type", event.type().getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(message).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("publicação interrompida", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("broker não confirmou o evento " + event.eventId(), e);
        }
    }
}
