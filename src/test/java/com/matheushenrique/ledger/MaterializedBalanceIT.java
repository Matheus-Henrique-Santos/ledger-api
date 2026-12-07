package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.application.ReconciliationRepository.Report;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Saldo materializado: sempre igual à soma das partidas, protegido contra escrita direta e conferido pela conciliação. */
@SpringBootTest(properties = {"ledger.reconciliation.initial-delay-ms=0", "ledger.reconciliation.interval-ms=150"})
@Import(PostgresContainerConfig.class)
class MaterializedBalanceIT {

    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    LedgerService ledger;

    @Autowired
    ApiClientService clients;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    @Qualifier("ledger")
    HealthIndicator ledgerHealth;

    Caller caller;

    @BeforeEach
    void registerApiClient() {
        caller = clients.register("teste", true).caller();
    }

    private UUID funded(String document, long cents) {
        UUID id = ledger.openCustomerAccount(caller, "Cliente", document).id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(cents)), Posting.credit(id, Money.ofCents(cents))));
        return id;
    }

    private long summed(UUID account) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE direction WHEN 'CREDIT' THEN amount_cents ELSE -amount_cents END), 0)
                FROM postings WHERE account_id = :id
                """).param("id", account).query(Long.class).single();
    }

    private long materialized(UUID account) {
        return jdbc.sql("SELECT balance_cents FROM account_balances WHERE account_id = :id")
            .param("id", account).query(Long.class).single();
    }

    @Test
    void materializedBalanceEqualsPostingsAfterAThousandRandomEntries() {
        Random random = new Random(20261207L);
        List<UUID> accounts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            accounts.add(funded(i % 2 == 0 ? "52998224725" : "11222333000181", 50_000));
        }
        int accepted = 0;
        int refused = 0;
        for (int i = 0; i < 1_000; i++) {
            UUID from = accounts.get(random.nextInt(accounts.size()));
            UUID to = accounts.get(random.nextInt(accounts.size()));
            if (from.equals(to)) {
                from = SETTLEMENT; // depósito: repõe dinheiro, senão as contas secam e quase tudo vira recusa
            }
            Money amount = Money.ofCents(1 + random.nextInt(9_000));
            try {
                if (random.nextInt(4) == 0) {
                    // Lançamento com três partidas: parte vai para o destino e parte para a liquidação.
                    long cents = Math.max(2, amount.cents());
                    ledger.post(caller, "Rateio " + i, List.of(
                        Posting.debit(from, Money.ofCents(cents)),
                        Posting.credit(to, Money.ofCents(cents / 2)),
                        Posting.credit(SETTLEMENT, Money.ofCents(cents - cents / 2))));
                } else {
                    ledger.post(caller, "Movimento " + i, List.of(Posting.debit(from, amount), Posting.credit(to, amount)));
                }
                accepted++;
            } catch (LedgerRuleViolation e) {
                assertThat(e.code()).isEqualTo(LedgerRuleViolation.Code.INSUFFICIENT_FUNDS);
                refused++;
            }
        }
        assertThat(accepted).isGreaterThan(300);
        assertThat(refused).isPositive();
        for (UUID account : accounts) {
            assertThat(materialized(account)).as("conta %s", account).isEqualTo(summed(account));
            assertThat(ledger.account(caller, account).balance().cents()).isEqualTo(summed(account));
            assertThat(materialized(account)).isNotNegative();
        }
        assertThat(materialized(SETTLEMENT)).isEqualTo(summed(SETTLEMENT));
        long version = jdbc.sql("SELECT version FROM account_balances WHERE account_id = :id")
            .param("id", accounts.getFirst()).query(Long.class).single();
        long lines = jdbc.sql("SELECT COUNT(*) FROM postings WHERE account_id = :id")
            .param("id", accounts.getFirst()).query(Long.class).single();
        assertThat(version).isEqualTo(lines);
        assertThat(ledger.reconcile().mismatchedBalances()).isZero();
        assertThat(refused + accepted).isEqualTo(1_000);
    }

    @Test
    void directWritesAreRejectedAndDivergenceTakesHealthDown() throws Exception {
        UUID ana = funded("52998224725", 1_000);
        assertThatThrownBy(() -> jdbc.sql("UPDATE account_balances SET balance_cents = 999999 WHERE account_id = :id")
                .param("id", ana).update())
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("maintained by triggers");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM account_balances WHERE account_id = :id").param("id", ana).update())
            .isInstanceOf(DataAccessException.class);
        assertThat(waitForHealth(Status.UP)).isEqualTo(Status.UP);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        // Simula corrupção por fora dos gatilhos (replica desliga os gatilhos só nesta transação).
        tx.executeWithoutResult(s -> {
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql("UPDATE account_balances SET balance_cents = balance_cents + 1 WHERE account_id = :id").param("id", ana).update();
        });
        try {
            Report report = ledger.reconcile();
            assertThat(report.mismatchedBalances()).isEqualTo(1);
            assertThat(report.consistent()).isFalse();
            assertThat(waitForHealth(Status.DOWN)).isEqualTo(Status.DOWN);
        } finally {
            tx.executeWithoutResult(s -> {
                jdbc.sql("SET LOCAL session_replication_role = replica").update();
                jdbc.sql("UPDATE account_balances SET balance_cents = balance_cents - 1 WHERE account_id = :id").param("id", ana).update();
            });
        }
        assertThat(ledger.reconcile().mismatchedBalances()).isZero();
        assertThat(waitForHealth(Status.UP)).isEqualTo(Status.UP);
    }

    @Test
    void foreignAccountAnswers404WithoutWaitingForItsLock() throws Exception {
        UUID victim = funded("52998224725", 1_000);
        Caller intruder = clients.register("intruso", true).caller();
        UUID own = ledger.openCustomerAccount(intruder, "Intruso", "11222333000181").id();
        ledger.post(intruder, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(500)), Posting.credit(own, Money.ofCents(500))));

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.sql("SELECT id FROM accounts WHERE id = :id FOR UPDATE").param("id", victim).query(UUID.class).single();
                locked.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                Future<?> transfer = pool.submit(() -> ledger.transfer(intruder, "intruso-" + UUID.randomUUID(), own, victim,
                    Money.ofCents(100), "Pix"));
                long start = System.nanoTime();
                Throwable failure = null;
                try {
                    transfer.get(3, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failure = e.getCause();
                }
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
                assertThat(failure).isInstanceOf(LedgerRuleViolation.class);
                assertThat(((LedgerRuleViolation) failure).code()).isEqualTo(LedgerRuleViolation.Code.ACCOUNT_NOT_FOUND);
                assertThatThrownBy(() -> ledger.post(intruder, "Saque alheio",
                        List.of(Posting.debit(victim, Money.ofCents(1)), Posting.credit(own, Money.ofCents(1)))))
                    .isInstanceOf(LedgerRuleViolation.class)
                    .extracting(e -> ((LedgerRuleViolation) e).code())
                    .isEqualTo(LedgerRuleViolation.Code.ACCOUNT_NOT_FOUND);
            } finally {
                release.countDown();
                holder.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(materialized(own)).isEqualTo(500);
        assertThat(materialized(victim)).isEqualTo(1_000);
    }

    private Status waitForHealth(Status expected) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Status status;
        do {
            status = ledgerHealth.health().getStatus();
            if (status.equals(expected)) {
                return status;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < until);
        return status;
    }
}
