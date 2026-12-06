package com.matheushenrique.ledger.application;

import java.time.Instant;
import java.util.Optional;

/** Porta de saída para os clientes de API. Só o hash SHA-256 da chave é guardado. */
public interface ApiClientRepository {

    void insert(Caller client, String keyHash, Instant createdAt);

    /** Insere se o hash ainda não existe; devolve false se já existia (seed idempotente). */
    boolean insertIfAbsent(Caller client, String keyHash, Instant createdAt);

    /** Cliente ativo dono da chave, se houver. */
    Optional<Caller> findActiveByKeyHash(String keyHash);
}
