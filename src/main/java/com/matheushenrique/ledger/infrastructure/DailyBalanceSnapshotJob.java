package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.LedgerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Fecha o dia anterior logo depois da meia-noite local; se o serviço ficou fora, a próxima execução recupera tudo. */
@Component
class DailyBalanceSnapshotJob {

    private static final Logger log = LoggerFactory.getLogger(DailyBalanceSnapshotJob.class);

    private final LedgerService ledger;

    DailyBalanceSnapshotJob(LedgerService ledger) {
        this.ledger = ledger;
    }

    @Scheduled(cron = "${ledger.snapshots.cron:0 5 0 * * *}", zone = "${ledger.time-zone:America/Sao_Paulo}")
    void closeYesterday() {
        LedgerService.SnapshotResult result = ledger.snapshotDailyBalances();
        log.info("snapshot diário de saldo: dia {} fechado, {} contas", result.day(), result.accounts());
    }
}
