package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import com.matheushenrique.ledger.application.LedgerService;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"ledger.reconciliation.initial-delay-ms=0", "ledger.reconciliation.interval-ms=200"})
@Import(PostgresContainerConfig.class)
class StatementReconciliationIT {

    private static final UUID SETTLEMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    LedgerService ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    @Qualifier("ledger")
    HealthIndicator ledgerHealth;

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

    private HttpResponse<String> post(String path, String json) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", bearer).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", bearer).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        }
    }

    private static List<String> all(Pattern pattern, String body) {
        List<String> found = new ArrayList<>();
        Matcher m = pattern.matcher(body);
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    @Test
    void statementPagesByCursorWithoutGapsOrRepeats() throws Exception {
        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        for (int i = 0; i < 25; i++) {
            ledger.post(caller, "Depósito " + i, List.of(Posting.debit(SETTLEMENT, Money.ofCents(100)), Posting.credit(ana, Money.ofCents(100))));
        }

        List<String> entries = new ArrayList<>();
        List<Long> balances = new ArrayList<>();
        List<Integer> pageSizes = new ArrayList<>();
        String cursor = null;
        do {
            HttpResponse<String> page = get("/v1/accounts/" + ana + "/statement?limit=10" + (cursor == null ? "" : "&cursor=" + cursor));
            assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
            List<String> ids = all(Pattern.compile("\"entryId\":\"([0-9a-f-]{36})\""), page.body());
            pageSizes.add(ids.size());
            entries.addAll(ids);
            all(Pattern.compile("\"balanceAfterCents\":(-?\\d+)"), page.body()).forEach(b -> balances.add(Long.parseLong(b)));
            List<String> next = all(Pattern.compile("\"nextCursor\":\"([A-Za-z0-9_-]+)\""), page.body());
            cursor = next.isEmpty() ? null : next.getFirst();
        } while (cursor != null);

        assertThat(pageSizes).containsExactly(10, 10, 5);
        assertThat(entries).hasSize(25).doesNotHaveDuplicates();
        for (int i = 0; i < balances.size(); i++) {
            assertThat(balances.get(i)).isEqualTo(2_500 - 100L * i);
        }
        assertThat(get("/v1/accounts/" + ana + "/statement?cursor=abc").statusCode()).isEqualTo(400);
        HttpResponse<String> badLimit = get("/v1/accounts/" + ana + "/statement?limit=0");
        assertThat(badLimit.statusCode()).isEqualTo(400);
        assertThat(badLimit.body()).contains("\"code\":\"invalid_limit\"");
        assertThat(get("/v1/accounts/" + ana + "/statement?cursor=abc").body()).contains("\"code\":\"invalid_cursor\"");
        // Acima de R$ 1 trilhão num lançamento: recusado na validação, nunca chega a estourar o long.
        HttpResponse<String> huge = post("/v1/entries", """
            {"description":"Enorme","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":100000000000001},
              {"accountId":"%s","direction":"CREDIT","amountCents":100000000000001}]}""".formatted(SETTLEMENT, ana));
        assertThat(huge.statusCode()).isEqualTo(400);
        assertThat(get("/v1/accounts/" + UUID.randomUUID() + "/statement").statusCode()).isEqualTo(404);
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

    @Test
    void reconciliationFlagsForgedEntriesAndHealthGoesDown() throws Exception {
        UUID ana = ledger.openCustomerAccount(caller, "Ana", "52998224725").id();
        UUID bia = ledger.openCustomerAccount(caller, "Bia", "11222333000181").id();
        ledger.post(caller, "Depósito", List.of(Posting.debit(SETTLEMENT, Money.ofCents(1_000)), Posting.credit(ana, Money.ofCents(1_000))));
        ledger.transfer(caller, "conciliacao-" + UUID.randomUUID(), ana, bia, Money.ofCents(300), "Pix");

        HttpResponse<String> clean = get("/v1/reconciliation");
        assertThat(clean.statusCode()).as(clean.body()).isEqualTo(200);
        assertThat(clean.body()).contains("\"consistent\":true").contains("\"postingsTotalCents\":0");
        assertThat(waitForHealth(Status.UP)).isEqualTo(Status.UP);

        jdbc.sql("INSERT INTO journal_entries (id, description, created_at) VALUES (:id, 'sem partidas', now())")
            .param("id", UUID.randomUUID()).update();

        HttpResponse<String> broken = get("/v1/reconciliation");
        assertThat(broken.statusCode()).isEqualTo(409);
        assertThat(broken.body()).contains("\"consistent\":false").contains("\"entriesWithoutPostings\":1");
        assertThat(waitForHealth(Status.DOWN)).isEqualTo(Status.DOWN);
    }
}
