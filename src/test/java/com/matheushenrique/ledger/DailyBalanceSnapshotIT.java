package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.StatementRepository.Line;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Snapshot diário: idempotente, fecha pelo dia local de SP e o extrato continua com o saldo certo partindo dele. */
@SpringBootTest
@Import({PostgresContainerConfig.class, DailyBalanceSnapshotIT.ClockConfig.class})
class DailyBalanceSnapshotIT {

    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2026-12-01T15:00:00Z"));
        }
    }

    @Autowired
    LedgerService ledger;

    @Autowired
    ApiClientService clients;

    @Autowired
    MutableClock clock;

    @Autowired
    JdbcClient jdbc;

    private void move(Caller caller, UUID from, UUID to, long cents) {
        ledger.post(caller, "Movimento", List.of(Posting.debit(from, Money.ofCents(cents)), Posting.credit(to, Money.ofCents(cents))));
    }

    private List<Line> fullStatement(Caller caller, UUID account) {
        List<Line> lines = new ArrayList<>();
        Long cursor = null;
        do {
            LedgerService.StatementPage page = ledger.statement(caller, account, cursor, 3);
            lines.addAll(page.lines());
            cursor = page.nextBeforeSeq();
        } while (cursor != null);
        return lines;
    }

    /** Saldo após cada linha, do mais recente para o mais antigo, recalculado do zero para comparar. */
    private static List<Long> expectedBalances(List<Line> newestFirst) {
        List<Long> running = new ArrayList<>();
        long balance = 0;
        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            Line line = newestFirst.get(i);
            balance += line.direction() == Posting.Direction.CREDIT ? line.amount().cents() : -line.amount().cents();
            running.addFirst(balance);
        }
        return running;
    }

    private long snapshotRows(UUID account) {
        return jdbc.sql("SELECT COUNT(*) FROM daily_balances WHERE account_id = :id").param("id", account).query(Long.class).single();
    }

    @Test
    void closesEachLocalDayOnceAndStatementBalancesStayExact() {
        Caller caller = clients.register("snapshot", true).caller();
        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        UUID bia = ledger.openCustomerAccount(caller, "Bia", "11222333000181").id();

        // 01/12 (dia local SP): 5 depósitos e uma transferência.
        for (int i = 0; i < 5; i++) {
            move(caller, SETTLEMENT, ana, 1_000);
        }
        move(caller, ana, bia, 1_500);
        // 01/12 23:30 em SP = 02/12 02:30 UTC: ainda é o dia 01 local.
        clock.set(Instant.parse("2026-12-02T02:30:00Z"));
        move(caller, SETTLEMENT, ana, 200);
        // 02/12 00:10 em SP: já é o dia 02 local, fica fora do fechamento do dia 01.
        clock.set(Instant.parse("2026-12-02T03:10:00Z"));
        move(caller, ana, SETTLEMENT, 50);

        LedgerService.SnapshotResult first = ledger.snapshotDailyBalances();
        assertThat(first.day()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(first.accounts()).isGreaterThanOrEqualTo(3);
        long anaDay1 = jdbc.sql("SELECT balance_cents FROM daily_balances WHERE account_id = :id AND day = DATE '2026-12-01'")
            .param("id", ana).query(Long.class).single();
        assertThat(anaDay1).isEqualTo(5_000 - 1_500 + 200);

        assertThat(ledger.snapshotDailyBalances().accounts()).isZero();
        assertThat(snapshotRows(ana)).isEqualTo(1);

        clock.set(Instant.parse("2026-12-02T18:00:00Z"));
        move(caller, ana, bia, 300);
        move(caller, SETTLEMENT, ana, 75);
        List<Line> day2 = fullStatement(caller, ana);
        assertThat(day2).extracting(l -> l.balanceAfter().cents()).containsExactlyElementsOf(expectedBalances(day2));
        assertThat(day2.getFirst().balanceAfter()).isEqualTo(ledger.account(caller, ana).balance());

        clock.set(Instant.parse("2026-12-03T12:00:00Z"));
        assertThat(ledger.snapshotDailyBalances().day()).isEqualTo(LocalDate.of(2026, 12, 2));
        assertThat(snapshotRows(ana)).isEqualTo(2);
        long anaDay2 = jdbc.sql("SELECT balance_cents FROM daily_balances WHERE account_id = :id AND day = DATE '2026-12-02'")
            .param("id", ana).query(Long.class).single();
        assertThat(anaDay2).isEqualTo(ledger.account(caller, ana).balance().cents());

        // Snapshot exatamente na última partida: o extrato não pode virar zero nessa linha.
        List<Line> afterSnapshots = fullStatement(caller, ana);
        assertThat(afterSnapshots).hasSize(10);
        assertThat(afterSnapshots).extracting(l -> l.balanceAfter().cents())
            .containsExactlyElementsOf(expectedBalances(afterSnapshots));

        // Conta sem movimento no dia 03 não ganha snapshot novo; o dia já fechado não duplica.
        clock.set(Instant.parse("2026-12-04T12:00:00Z"));
        ledger.snapshotDailyBalances();
        ledger.snapshotDailyBalances();
        assertThat(snapshotRows(ana)).isEqualTo(2);
        assertThat(snapshotRows(bia)).isEqualTo(2);
    }
}
