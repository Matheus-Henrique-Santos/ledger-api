package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class TransferConcurrencyIT {

    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    LedgerService ledger;

    @Value("${local.server.port}")
    int port;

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

    private UUID fundedAccount(String document, long cents) {
        UUID id = ledger.openCustomerAccount(caller, "Cliente", document).id();
        if (cents > 0) {
            ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(cents)), Posting.credit(id, Money.ofCents(cents))));
        }
        return id;
    }

    /** Dispara todas as tarefas ao mesmo tempo e espera o fim. */
    private static <T> List<Future<T>> race(List<Callable<T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
            return futures;
        }
    }

    @Test
    void fiftyConcurrentWithdrawalsNeverOverdraw() throws Exception {
        UUID source = fundedAccount("52998224725", 1_000);
        UUID target = fundedAccount("11222333000181", 0);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String key = "saque-" + UUID.randomUUID();
            tasks.add(() -> {
                try {
                    ledger.transfer(caller, key, source, target, Money.ofCents(100), "Saque concorrente");
                    ok.incrementAndGet();
                } catch (LedgerRuleViolation e) {
                    assertThat(e.code()).isEqualTo(LedgerRuleViolation.Code.INSUFFICIENT_FUNDS);
                    refused.incrementAndGet();
                }
                return null;
            });
        }
        for (Future<Void> f : race(tasks)) {
            f.get();
        }

        assertThat(ok.get()).isEqualTo(10);
        assertThat(refused.get()).isEqualTo(40);
        assertThat(ledger.account(caller, source).balance()).isEqualTo(Money.ZERO);
        assertThat(ledger.account(caller, target).balance()).isEqualTo(Money.ofCents(1_000));
    }

    @Test
    void opposingTransfersDoNotDeadlock() throws Exception {
        UUID a = fundedAccount("52998224725", 10_000);
        UUID b = fundedAccount("11222333000181", 10_000);

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            boolean forward = i % 2 == 0;
            String key = "vaivem-" + UUID.randomUUID();
            tasks.add(() -> {
                ledger.transfer(caller, key, forward ? a : b, forward ? b : a, Money.ofCents(7), "Vai e vem");
                return null;
            });
        }
        for (Future<Void> f : race(tasks)) {
            f.get();
        }

        assertThat(ledger.account(caller, a).balance()).isEqualTo(Money.ofCents(10_000));
        assertThat(ledger.account(caller, b).balance()).isEqualTo(Money.ofCents(10_000));
    }

    @Test
    void sameKeyFromManyThreadsCreatesOneTransfer() throws Exception {
        UUID source = fundedAccount("52998224725", 5_000);
        UUID target = fundedAccount("11222333000181", 0);
        String key = "mesma-chave-" + UUID.randomUUID();
        Set<UUID> ids = ConcurrentHashMap.newKeySet();
        AtomicInteger replays = new AtomicInteger();

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> {
                LedgerService.TransferResult result = ledger.transfer(caller, key, source, target, Money.ofCents(300), "Pix repetido");
                ids.add(result.transfer().id());
                if (result.replayed()) {
                    replays.incrementAndGet();
                }
                return null;
            });
        }
        for (Future<Void> f : race(tasks)) {
            f.get();
        }

        assertThat(ids).hasSize(1);
        assertThat(replays.get()).isEqualTo(19);
        assertThat(ledger.account(caller, source).balance()).isEqualTo(Money.ofCents(4_700));
    }

    private HttpResponse<String> postTransfer(String key, UUID from, UUID to, long cents) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/transfers"))
                .header("Authorization", bearer)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                    {"fromAccountId":"%s","toAccountId":"%s","amountCents":%d,"description":"Pix"}
                    """.formatted(from, to, cents)));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void httpReplayAndKeyReuse() throws Exception {
        UUID source = fundedAccount("52998224725", 1_000);
        UUID target = fundedAccount("11222333000181", 0);
        String key = "http-" + UUID.randomUUID();

        HttpResponse<String> first = postTransfer(key, source, target, 100);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(first.headers().firstValue("Idempotent-Replayed")).hasValue("false");

        HttpResponse<String> replay = postTransfer(key, source, target, 100);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(replay.body()).isEqualTo(first.body());

        HttpResponse<String> reused = postTransfer(key, source, target, 999);
        assertThat(reused.statusCode()).isEqualTo(422);
        assertThat(reused.body()).contains("\"code\":\"idempotency_key_reused\"");

        assertThat(postTransfer(null, source, target, 100).statusCode()).isEqualTo(400);
        assertThat(postTransfer("x", source, target, 100).statusCode()).isEqualTo(400);
        assertThat(postTransfer("http-" + UUID.randomUUID(), source, UUID.randomUUID(), 100).statusCode()).isEqualTo(404);

        HttpResponse<String> refused = postTransfer("retry-" + UUID.randomUUID(), source, target, 5_000);
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(ledger.account(caller, source).balance()).isEqualTo(Money.ofCents(900));
    }

    @Test
    void refusedTransferDoesNotBurnTheKey() {
        UUID source = fundedAccount("52998224725", 100);
        UUID target = fundedAccount("11222333000181", 0);
        String key = "tentar-de-novo-" + UUID.randomUUID();

        assertThatThrownBy(() -> ledger.transfer(caller, key, source, target, Money.ofCents(200), "Sem saldo"))
            .isInstanceOf(LedgerRuleViolation.class)
            .extracting(e -> ((LedgerRuleViolation) e).code())
            .isEqualTo(LedgerRuleViolation.Code.INSUFFICIENT_FUNDS);
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(100)), Posting.credit(source, Money.ofCents(100))));

        assertThat(ledger.transfer(caller, key, source, target, Money.ofCents(200), "Sem saldo").replayed()).isFalse();
        assertThat(ledger.account(caller, target).balance()).isEqualTo(Money.ofCents(200));
    }
}
