package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;

@SpringBootTest(properties = {"ledger.outbox.relay.enabled=true", "ledger.outbox.poll-interval-ms=100",
    "ledger.outbox.max-attempts=3", "ledger.outbox.cleanup-interval-ms=300"})
@Import({PostgresContainerConfig.class, OutboxKafkaIT.KafkaConfig.class})
class OutboxKafkaIT {

    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    ApiClientService clients;

    /** Cliente de API (admin) novo a cada teste; as contas criadas pertencem a ele. */
    Caller caller;
    String bearer;

    @BeforeEach
    void registerApiClient() {
        ApiClientService.Issued issued = clients.register("teste", true);
        caller = issued.caller();
        bearer = "Bearer " + issued.apiKey();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class KafkaConfig {
        @Bean
        @ServiceConnection
        KafkaContainer kafka() {
            return new KafkaContainer("apache/kafka:4.1.0");
        }
    }

    @Autowired
    LedgerService ledger;

    @Autowired
    KafkaContainer kafka;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    @Test
    void everyCommittedTransferIsPublishedOnceAndNothingElse() {
        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        UUID bia = ledger.openCustomerAccount(caller, "Bia", "11222333000181").id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(1_000)), Posting.credit(ana, Money.ofCents(1_000))));

        Set<String> transferIds = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            transferIds.add(ledger.transfer(caller, "evento-" + i + "-" + UUID.randomUUID(), ana, bia, Money.ofCents(100), "Pix " + i)
                .transfer().id().toString());
        }
        String replayKey = "evento-replay-" + UUID.randomUUID();
        transferIds.add(ledger.transfer(caller, replayKey, ana, bia, Money.ofCents(50), "Repetido").transfer().id().toString());
        assertThat(ledger.transfer(caller, replayKey, ana, bia, Money.ofCents(50), "Repetido").replayed()).isTrue();
        assertThatThrownBy(() -> ledger.transfer(caller, "evento-recusado-" + UUID.randomUUID(), ana, bia, Money.ofCents(5_000), "Sem saldo"))
            .isInstanceOf(LedgerRuleViolation.class);

        List<ConsumerRecord<String, String>> received = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("ledger.transfers"));
            long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (received.size() < 4 && System.nanoTime() < until) {
                // Só as mensagens deste teste: outros testes da classe publicam no mesmo tópico.
                consumer.poll(Duration.ofMillis(500)).forEach(r -> { if (ana.toString().equals(r.key())) received.add(r); });
            }
            // espera mais um pouco para garantir que não chega nada além do esperado
            consumer.poll(Duration.ofSeconds(2)).forEach(r -> { if (ana.toString().equals(r.key())) received.add(r); });
        }

        assertThat(received).hasSize(4);
        Set<String> eventIds = new HashSet<>();
        Set<String> publishedTransfers = new HashSet<>();
        for (ConsumerRecord<String, String> record : received) {
            assertThat(record.key()).isEqualTo(ana.toString());
            eventIds.add(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8));
            assertThat(record.value()).contains("TransferCompleted").doesNotContain("Pix");
            publishedTransfers.add(record.value().replaceAll(".*\"transferId\":\\s*\"([0-9a-f-]{36})\".*", "$1"));
        }
        assertThat(eventIds).hasSize(4);
        assertThat(publishedTransfers).isEqualTo(transferIds);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        long pending;
        do {
            pending = jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL AND event_type = 'TransferCompleted'")
                .query(Long.class).single();
        } while (pending > 0 && System.nanoTime() < deadline);
        assertThat(pending).as("eventos ainda pendentes no outbox").isZero();
    }

    @Test
    void reversalNeverReachesTheTopicBeforeItsTransfer() throws Exception {
        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        UUID bia = ledger.openCustomerAccount(caller, "Bia", "11222333000181").id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(500)), Posting.credit(ana, Money.ofCents(500))));

        try (Connection otherRelay = dataSource.getConnection(); Connection rowLock = dataSource.getConnection();
             Statement relay = otherRelay.createStatement(); Statement row = rowLock.createStatement()) {
            // Outra instância publicando: enquanto ela segura a trava do relay, esta não publica nada.
            otherRelay.setAutoCommit(false);
            relay.execute("SELECT pg_advisory_xact_lock(4815160001)");
            UUID entry = ledger.transfer(caller, "ordem-" + UUID.randomUUID(), ana, bia, Money.ofCents(100), "Pix").transfer().entryId();
            ledger.reverse(caller, entry);
            Thread.sleep(700);
            assertThat(unpublished(ana)).as("um relay por vez").isEqualTo(2);

            // Transferência presa em outra transação: o estorno espera em vez de passar na frente.
            rowLock.setAutoCommit(false);
            row.execute("SELECT 1 FROM outbox_events WHERE event_type = 'TransferCompleted' AND partition_key = '" + ana + "' FOR UPDATE");
            otherRelay.rollback();
            Thread.sleep(700);
            assertThat(unpublished(ana)).as("estorno não ultrapassa a transferência").isEqualTo(2);
            rowLock.rollback();
        }

        List<String> types = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("ledger.transfers"));
            long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (types.size() < 2 && System.nanoTime() < until) {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                    if (ana.toString().equals(r.key())) {
                        types.add(new String(r.headers().lastHeader("event-type").value(), StandardCharsets.UTF_8));
                    }
                });
            }
        }
        assertThat(types).containsExactly("TransferCompleted", "EntryReversed");
    }

    private long unpublished(UUID key) {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE partition_key = :key AND published_at IS NULL")
            .param("key", key.toString()).query(Long.class).single();
    }

    @Test
    void traceparentRecordedWithTheEventTravelsInTheKafkaHeader() {
        // Gravado como o JdbcTransferEvents grava dentro de um pedido rastreado; o forjado não pode ser repassado.
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String key = "rastreio-" + UUID.randomUUID();
        UUID traced = UUID.randomUUID();
        UUID forged = UUID.randomUUID();
        for (Object[] row : List.of(new Object[] {traced, traceparent}, new Object[] {forged, "00-xyz\r\nX-Injetado: 1"})) {
            jdbc.sql("""
                    INSERT INTO outbox_events (event_id, event_type, aggregate_id, partition_key, payload, created_at, traceparent)
                    VALUES (:id, 'Rastreio', :id, :key, '{}'::jsonb, now(), :traceparent)
                    """)
                .param("id", row[0]).param("key", key).param("traceparent", row[1])
                .update();
        }

        Map<String, String> headers = new java.util.HashMap<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("ledger.transfers"));
            long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (headers.size() < 2 && System.nanoTime() < until) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(record.key())) {
                        String eventId = new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8);
                        var header = record.headers().lastHeader("traceparent");
                        headers.put(eventId, header == null ? "" : new String(header.value(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        assertThat(headers).containsEntry(traced.toString(), traceparent).containsEntry(forged.toString(), "");
    }

    @Test
    void poisonEventIsMarkedFailedAfterMaxAttemptsAndDoesNotBlockTheQueue() {
        // Evento maior que o limite do produtor (1 MB): o Kafka recusa sempre, de forma definitiva.
        UUID poisonId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO outbox_events (event_id, event_type, aggregate_id, partition_key, payload, created_at)
                VALUES (:id, 'Poison', :id, 'veneno', jsonb_build_object('blob', repeat('x', 1200000)), now())
                """)
            .param("id", poisonId)
            .update();

        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        UUID bia = ledger.openCustomerAccount(caller, "Bia", "11222333000181").id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(500)), Posting.credit(ana, Money.ofCents(500))));
        String transferId = ledger.transfer(caller, "depois-do-veneno-" + UUID.randomUUID(), ana, bia, Money.ofCents(100), "Pix")
            .transfer().id().toString();

        boolean delivered = false;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("ledger.transfers"));
            long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (!delivered && System.nanoTime() < until) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    delivered |= record.value().contains(transferId);
                }
            }
        }
        assertThat(delivered).as("a transferência depois do evento venenoso foi publicada").isTrue();

        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        Map<String, Object> poison;
        do {
            poison = jdbc.sql("SELECT attempts, failed_at IS NOT NULL AS failed, published_at IS NULL AS unpublished, last_error FROM outbox_events WHERE event_id = :id")
                .param("id", poisonId).query().singleRow();
        } while (!Boolean.TRUE.equals(poison.get("failed")) && System.nanoTime() < deadline);
        assertThat(poison.get("failed")).isEqualTo(true);
        assertThat(poison.get("attempts")).isEqualTo(3);
        assertThat(poison.get("unpublished")).isEqualTo(true);
        assertThat((String) poison.get("last_error")).contains("RecordTooLarge");
    }

    @Test
    void publishedEventsOlderThanRetentionArePurged() {
        UUID old = UUID.randomUUID();
        UUID recent = UUID.randomUUID();
        for (Object[] row : new Object[][] {{old, 8}, {recent, 6}}) {
            jdbc.sql("""
                    INSERT INTO outbox_events (event_id, event_type, aggregate_id, partition_key, payload, created_at, published_at)
                    VALUES (:id, 'Antigo', :id, 'k', '{}'::jsonb, now() - make_interval(days => :days), now() - make_interval(days => :days))
                    """)
                .param("id", row[0]).param("days", row[1]).update();
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long remaining;
        do {
            remaining = jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_id = :id").param("id", old).query(Long.class).single();
        } while (remaining > 0 && System.nanoTime() < deadline);
        assertThat(remaining).as("publicado há 8 dias apagado").isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE event_id = :id").param("id", recent).query(Long.class).single())
            .as("publicado há 6 dias mantido").isEqualTo(1L);
    }
}
