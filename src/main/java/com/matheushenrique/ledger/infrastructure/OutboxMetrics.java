package com.matheushenrique.ledger.infrastructure;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Tamanho do outbox para o Prometheus: {@code ledger_outbox_events{state="pending|failed"}},
 * {@code ledger_outbox_oldest_pending_seconds} e {@code ledger_outbox_queue_up} (0 quando a leitura falhou ou está
 * velha). Existe com o relay ligado ou não: relay desligado com pendentes crescendo é o que o alerta quer ver.
 *
 * <p>A coleta nunca toca o banco: uma thread própria lê a cada 5 s (consultas só de leitura, nos índices parciais, com
 * statement_timeout curto) e os gauges só devolvem a última leitura. Pool de conexões esgotado ou banco lento atrasa
 * a leitura, não o scrape, e as outras métricas (latência, operações) continuam saindo. A thread não é a do
 * {@code @Scheduled}: lá o relay pode ficar parado até um minuto com o Kafka fora, justo quando esta leitura importa.
 * Leitura velha (mais de 30 s) vira NaN nos gauges e queue_up 0, para o painel não mostrar a fila "estável".
 */
@Component
class OutboxMetrics implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);
    /** Leitura mais velha que isto conta como falha (queue_up 0), mesmo que a última tenha dado certo. */
    static final Duration STALE_AFTER = Duration.ofSeconds(30);

    record Snapshot(double pending, double failed, double oldestPendingSeconds, long readAtNanos) {
        static final Snapshot NONE = new Snapshot(Double.NaN, Double.NaN, Double.NaN, Long.MIN_VALUE);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final long intervalMs;
    private volatile Snapshot last = Snapshot.NONE;
    private volatile ScheduledExecutorService reader;

    OutboxMetrics(JdbcClient jdbc, PlatformTransactionManager transactions, MeterRegistry registry,
                  @Value("${ledger.outbox.metrics-interval-ms:5000}") long intervalMs) {
        this.jdbc = jdbc;
        this.intervalMs = intervalMs;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setReadOnly(true);
        Gauge.builder("ledger.outbox.events", this, m -> m.fresh().pending())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "pending").register(registry);
        Gauge.builder("ledger.outbox.events", this, m -> m.fresh().failed())
            .description("Eventos do outbox ainda não publicados no Kafka")
            .tag("state", "failed").register(registry);
        Gauge.builder("ledger.outbox.oldest.pending", this, m -> m.fresh().oldestPendingSeconds())
            .description("Idade do evento pendente mais antigo (0 sem pendentes)")
            .baseUnit("seconds").register(registry);
        Gauge.builder("ledger.outbox.queue.up", this, m -> m.isUp() ? 1 : 0)
            .description("1 se a leitura do outbox deu certo nos últimos 30 s")
            .register(registry);
    }

    @Override
    public void start() {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "outbox-metrics");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::refresh, 0, intervalMs, TimeUnit.MILLISECONDS);
        reader = executor;
    }

    @Override
    public void stop() {
        ScheduledExecutorService executor = reader;
        reader = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return reader != null;
    }

    private Snapshot fresh() {
        return isUp() ? last : Snapshot.NONE;
    }

    boolean isUp() {
        Snapshot snapshot = last;
        return snapshot.readAtNanos() != Long.MIN_VALUE
            && System.nanoTime() - snapshot.readAtNanos() < STALE_AFTER.toNanos();
    }

    void refresh() {
        try {
            Snapshot read = tx.execute(status -> {
                jdbc.sql("SET LOCAL statement_timeout = '1500ms'").update();
                // Pendentes pelo outbox_pending_idx (o mais antigo é o 1º do índice); falhos (raros) pelo
                // outbox_failed_idx. Uma exceção aqui não pode escapar: pararia o agendamento de vez.
                long pending = jdbc.sql("""
                        SELECT count(*) FROM outbox_events WHERE published_at IS NULL AND failed_at IS NULL
                        """)
                    .query(Long.class).single();
                double oldest = jdbc.sql("""
                        SELECT COALESCE((SELECT EXTRACT(EPOCH FROM now() - created_at) FROM outbox_events
                                         WHERE published_at IS NULL AND failed_at IS NULL ORDER BY id LIMIT 1), 0)
                        """)
                    .query(Double.class).single();
                long failed = jdbc.sql("""
                        SELECT count(*) FROM outbox_events WHERE failed_at IS NOT NULL AND published_at IS NULL
                        """)
                    .query(Long.class).single();
                return new Snapshot(pending, failed, Math.max(0, oldest), System.nanoTime());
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
