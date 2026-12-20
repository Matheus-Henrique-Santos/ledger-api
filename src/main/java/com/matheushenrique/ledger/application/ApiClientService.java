package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.LedgerRuleViolation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Emissão e verificação de chaves de API (Bearer lg_…). A chave em claro só existe na resposta da emissão. */
@Service
public class ApiClientService {

    public static final String KEY_PREFIX = "lg_";

    /** Chaves de desenvolvimento (públicas no README e nos scripts): só autenticam com o profile dev. */
    public static final String DEV_KEY_PREFIX = "lg_dev_";

    /** Cliente recém-criado e a chave em claro, mostrada uma única vez. */
    public record Issued(Caller caller, String apiKey) {}

    /** Chave recém-emitida e o valor em claro, mostrado uma única vez. */
    public record IssuedKey(ApiKey key, String apiKey) {}

    private static final String FIRST_KEY = "principal";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ApiClientRepository clients;
    private final Clock clock;
    private final boolean devKeysAllowed;

    public ApiClientService(ApiClientRepository clients, Clock clock,
            @Value("${ledger.dev-keys-allowed:false}") boolean devKeysAllowed) {
        this.clients = clients;
        this.clock = clock;
        this.devKeysAllowed = devKeysAllowed;
    }

    /** Cria um cliente com a primeira chave. */
    @Transactional
    public Issued register(String name, boolean admin) {
        UUID clientId = UUID.randomUUID();
        clients.insertClient(clientId, name, now());
        IssuedKey issued = insertKey(clientId, FIRST_KEY, admin);
        return new Issued(new Caller(clientId, name, admin), issued.apiKey());
    }

    /**
     * Emite uma chave admin para o cliente com este nome, criando-o se ainda não existir. É a porta de entrada de um
     * ambiente novo e a saída para quem perdeu a chave admin; só roda por quem tem acesso ao servidor.
     */
    @Transactional
    public Issued issueAdminKeyFor(String clientName) {
        if (clientName.isBlank() || clientName.length() > 80) {
            throw new IllegalArgumentException("o nome do cliente deve ter de 1 a 80 caracteres");
        }
        clients.lockName(clientName);
        List<ApiClientRepository.NamedClient> found = clients.clientsNamed(clientName);
        if (found.isEmpty()) {
            return register(clientName, true);
        }
        if (found.size() > 1) {
            throw new IllegalStateException("há " + found.size() + " clientes chamados \"" + clientName + "\"");
        }
        ApiClientRepository.NamedClient client = found.getFirst();
        if (!client.active()) {
            throw new IllegalStateException("o cliente \"" + clientName + "\" está desligado; religue-o antes de emitir uma chave");
        }
        IssuedKey issued = insertKey(client.id(), "emitida no servidor", true);
        return new Issued(new Caller(client.id(), clientName, true), issued.apiKey());
    }

    /** Nova chave para o próprio cliente da chamada. */
    @Transactional
    public IssuedKey issueKey(Caller caller, String name, boolean admin) {
        return insertKey(caller.clientId(), name, admin);
    }

    @Transactional(readOnly = true)
    public List<ApiKey> keys(Caller caller) {
        return clients.keysOf(caller.clientId());
    }

    /** Revoga uma chave do próprio cliente; repetir não muda nada. A última admin ativa não sai: ninguém emitiria outra. */
    @Transactional
    public void revokeKey(Caller caller, UUID keyId) {
        clients.lockClient(caller.clientId());
        List<ApiKey> keys = clients.keysOf(caller.clientId());
        ApiKey key = keys.stream().filter(k -> k.id().equals(keyId)).findFirst()
            .orElseThrow(() -> new LedgerRuleViolation(LedgerRuleViolation.Code.API_KEY_NOT_FOUND, "chave de API não encontrada"));
        if (!key.active()) {
            return;
        }
        if (key.admin() && keys.stream().filter(k -> k.admin() && k.active()).count() == 1) {
            throw new LedgerRuleViolation(LedgerRuleViolation.Code.LAST_ADMIN_KEY,
                "esta é a única chave admin ativa do cliente; emita outra antes de revogá-la");
        }
        clients.revoke(keyId, now());
    }

    /** Cria o cliente com uma chave conhecida (seed de desenvolvimento); devolve false se a chave já existia. */
    @Transactional
    public boolean ensure(String name, String apiKey, boolean admin) {
        if (!apiKey.startsWith(KEY_PREFIX) || apiKey.length() < 16) {
            throw new IllegalArgumentException("chave de API deve começar com " + KEY_PREFIX + " e ter 16+ caracteres");
        }
        if (apiKey.startsWith(DEV_KEY_PREFIX) && !devKeysAllowed) {
            throw new IllegalStateException("chaves " + DEV_KEY_PREFIX + "… só existem com o profile dev");
        }
        if (clients.keyExists(hash(apiKey))) {
            return false;
        }
        UUID clientId = UUID.randomUUID();
        clients.insertClient(clientId, name, now());
        clients.insertKey(clientId, new ApiKey(UUID.randomUUID(), FIRST_KEY, admin, now(), null), hash(apiKey));
        return true;
    }

    @Transactional(readOnly = true)
    public Optional<Caller> authenticate(String apiKey) {
        if (apiKey == null || !apiKey.startsWith(KEY_PREFIX) || apiKey.length() > 200) {
            return Optional.empty();
        }
        // Mesmo que um banco restaurado de desenvolvimento traga a chave, fora do profile dev ela não entra.
        if (!devKeysAllowed && apiKey.startsWith(DEV_KEY_PREFIX)) {
            return Optional.empty();
        }
        return clients.findActiveByKeyHash(hash(apiKey));
    }

    private IssuedKey insertKey(UUID clientId, String name, boolean admin) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        String apiKey = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        ApiKey key = new ApiKey(UUID.randomUUID(), name, admin, now(), null);
        clients.insertKey(clientId, key, hash(apiKey));
        return new IssuedKey(key, apiKey);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static String hash(String apiKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
