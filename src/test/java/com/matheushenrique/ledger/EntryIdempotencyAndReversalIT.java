package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import com.matheushenrique.ledger.domain.LedgerRuleViolation.Code;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import com.matheushenrique.ledger.domain.Transfer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
@Import({PostgresContainerConfig.class, EntryIdempotencyAndReversalIT.ClockConfig.class})
class EntryIdempotencyAndReversalIT {

    /** 14:00 em São Paulo (fora da janela noturna). */
    private static final Instant AFTERNOON = Instant.parse("2026-12-07T17:00:00Z");
    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(AFTERNOON);
        }
    }

    @Autowired
    ApiClientService clients;

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MutableClock clock;

    @Value("${local.server.port}")
    int port;

    Caller caller;
    String bearer;

    @BeforeEach
    void setUp() {
        clock.set(AFTERNOON);
        ApiClientService.Issued issued = clients.register("teste", true);
        caller = issued.caller();
        bearer = "Bearer " + issued.apiKey();
    }

    private UUID funded(Caller owner, String document, long cents) {
        UUID id = ledger.openCustomerAccount(owner, "Cliente", document).id();
        ledger.post(owner, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(cents)), Posting.credit(id, Money.ofCents(cents))));
        return id;
    }

    private static List<Posting> deposit(UUID account, long cents) {
        return List.of(Posting.debit(SETTLEMENT, Money.ofCents(cents)), Posting.credit(account, Money.ofCents(cents)));
    }

    private long entriesTouching(UUID account) {
        return jdbc.sql("SELECT count(DISTINCT entry_id) FROM postings WHERE account_id = :id").param("id", account)
            .query(Long.class).single();
    }

    @Test
    void sameKeyAndBodyReturnsTheOriginalEntry() {
        UUID ana = funded(caller, "52998224725", 1);
        String key = "dep-" + UUID.randomUUID();

        LedgerService.EntryResult first = ledger.post(caller, key, "Depósito via boleto", deposit(ana, 5_000));
        LedgerService.EntryResult again = ledger.post(caller, key, "Depósito via boleto", deposit(ana, 5_000));

        assertThat(first.replayed()).isFalse();
        assertThat(again.replayed()).isTrue();
        assertThat(again.entry()).isEqualTo(first.entry());
        assertThat(ledger.account(caller, ana).balance()).isEqualTo(Money.ofCents(5_001));

        assertThatThrownBy(() -> ledger.post(caller, key, "Depósito via boleto", deposit(ana, 5_001)))
            .isInstanceOf(LedgerRuleViolation.class)
            .satisfies(t -> assertThat(((LedgerRuleViolation) t).code()).isEqualTo(Code.IDEMPOTENCY_KEY_REUSED));
        assertThatThrownBy(() -> ledger.post(caller, "curta", "Depósito", deposit(ana, 1)))
            .satisfies(t -> assertThat(((LedgerRuleViolation) t).code()).isEqualTo(Code.INVALID_IDEMPOTENCY_KEY));

        // A chave é do cliente: outro cliente pode usar a mesma sem colidir.
        Caller other = clients.register("outro", true).caller();
        UUID bia = funded(other, "11222333000181", 1);
        assertThat(ledger.post(other, key, "Depósito via boleto", deposit(bia, 5_000)).replayed()).isFalse();
    }

    @Test
    void ruleViolationReleasesTheKey() {
        UUID ana = funded(caller, "52998224725", 100);
        UUID bia = funded(caller, "11222333000181", 1);
        String key = "saque-" + UUID.randomUUID();
        List<Posting> tooMuch = List.of(Posting.debit(ana, Money.ofCents(1_000)), Posting.credit(bia, Money.ofCents(1_000)));

        assertThatThrownBy(() -> ledger.post(caller, key, "Sem saldo", tooMuch))
            .satisfies(t -> assertThat(((LedgerRuleViolation) t).code()).isEqualTo(Code.INSUFFICIENT_FUNDS));
        List<Posting> ok = List.of(Posting.debit(ana, Money.ofCents(100)), Posting.credit(bia, Money.ofCents(100)));
        assertThat(ledger.post(caller, key, "Agora cabe", ok).replayed()).isFalse();
    }

    @Test
    void concurrentRequestsWithTheSameKeyCreateOneEntry() throws Exception {
        UUID ana = funded(caller, "52998224725", 1);
        long before = entriesTouching(ana);
        String key = "concorrente-" + UUID.randomUUID();
        int threads = 10;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<LedgerService.EntryResult>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return ledger.post(caller, key, "Depósito concorrente", deposit(ana, 700));
                }));
            }
            start.countDown();
            Set<UUID> ids = new HashSet<>();
            int created = 0;
            for (Future<LedgerService.EntryResult> f : results) {
                LedgerService.EntryResult r = f.get();
                ids.add(r.entry().id());
                created += r.replayed() ? 0 : 1;
            }
            assertThat(ids).hasSize(1);
            assertThat(created).isEqualTo(1);
        }
        assertThat(entriesTouching(ana) - before).isEqualTo(1);
        assertThat(ledger.account(caller, ana).balance()).isEqualTo(Money.ofCents(701));
    }

    @Test
    void httpReplayAnswers200WithHeader() throws Exception {
        UUID ana = funded(caller, "52998224725", 1);
        String body = """
            {"description":"Depósito Pix","postings":[{"accountId":"%s","direction":"DEBIT","amountCents":250},\
            {"accountId":"%s","direction":"CREDIT","amountCents":250}]}""".formatted(SETTLEMENT, ana);
        String key = "http-" + UUID.randomUUID();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/entries"))
                .header("Authorization", bearer)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> first = client.send(request, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> second = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(201);
            assertThat(first.headers().firstValue("Idempotent-Replayed")).contains("false");
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(second.headers().firstValue("Idempotent-Replayed")).contains("true");
            assertThat(second.body()).isEqualTo(first.body());
        }
        assertThat(ledger.account(caller, ana).balance()).isEqualTo(Money.ofCents(251));
    }

    @Test
    void reversingATransferGivesBackTheDailyLimitAndPublishesEntryReversed() {
        UUID ana = funded(caller, "52998224725", 1_000_000);
        UUID bia = funded(caller, "11222333000181", 1);

        Transfer big = ledger.transfer(caller, "lim-" + UUID.randomUUID(), ana, bia, Money.ofCents(500_000), "No limite").transfer();
        assertThatThrownBy(() -> ledger.transfer(caller, "lim-" + UUID.randomUUID(), ana, bia, Money.ofCents(1), "Acima"))
            .satisfies(t -> assertThat(((LedgerRuleViolation) t).code()).isEqualTo(Code.LIMIT_EXCEEDED));
        assertThat(ledger.limits(caller, ana).usedToday()).isEqualTo(Money.ofCents(500_000));

        JournalEntry reversal = ledger.reverse(caller, big.entryId());

        assertThat(ledger.limits(caller, ana).usedToday()).isEqualTo(Money.ofCents(0));
        ledger.transfer(caller, "lim-" + UUID.randomUUID(), ana, bia, Money.ofCents(1), "Depois do estorno");

        record Event(String key, String payload) {}
        Event event = jdbc.sql("SELECT partition_key, payload::text FROM outbox_events WHERE event_type = 'EntryReversed' AND aggregate_id = :id")
            .param("id", big.entryId())
            .query((rs, n) -> new Event(rs.getString(1), rs.getString(2)))
            .single();
        assertThat(event.key()).as("mesma partição do TransferCompleted").isEqualTo(ana.toString());
        assertThat(event.payload())
            .contains("\"entryId\": \"" + reversal.id() + "\"")
            .contains("\"transferId\": \"" + big.id() + "\"")
            .doesNotContain("No limite");
    }

    @Test
    void reversingAPlainEntryPublishesEventWithoutTransfer() {
        UUID ana = funded(caller, "52998224725", 1);
        JournalEntry entry = ledger.post(caller, "Tarifa estornável", deposit(ana, 300));
        ledger.reverse(caller, entry.id());
        String payload = jdbc.sql("SELECT payload::text FROM outbox_events WHERE event_type = 'EntryReversed' AND aggregate_id = :id")
            .param("id", entry.id()).query(String.class).single();
        assertThat(payload).contains("\"transferId\": null").contains("\"reversalOf\": \"" + entry.id() + "\"");
    }
}
