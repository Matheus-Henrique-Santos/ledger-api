package com.matheushenrique.ledger.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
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

    @Transactional
    public Issued register(String name, boolean admin) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        String apiKey = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        Caller caller = new Caller(UUID.randomUUID(), name, admin);
        clients.insert(caller, hash(apiKey), clock.instant().truncatedTo(ChronoUnit.MICROS));
        return new Issued(caller, apiKey);
    }

    /** Garante um cliente com a chave dada (seed de desenvolvimento); rodar 2x não duplica. */
    @Transactional
    public boolean ensure(String name, String apiKey, boolean admin) {
        if (!apiKey.startsWith(KEY_PREFIX) || apiKey.length() < 16) {
            throw new IllegalArgumentException("chave de API deve começar com " + KEY_PREFIX + " e ter 16+ caracteres");
        }
        if (apiKey.startsWith(DEV_KEY_PREFIX) && !devKeysAllowed) {
            throw new IllegalStateException("chaves " + DEV_KEY_PREFIX + "… só existem com o profile dev");
        }
        return clients.insertIfAbsent(new Caller(UUID.randomUUID(), name, admin), hash(apiKey),
            clock.instant().truncatedTo(ChronoUnit.MICROS));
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

    static String hash(String apiKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
