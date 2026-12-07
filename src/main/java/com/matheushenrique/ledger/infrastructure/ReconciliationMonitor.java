package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.ReconciliationRepository.Report;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Concilia o razão periodicamente e expõe o último resultado como health "ledger".
 * O health lê o resultado guardado, sem varrer o banco a cada chamada.
 */
@Component("ledger")
class ReconciliationMonitor implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationMonitor.class);

    private final LedgerService ledger;
    private final AtomicReference<Report> last = new AtomicReference<>();

    ReconciliationMonitor(LedgerService ledger) {
        this.ledger = ledger;
    }

    @Scheduled(initialDelayString = "${ledger.reconciliation.initial-delay-ms:10000}",
               fixedDelayString = "${ledger.reconciliation.interval-ms:300000}")
    Report reconcile() {
        Report report = ledger.reconcile();
        last.set(report);
        if (!report.consistent()) {
            log.error("conciliação: razão inconsistente {}", report);
        }
        return report;
    }

    @Override
    public Health health() {
        Report report = last.get();
        if (report == null) {
            return Health.unknown().withDetail("reason", "conciliação ainda não rodou").build();
        }
        Health.Builder builder = report.consistent() ? Health.up() : Health.down();
        return builder
            .withDetail("postingsTotalCents", report.postingsTotalCents())
            .withDetail("unbalancedEntries", report.unbalancedEntries())
            .withDetail("entriesWithoutPostings", report.entriesWithoutPostings())
            .withDetail("mismatchedTransfers", report.mismatchedTransfers())
            .withDetail("mismatchedBalances", report.mismatchedBalances())
            .build();
    }
}
