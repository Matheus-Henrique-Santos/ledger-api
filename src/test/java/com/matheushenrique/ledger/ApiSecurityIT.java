package com.matheushenrique.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.matheushenrique.ledger.application.ApiClientService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Chave de API, isolamento entre clientes e escopo admin, sempre pela API HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresContainerConfig.class)
class ApiSecurityIT {

    private static final String SETTLEMENT = "00000000-0000-0000-0000-000000000001";
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");

    @Value("${local.server.port}")
    int port;

    @Autowired
    ApiClientService clients;

    @Autowired
    JdbcClient jdbc;

    /** Banco A (admin, faz depósitos) e banco B (cliente comum). */
    String bankA;
    String bankB;

    @BeforeEach
    void issueKeys() {
        bankA = clients.register("Banco A", true).apiKey();
        bankB = clients.register("Banco B", false).apiKey();
    }

    private HttpResponse<String> call(String key, String method, String path, String json, String idempotencyKey) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
            if (key != null) {
                request.header("Authorization", "Bearer " + key);
            }
            if (idempotencyKey != null) {
                request.header("Idempotency-Key", idempotencyKey);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> call(String key, String method, String path, String json) throws Exception {
        return call(key, method, path, json, null);
    }

    private static String idOf(HttpResponse<String> response) {
        Matcher matcher = ID.matcher(response.body());
        assertThat(matcher.find()).as("id em %s", response.body()).isTrue();
        return matcher.group(1);
    }

    private String openAccount(String key, String document) throws Exception {
        HttpResponse<String> response = call(key, "POST", "/v1/accounts",
            "{\"holderName\":\"Titular\",\"document\":\"" + document + "\"}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return idOf(response);
    }

    private HttpResponse<String> deposit(String key, String account, long cents) throws Exception {
        return call(key, "POST", "/v1/entries", """
            {"description":"Depósito","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":%d},
              {"accountId":"%s","direction":"CREDIT","amountCents":%d}]}
            """.formatted(SETTLEMENT, cents, account, cents));
    }

    private static String transferBody(String from, String to, long cents) {
        return "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amountCents\":%d,\"description\":\"Pix\"}"
            .formatted(from, to, cents);
    }

    @Test
    void missingOrInvalidKeyIsUnauthorizedButHealthIsPublic() throws Exception {
        for (String key : new String[] {null, "lg_chave_que_nao_existe_123", "sem-prefixo"}) {
            HttpResponse<String> response = call(key, "GET", "/v1/accounts/" + SETTLEMENT, null);
            assertThat(response.statusCode()).as("chave %s", key).isEqualTo(401);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
            assertThat(response.body()).contains("\"code\":\"unauthorized\"");
        }
        assertThat(call(null, "GET", "/actuator/health/readiness", null).statusCode()).isEqualTo(200);
    }

    @Test
    void clientsNeverSeeEachOthersData() throws Exception {
        String ana = openAccount(bankA, "52998224725");
        String bia = openAccount(bankA, "11222333000181");
        String deposit = idOf(deposit(bankA, ana, 1_000));
        HttpResponse<String> transfer = call(bankA, "POST", "/v1/transfers", transferBody(ana, bia, 100), "isolamento-0001");
        assertThat(transfer.statusCode()).as(transfer.body()).isEqualTo(201);
        String transferId = idOf(transfer);

        assertThat(call(bankB, "GET", "/v1/accounts/" + ana, null).statusCode()).isEqualTo(404);
        assertThat(call(bankB, "GET", "/v1/accounts/" + ana + "/statement", null).statusCode()).isEqualTo(404);
        assertThat(call(bankB, "GET", "/v1/accounts/" + ana + "/limits", null).statusCode()).isEqualTo(404);
        assertThat(call(bankB, "GET", "/v1/entries/" + deposit, null).statusCode()).isEqualTo(404);
        assertThat(call(bankB, "POST", "/v1/entries/" + deposit + "/reversal", null).statusCode()).isEqualTo(403);
        String bankD = clients.register("Banco D", true).apiKey();
        assertThat(call(bankD, "POST", "/v1/entries/" + deposit + "/reversal", null).statusCode())
            .as("admin de outro cliente também não estorna").isEqualTo(404);
        assertThat(call(bankB, "GET", "/v1/transfers/" + transferId, null).statusCode()).isEqualTo(404);

        String carla = openAccount(bankB, "39053344705");
        HttpResponse<String> steal = call(bankB, "POST", "/v1/transfers", transferBody(ana, carla, 100), "roubo-0001");
        assertThat(steal.statusCode()).as(steal.body()).isEqualTo(404);
        assertThat(steal.body()).contains("\"code\":\"account_not_found\"");
        assertThat(call(bankA, "GET", "/v1/accounts/" + ana, null).body()).contains("\"balanceCents\":900");
    }

    @Test
    void sameIdempotencyKeyInDifferentClientsCreatesTwoTransfers() throws Exception {
        String a1 = openAccount(bankA, "52998224725");
        String a2 = openAccount(bankA, "11222333000181");
        assertThat(deposit(bankA, a1, 500).statusCode()).isEqualTo(201);

        String bankC = clients.register("Banco C", true).apiKey();
        String c1 = openAccount(bankC, "39053344705");
        String c2 = openAccount(bankC, "11444777000161");
        assertThat(deposit(bankC, c1, 500).statusCode()).isEqualTo(201);

        HttpResponse<String> fromA = call(bankA, "POST", "/v1/transfers", transferBody(a1, a2, 100), "pedido-0001");
        HttpResponse<String> fromC = call(bankC, "POST", "/v1/transfers", transferBody(c1, c2, 100), "pedido-0001");
        assertThat(fromA.statusCode()).as(fromA.body()).isEqualTo(201);
        assertThat(fromC.statusCode()).as(fromC.body()).isEqualTo(201);
        assertThat(idOf(fromA)).isNotEqualTo(idOf(fromC));
    }

    @Test
    void adminScopeIsRequiredForBackofficeOperations() throws Exception {
        String conta = openAccount(bankB, "52998224725");

        HttpResponse<String> reconciliation = call(bankB, "GET", "/v1/reconciliation", null);
        assertThat(reconciliation.statusCode()).isEqualTo(403);
        assertThat(reconciliation.body()).contains("\"code\":\"scope_required\"");
        assertThat(call(bankB, "PUT", "/v1/accounts/" + conta + "/limits",
            "{\"dailyCents\":1000,\"nightlyCents\":500}").statusCode()).isEqualTo(403);
        assertThat(call(bankB, "POST", "/v1/accounts/" + conta + "/block", null).statusCode()).isEqualTo(403);

        assertThat(call(bankB, "HEAD", "/v1/reconciliation", null).statusCode()).as("HEAD não escapa do admin").isEqualTo(403);

        HttpResponse<String> mint = deposit(bankB, conta, 1_000);
        assertThat(mint.statusCode()).as("cliente comum não cria dinheiro pela conta de sistema").isEqualTo(403);
        assertThat(mint.body()).contains("\"code\":\"scope_required\"");

        assertThat(call(bankA, "GET", "/v1/reconciliation", null).statusCode()).isEqualTo(200);
    }

    private static String field(HttpResponse<String> response, String name) {
        return JsonPath.read(response.body(), "$." + name);
    }

    /** O caso que faltava: o backoffice deposita com a admin e o app transfere com a comum, nas mesmas contas. */
    @Test
    void oneClientUsesAnAdminKeyForDepositsAndACommonKeyForTransfers() throws Exception {
        HttpResponse<String> issued = call(bankA, "POST", "/v1/api-keys", "{\"name\":\"app\"}");
        assertThat(issued.statusCode()).as(issued.body()).isEqualTo(201);
        assertThat(issued.body()).contains("\"admin\":false");
        assertThat(issued.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        String app = field(issued, "apiKey");

        String ana = openAccount(app, "52998224725");
        String bia = openAccount(app, "11222333000181");
        assertThat(deposit(app, ana, 1_000).statusCode()).as("a comum não cria dinheiro").isEqualTo(403);
        assertThat(deposit(bankA, ana, 1_000).statusCode()).as("a admin enxerga a conta aberta pela comum").isEqualTo(201);
        HttpResponse<String> transfer = call(app, "POST", "/v1/transfers", transferBody(ana, bia, 400), "duas-chaves-0001");
        assertThat(transfer.statusCode()).as(transfer.body()).isEqualTo(201);
        HttpResponse<String> replay = call(bankA, "POST", "/v1/transfers", transferBody(ana, bia, 400), "duas-chaves-0001");
        assertThat(replay.statusCode()).as("Idempotency-Key é por cliente, não por chave").isEqualTo(200);
        assertThat(call(app, "POST", "/v1/api-keys", "{\"name\":\"outra\",\"admin\":true}").statusCode())
            .as("a comum não emite chave admin").isEqualTo(403);
        assertThat(call(app, "GET", "/v1/api-keys", null).statusCode()).isEqualTo(403);
    }

    @Test
    void revokedKeyStopsWorkingAndTheListNeverShowsTheValue() throws Exception {
        HttpResponse<String> issued = call(bankA, "POST", "/v1/api-keys", "{\"name\":\"app\",\"admin\":false}");
        String app = field(issued, "apiKey");
        String id = field(issued, "id");
        String ana = openAccount(app, "52998224725");

        String otherAdmin = clients.register("Banco D", true).apiKey();
        HttpResponse<String> foreign = call(otherAdmin, "DELETE", "/v1/api-keys/" + id, null);
        assertThat(foreign.statusCode()).as("chave de outro cliente").isEqualTo(404);
        assertThat(foreign.body()).contains("\"code\":\"api_key_not_found\"");

        assertThat(call(bankA, "DELETE", "/v1/api-keys/" + id, null).statusCode()).isEqualTo(204);
        assertThat(call(bankA, "DELETE", "/v1/api-keys/" + id, null).statusCode()).as("repetir não é erro").isEqualTo(204);
        assertThat(call(app, "GET", "/v1/accounts/" + ana, null).statusCode()).isEqualTo(401);
        assertThat(call(bankA, "GET", "/v1/accounts/" + ana, null).statusCode()).as("as contas ficam").isEqualTo(200);

        HttpResponse<String> list = call(bankA, "GET", "/v1/api-keys", null);
        List<String> names = JsonPath.read(list.body(), "$.keys[*].name");
        assertThat(names).containsExactly("principal", "app");
        assertThat(list.body()).doesNotContain(app).doesNotContain(bankA).doesNotContain("apiKey").doesNotContain("hash");
        String revokedAt = JsonPath.read(list.body(), "$.keys[1].revokedAt");
        assertThat(revokedAt).isNotNull();
    }

    @Test
    void lastAdminKeyCannotBeRevokedUntilAnotherOneExists() throws Exception {
        String own = JsonPath.read(call(bankA, "GET", "/v1/api-keys", null).body(), "$.keys[0].id");
        HttpResponse<String> refused = call(bankA, "DELETE", "/v1/api-keys/" + own, null);
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
        assertThat(refused.body()).contains("\"code\":\"last_admin_key\"");

        String next = field(call(bankA, "POST", "/v1/api-keys", "{\"name\":\"rotação\",\"admin\":true}"), "apiKey");
        assertThat(call(next, "DELETE", "/v1/api-keys/" + own, null).statusCode()).isEqualTo(204);
        assertThat(call(bankA, "GET", "/v1/api-keys", null).statusCode()).isEqualTo(401);
        assertThat(call(bankA, "POST", "/v1/api-keys", "{\"name\":\" \"}").statusCode()).isEqualTo(401);
        assertThat(call(next, "POST", "/v1/api-keys", "{\"name\":\"\u2003\"}").statusCode()).isEqualTo(400);
    }

    @Test
    void serverCommandCreatesTheClientOnceAndRecoversALostAdminKey() throws Exception {
        ApiClientService.Issued first = clients.issueAdminKeyFor("Banco do Comando");
        ApiClientService.Issued second = clients.issueAdminKeyFor("Banco do Comando");
        assertThat(second.caller().clientId()).isEqualTo(first.caller().clientId());
        assertThat(second.apiKey()).isNotEqualTo(first.apiKey());
        String ana = openAccount(first.apiKey(), "52998224725");
        assertThat(deposit(second.apiKey(), ana, 100).statusCode()).isEqualTo(201);

        jdbc.sql("UPDATE api_clients SET active = false WHERE id = ?").param(first.caller().clientId()).update();
        assertThat(call(second.apiKey(), "GET", "/v1/accounts/" + ana, null).statusCode())
            .as("cliente desligado derruba todas as chaves").isEqualTo(401);
        assertThatThrownBy(() -> clients.issueAdminKeyFor("Banco do Comando"))
            .as("não cria outro cliente com o mesmo nome").isInstanceOf(IllegalStateException.class).hasMessageContaining("desligado");
    }

    @Test
    void keysLiveOnlyInApiKeysAfterTheLegacyColumnsAreDropped() throws Exception {
        List<String> legacy = jdbc.sql("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_schema = current_schema() AND table_name = 'api_clients'
                   AND column_name IN ('key_hash', 'admin')
                """).query(String.class).list();
        assertThat(legacy).as("V14 remove as colunas obsoletas").isEmpty();

        ApiClientService.Issued issued = clients.issueAdminKeyFor("Banco Pós-V14");
        String ana = openAccount(issued.apiKey(), "52998224725");
        assertThat(deposit(issued.apiKey(), ana, 100).statusCode()).as("o escopo admin vem de api_keys").isEqualTo(201);
    }

    @Test
    void simultaneousServerCommandsCreateOneClient() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Callable<UUID>> tasks = Collections.nCopies(6, () -> clients.issueAdminKeyFor("Banco Simultâneo").caller().clientId());
            Set<UUID> ids = new HashSet<>();
            for (Future<UUID> future : pool.invokeAll(tasks)) {
                ids.add(future.get());
            }
            assertThat(ids).hasSize(1);
        }
    }

    @Test
    void customerToCustomerMovesOnlyThroughTransfersSoLimitsApply() throws Exception {
        String origem = openAccount(bankB, "52998224725");
        String destino = openAccount(bankB, "11222333000181");
        HttpResponse<String> manual = call(bankB, "POST", "/v1/entries", """
            {"description":"Contorno de limite","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":100},
              {"accountId":"%s","direction":"CREDIT","amountCents":100}]}
            """.formatted(origem, destino));
        assertThat(manual.statusCode()).as("lançamento manual é backoffice").isEqualTo(403);
        assertThat(manual.body()).contains("\"code\":\"scope_required\"");
    }

    @Test
    void protocolErrorsAlsoCarryAStableCode() throws Exception {
        String ana = openAccount(bankA, "52998224725");
        String bia = openAccount(bankA, "11222333000181");

        HttpResponse<String> noKey = call(bankA, "POST", "/v1/transfers", transferBody(ana, bia, 100), null);
        assertThat(noKey.statusCode()).isEqualTo(400);
        assertThat(noKey.body()).contains("\"code\":\"missing_header\"");

        HttpResponse<String> malformed = call(bankA, "POST", "/v1/transfers", "{nao e json", "malformado-0001");
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(malformed.body()).contains("\"code\":\"malformed_body\"");

        HttpResponse<String> invalid = call(bankA, "POST", "/v1/transfers",
            "{\"fromAccountId\":\"" + ana + "\",\"toAccountId\":\"" + bia + "\",\"amountCents\":0,\"description\":\"\"}", "invalido-0001");
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(invalid.body()).contains("\"code\":\"validation_failed\"").contains("amountCents");

        HttpResponse<String> badId = call(bankA, "GET", "/v1/accounts/nao-e-uuid", null);
        assertThat(badId.statusCode()).isEqualTo(400);
        assertThat(badId.body()).contains("\"code\":\"invalid_parameter\"");
    }

    @Test
    void fractionalCentsAreRefusedInsteadOfTruncated() throws Exception {
        String ana = openAccount(bankA, "52998224725");
        String bia = openAccount(bankA, "11222333000181");
        assertThat(deposit(bankA, ana, 1_000).statusCode()).isEqualTo(201);

        HttpResponse<String> transfer = call(bankA, "POST", "/v1/transfers",
            transferBody(ana, bia, 19).replace("\"amountCents\":19", "\"amountCents\":19.99"), "fracionado-0001");
        HttpResponse<String> whole = call(bankA, "POST", "/v1/transfers",
            transferBody(ana, bia, 100).replace("\"amountCents\":100", "\"amountCents\":100.0"), "fracionado-0002");
        HttpResponse<String> entry = call(bankA, "POST", "/v1/entries", """
            {"description":"Depósito","postings":[
              {"accountId":"%s","direction":"DEBIT","amountCents":25.5},
              {"accountId":"%s","direction":"CREDIT","amountCents":25.5}]}
            """.formatted(SETTLEMENT, ana));
        HttpResponse<String> limits = call(bankA, "PUT", "/v1/accounts/" + ana + "/limits",
            "{\"dailyCents\":1000.5,\"nightlyCents\":500}");

        for (HttpResponse<String> response : List.of(transfer, whole, entry, limits)) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("\"code\":\"malformed_body\"");
        }
        assertThat(call(bankA, "GET", "/v1/accounts/" + ana, null).body()).contains("\"balanceCents\":1000");
    }

    @Test
    void nullCharacterInTextIsABadRequestNotAConflict() throws Exception {
        HttpResponse<String> response = call(bankA, "POST", "/v1/accounts",
            "{\"holderName\":\"Ana" + "\\" + "u0000\",\"document\":\"52998224725\"}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(response.body()).contains("\"code\":\"malformed_body\"");
    }

    @Test
    void accountOpensWithALetteredCnpj() throws Exception {
        String conta = openAccount(bankA, "12.abc.345/01de-35");
        assertThat(call(bankA, "GET", "/v1/accounts/" + conta, null).body()).contains("\"document\":\"12ABC34501DE35\"");
    }

    @Test
    void undoingAReversalIsRefusedSoTheTransferLimitStays() throws Exception {
        String ana = openAccount(bankA, "52998224725");
        String entry = idOf(deposit(bankA, ana, 1_000));
        HttpResponse<String> reversal = call(bankA, "POST", "/v1/entries/" + entry + "/reversal", null);
        assertThat(reversal.statusCode()).as(reversal.body()).isEqualTo(201);

        HttpResponse<String> again = call(bankA, "POST", "/v1/entries/" + idOf(reversal) + "/reversal", null);
        assertThat(again.statusCode()).as(again.body()).isEqualTo(422);
        assertThat(again.body()).contains("\"code\":\"not_reversible\"");
        assertThat(call(bankA, "GET", "/v1/accounts/" + ana, null).body()).contains("\"balanceCents\":0");
    }

    @Test
    void healthShowsTheReconciliationComponent() throws Exception {
        assertThat(call(null, "GET", "/actuator/health", null).body())
            .contains("\"ledger\":{\"status\":").doesNotContain("postingsTotalCents");
    }

    @Test
    void devClientIsNotSeededByDefault() {
        long seeded = jdbc.sql("SELECT count(*) FROM api_clients WHERE name = 'Matheus'").query(Long.class).single();
        assertThat(seeded).isZero();
    }
}
