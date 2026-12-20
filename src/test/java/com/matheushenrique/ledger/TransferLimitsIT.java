package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import com.matheushenrique.ledger.domain.TransferLimits;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfig.class, TransferLimitsIT.ClockConfig.class})
class TransferLimitsIT {

    /** 14:00 em São Paulo. */
    private static final Instant AFTERNOON = Instant.parse("2026-12-07T17:00:00Z");
    /** 21:00 em São Paulo. */
    private static final Instant NIGHT = Instant.parse("2026-12-08T00:00:00Z");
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
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(AFTERNOON);
        }
    }

    @Autowired
    LedgerService ledger;

    @Autowired
    MutableClock clock;

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcClient jdbc;

    @Value("${local.server.port}")
    int port;

    @BeforeEach
    void afternoon() {
        clock.set(AFTERNOON);
    }

    private UUID funded(String document, long cents) {
        UUID id = ledger.openCustomerAccount(caller, "Cliente", document).id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(cents)), Posting.credit(id, Money.ofCents(cents))));
        return id;
    }

    private static String key() {
        return "lim-" + UUID.randomUUID();
    }

    private static Code codeOf(Throwable t) {
        return ((LedgerRuleViolation) t).code();
    }

    @Test
    void dailyLimitRefusesAboveDefault() {
        UUID ana = funded("52998224725", 1_000_000);
        UUID bia = funded("11222333000181", 1);

        assertThatThrownBy(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(600_000), "Grande"))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.LIMIT_EXCEEDED))
            .hasMessageContaining("limite diário");
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(500_000), "No limite");
        assertThatThrownBy(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(1), "Um centavo a mais"))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.LIMIT_EXCEEDED));

        clock.set(AFTERNOON.plusSeconds(24 * 3600));
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(1), "Dia seguinte");
    }

    @Test
    void concurrentTransfersNeverExceedTheDailyLimit() throws Exception {
        UUID ana = funded("52998224725", 2_000_000);
        UUID bia = funded("11222333000181", 1);
        AtomicInteger ok = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        ledger.transfer(caller, key(), ana, bia, Money.ofCents(60_000), "Concorrente");
                        ok.incrementAndGet();
                    } catch (LedgerRuleViolation e) {
                        assertThat(e.code()).isEqualTo(Code.LIMIT_EXCEEDED);
                    }
                    return null;
                }));
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        }
        for (Future<?> f : futures) {
            f.get();
        }
        assertThat(ok.get()).isEqualTo(8);
        assertThat(ledger.limits(caller, ana).usedToday()).isEqualTo(Money.ofCents(480_000));
    }

    @Test
    void nightLimitAppliesBetweenEightPmAndSixAm() {
        UUID ana = funded("52998224725", 1_000_000);
        UUID bia = funded("11222333000181", 1);
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(300_000), "De tarde não conta na noite");

        clock.set(NIGHT);
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(100_000), "Noite inteira");
        assertThatThrownBy(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(1), "Passou"))
            .hasMessageContaining("limite noturno");

        LedgerService.LimitsView view = ledger.limits(caller, ana);
        assertThat(view.usedTonight()).isEqualTo(Money.ofCents(100_000));
        // 08/12 00:00Z ainda é 07/12 21:00 em São Paulo: o dia local soma a tarde e a noite
        assertThat(view.usedToday()).isEqualTo(Money.ofCents(400_000));
    }

    @Test
    void transferThatWaitsForTheLockAcrossMidnightStillCountsOnItsOwnDay() throws Exception {
        UUID ana = funded("52998224725", 1_000_000);
        UUID bia = funded("11222333000181", 1);
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(500_000), "Limite do dia inteiro");

        clock.set(Instant.parse("2026-12-08T02:59:59Z")); // 23:59:59 em São Paulo
        try (ExecutorService pool = Executors.newSingleThreadExecutor(); Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lock = other.prepareStatement("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, ana);
                lock.execute();
            }
            Future<?> waiting = pool.submit(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(100_000), "Virada"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() == 0) {
                assertThat(System.nanoTime()).as("a transferência deveria esperar a trava").isLessThan(deadline);
                Thread.sleep(20);
            }
            clock.set(Instant.parse("2026-12-08T03:00:01Z")); // 00:00:01 do dia seguinte
            other.rollback();

            assertThatThrownBy(waiting::get).satisfies(t -> assertThat(codeOf(t.getCause())).isEqualTo(Code.LIMIT_EXCEEDED));
        }
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(100_000), "Pedida já no dia seguinte");
    }

    @Test
    void customLimitsAndBlockedAccount() throws Exception {
        UUID ana = funded("52998224725", 1_000_000);
        UUID bia = funded("11222333000181", 1);

        ledger.changeLimits(caller, ana, new TransferLimits(Money.ofCents(10_000), Money.ofCents(5_000)));
        assertThatThrownBy(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(10_001), "Acima do próprio"))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.LIMIT_EXCEEDED));

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> bad = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/accounts/" + ana + "/limits"))
                .header("Authorization", bearer)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"dailyCents\":1000,\"nightlyCents\":2000}")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertThat(bad.statusCode()).isEqualTo(422);
            assertThat(bad.body()).contains("\"code\":\"invalid_limits\"");

            HttpResponse<String> view = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/accounts/" + ana + "/limits"))
                .header("Authorization", bearer).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertThat(view.body()).contains("\"dailyCents\":10000").contains("\"custom\":true").contains("\"usedTonightCents\":null");
        }

        assertThat(ledger.changeStatus(caller, ana, Account.Status.BLOCKED).status()).isEqualTo(Account.Status.BLOCKED);
        assertThatThrownBy(() -> ledger.transfer(caller, key(), ana, bia, Money.ofCents(1), "Bloqueada"))
            .satisfies(t -> assertThat(codeOf(t)).isEqualTo(Code.ACCOUNT_BLOCKED));
        ledger.changeStatus(caller, ana, Account.Status.ACTIVE);
        ledger.transfer(caller, key(), ana, bia, Money.ofCents(1), "Desbloqueada");
    }
}
