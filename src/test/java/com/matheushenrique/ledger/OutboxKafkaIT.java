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
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

@SpringBootTest(properties = {"ledger.outbox.relay.enabled=true", "ledger.outbox.poll-interval-ms=100"})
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
                consumer.poll(Duration.ofMillis(500)).forEach(received::add);
            }
            // espera mais um pouco para garantir que não chega nada além do esperado
            consumer.poll(Duration.ofSeconds(2)).forEach(received::add);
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
            pending = jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL").query(Long.class).single();
        } while (pending > 0 && System.nanoTime() < deadline);
        assertThat(pending).as("eventos ainda pendentes no outbox").isZero();
    }
}
