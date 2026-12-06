package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class LedgerFlowIT {

    private static final String SETTLEMENT = "00000000-0000-0000-0000-000000000001";
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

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

    private HttpResponse<String> call(String method, String path, String json) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", bearer)
                .header("Content-Type", "application/json");
            request.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String idOf(HttpResponse<String> response) {
        Matcher matcher = ID.matcher(response.body());
        assertThat(matcher.find()).as("id em %s", response.body()).isTrue();
        return matcher.group(1);
    }

    private String openAccount(String name, String document) throws Exception {
        HttpResponse<String> response = call("POST", "/v1/accounts",
            "{\"holderName\":\"" + name + "\",\"document\":\"" + document + "\"}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return idOf(response);
    }

    private HttpResponse<String> move(String from, String to, long cents) throws Exception {
        return call("POST", "/v1/entries", """
            {"description":"Movimento","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":%d},
              {"accountId":"%s","direction":"CREDIT","amountCents":%d}]}
            """.formatted(from, cents, to, cents));
    }

    private long balance(String accountId) throws Exception {
        HttpResponse<String> response = call("GET", "/v1/accounts/" + accountId, null);
        assertThat(response.statusCode()).isEqualTo(200);
        Matcher matcher = Pattern.compile("\"balanceCents\":(-?\\d+)").matcher(response.body());
        assertThat(matcher.find()).isTrue();
        return Long.parseLong(matcher.group(1));
    }

    @Test
    void depositTransferAndReversalKeepBalancesRight() throws Exception {
        String ana = openAccount("Ana", "529.982.247-25");
        String bia = openAccount("Bia Comércio", "11.222.333/0001-81");

        HttpResponse<String> deposit = move(SETTLEMENT, ana, 10_000);
        assertThat(deposit.statusCode()).as(deposit.body()).isEqualTo(201);
        assertThat(move(ana, bia, 2_500).statusCode()).isEqualTo(201);

        assertThat(balance(ana)).isEqualTo(7_500);
        assertThat(balance(bia)).isEqualTo(2_500);

        String transfer = idOf(move(ana, bia, 1_000));
        HttpResponse<String> reversal = call("POST", "/v1/entries/" + transfer + "/reversal", null);
        assertThat(reversal.statusCode()).as(reversal.body()).isEqualTo(201);
        assertThat(reversal.body()).contains("\"reversalOf\":\"" + transfer + "\"");
        assertThat(balance(ana)).isEqualTo(7_500);
        assertThat(balance(bia)).isEqualTo(2_500);

        HttpResponse<String> again = call("POST", "/v1/entries/" + transfer + "/reversal", null);
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(again.body()).contains("\"code\":\"already_reversed\"");
    }

    @Test
    void customerAccountNeverGoesNegative() throws Exception {
        String ana = openAccount("Ana", "52998224725");
        String bia = openAccount("Bia", "11222333000181");
        String deposit = idOf(move(SETTLEMENT, ana, 1_000));

        HttpResponse<String> overdraft = move(ana, bia, 1_001);
        assertThat(overdraft.statusCode()).isEqualTo(422);
        assertThat(overdraft.headers().firstValue("Content-Type")).hasValueSatisfying(
            type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(overdraft.body()).contains("\"code\":\"insufficient_funds\"");

        assertThat(move(ana, bia, 600).statusCode()).isEqualTo(201);
        HttpResponse<String> reverseDeposit = call("POST", "/v1/entries/" + deposit + "/reversal", null);
        assertThat(reverseDeposit.statusCode()).as("estornar depósito já gasto").isEqualTo(422);
        assertThat(balance(ana)).isEqualTo(400);
    }

    @Test
    void invalidInputIsRejectedWithStableCodes() throws Exception {
        HttpResponse<String> badCpf = call("POST", "/v1/accounts", "{\"holderName\":\"X\",\"document\":\"11111111111\"}");
        assertThat(badCpf.statusCode()).isEqualTo(422);
        assertThat(badCpf.body()).contains("\"code\":\"invalid_document\"");

        String ana = openAccount("Ana", "52998224725");
        HttpResponse<String> unbalanced = call("POST", "/v1/entries", """
            {"description":"Errado","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":100},
              {"accountId":"%s","direction":"CREDIT","amountCents":99}]}
            """.formatted(SETTLEMENT, ana));
        assertThat(unbalanced.statusCode()).isEqualTo(422);
        assertThat(unbalanced.body()).contains("\"code\":\"unbalanced_entry\"");

        assertThat(move(SETTLEMENT, UUID.randomUUID().toString(), 100).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/v1/entries/" + UUID.randomUUID(), null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/v1/entries", "{\"description\":\"\",\"postings\":[]}").statusCode()).isEqualTo(400);
    }

    @Test
    void databaseRejectsEditsAndUnbalancedEntriesEvenOutsideTheApp() throws Exception {
        String ana = openAccount("Ana", "52998224725");
        String entry = idOf(move(SETTLEMENT, ana, 100));

        assertThatThrownBy(() -> jdbc.sql("UPDATE postings SET amount_cents = 1 WHERE entry_id = :id::uuid")
                .param("id", entry).update())
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM journal_entries WHERE id = :id::uuid").param("id", entry).update())
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("immutable");

        UUID forged = UUID.randomUUID();
        jdbc.sql("INSERT INTO journal_entries (id, description, created_at) VALUES (:id, 'forjado', now())")
            .param("id", forged).update();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO postings (entry_id, line, account_id, direction, amount_cents)
                VALUES (:id, 1, :account::uuid, 'CREDIT', 999999)
                """).param("id", forged).param("account", ana).update())
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("unbalanced");
        assertThat(balance(ana)).isEqualTo(100);
    }
}
