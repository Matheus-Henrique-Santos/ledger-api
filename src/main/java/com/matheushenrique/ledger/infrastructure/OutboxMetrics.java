package com.matheushenrique.ledger.infrastructure;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tamanho do outbox para o Prometheus: {@code ledger_outbox_events{state="pending|failed"}},
 * {@code ledger_outbox_oldest_pending_seconds} e {@code ledger_outbox_queue_up} (0 quando a leitura falhou ou está
 * velha). Existe com o relay ligado ou não: relay desligado com pendentes crescendo é o que o alerta quer ver.
 *
 * <p>A coleta nunca toca o banco: um agendamento lê a cada 5 s (consultas só de leitura, nos índices parciais, com
 * statement_timeout curto) e os gauges só devolvem a última leitura. Pool de conexões esgotado ou banco lento atrasa
 * a leitura, não o scrape, e as outras métricas (latência, operações) continuam saindo.
 */
@Component
class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);
    /** Leitura mais velha que isto conta como falha (queue_up 0), mesmo que a última tenha dado certo. */
    static final Duration STALE_AFTER = Duration.ofSeconds(30);

    record Snapshot(double pending, double failed, double oldestPendingSeconds, long readAtNanos) {
        static final Snapshot NONE = new Snapshot(Double.NaN, Double.NaN, Double.NaN, Long.MIN_VALUE);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private volatile Snapshot last = Snapshot.NONE;

    OutboxMetrics(JdbcClient jdbc, PlatformTransactionManager transactions, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setReadOnly(true);
        Gauge.builder("ledger.outbox.events", this, m -> m.last.pending())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "pending").register(registry);
        Gauge.builder("ledger.outbox.events", this, m -> m.last.failed())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "failed").register(registry);
        Gauge.builder("ledger.outbox.oldest.pending", this, m -> m.last.oldestPendingSeconds())
            .description("Idade do evento pendente mais antigo (0 sem pendentes)")
            .baseUnit("seconds").register(registry);
        Gauge.builder("ledger.outbox.queue.up", this, m -> m.isUp() ? 1 : 0)
            .description("1 se a leitura do outbox deu certo nos últimos 30 s")
            .register(registry);
    }

    boolean isUp() {
        Snapshot snapshot = last;
        return snapshot.readAtNanos() != Long.MIN_VALUE
            && System.nanoTime() - snapshot.readAtNanos() < STALE_AFTER.toNanos();
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.metrics-interval-ms:5000}")
    void refresh() {
        try {
            Snapshot read = tx.execute(status -> {
                jdbc.sql("SET LOCAL statement_timeout = '1500ms'").update();
                record Pending(long count, double oldest) {}
                // Pendentes pelo outbox_pending_idx; falhos (raros) pelo outbox_failed_idx.
                Pending pending = jdbc.sql("""
                        SELECT count(*) AS n, COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0) AS oldest
                        FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL
                        """)
                    .query((rs, row) -> new Pending(rs.getLong("n"), Math.max(0, rs.getDouble("oldest"))))
                    .single();
                long failed = jdbc.sql("""
                        SELECT count(*) FROM outbox_events WHERE failed_at IS NOT NULL AND published_at IS NULL
                        """)
                    .query(Long.class).single();
                return new Snapshot(pending.count(), failed, pending.oldest(), System.nanoTime());
            });
            if (read != null) {
                last = read;
            }
        } catch (RuntimeException e) {
            // Mantém a última leitura; queue_up cai para 0 quando ela passar de 30 s.
            log.warn("métricas do outbox: leitura falhou ({})", e.getMessage());
        }
    }
}
