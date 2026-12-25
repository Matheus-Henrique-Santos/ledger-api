package com.matheushenrique.ledger.infrastructure;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tamanho do outbox para o Prometheus: {@code ledger_outbox_events{state="pending|failed"}},
 * {@code ledger_outbox_oldest_pending_seconds} e {@code ledger_outbox_queue_up} (0 quando a consulta falhou).
 * Existe com o relay ligado ou não: relay desligado com pendentes crescendo é justamente o que o alerta quer ver.
 *
 * <p>A coleta não pode derrubar nem segurar o banco: o resultado fica 5 s em cache (vários scrapes, uma consulta)
 * e a consulta tem statement_timeout curto. Falhou → valores NaN e queue_up 0 até a próxima tentativa.
 */
@Component
class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);
    static final Duration CACHE = Duration.ofSeconds(5);

    record Snapshot(double pending, double failed, double oldestPendingSeconds, boolean up) {
        static final Snapshot DOWN = new Snapshot(Double.NaN, Double.NaN, Double.NaN, false);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private Snapshot last = Snapshot.DOWN;
    private long takenAt;
    private boolean taken;

    OutboxMetrics(JdbcClient jdbc, TransactionTemplate tx, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = tx;
        Gauge.builder("ledger.outbox.events", this, m -> m.snapshot().pending())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "pending").register(registry);
        Gauge.builder("ledger.outbox.events", this, m -> m.snapshot().failed())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "failed").register(registry);
        Gauge.builder("ledger.outbox.oldest.pending", this, m -> m.snapshot().oldestPendingSeconds())
            .description("Idade do evento pendente mais antigo (0 sem pendentes)")
            .baseUnit("seconds").register(registry);
        Gauge.builder("ledger.outbox.queue.up", this, m -> m.snapshot().up() ? 1 : 0)
            .description("1 se a última leitura do outbox deu certo")
            .register(registry);
    }

    /** Lê do banco no máximo uma vez a cada {@link #CACHE}; os quatro gauges de um scrape usam a mesma leitura. */
    synchronized Snapshot snapshot() {
        long now = System.nanoTime();
        if (taken && now - takenAt < CACHE.toNanos()) {
            return last;
        }
        taken = true;
        takenAt = now;
        try {
            last = tx.execute(status -> {
                jdbc.sql("SET LOCAL statement_timeout = '1500ms'").update();
                return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE failed_at IS NULL) AS pending,
                               count(*) FILTER (WHERE failed_at IS NOT NULL) AS failed,
                               COALESCE(EXTRACT(EPOCH FROM now() - min(created_at) FILTER (WHERE failed_at IS NULL)), 0)
                                   AS oldest
                        FROM outbox_events WHERE published_at IS NULL
                        """)
                    .query((rs, row) -> new Snapshot(rs.getLong("pending"), rs.getLong("failed"),
                        Math.max(0, rs.getDouble("oldest")), true))
                    .single();
            });
        } catch (RuntimeException e) {
            log.warn("métricas do outbox: leitura falhou ({})", e.getMessage());
            last = Snapshot.DOWN;
        }
        return last;
    }
}
