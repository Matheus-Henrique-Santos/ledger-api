package com.matheushenrique.ledger.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para os clientes de API e suas chaves. Só o hash SHA-256 da chave é guardado. */
public interface ApiClientRepository {

    void insertClient(UUID clientId, String name, Instant createdAt);

    void insertKey(UUID clientId, ApiKey key, String keyHash);

    boolean keyExists(String keyHash);

    /** Cliente ativo dono da chave não revogada, se houver. */
    Optional<Caller> findActiveByKeyHash(String keyHash);

    List<UUID> activeClientsNamed(String name);

    /** Trava o cliente até o fim da transação: serializa mudanças nas chaves dele. */
    void lockClient(UUID clientId);

    /** Chaves do cliente, da mais antiga para a mais nova, inclusive as revogadas. */
    List<ApiKey> keysOf(UUID clientId);

    void revoke(UUID keyId, Instant revokedAt);
}
