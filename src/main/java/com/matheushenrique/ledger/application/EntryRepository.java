package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.JournalEntry;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para lançamentos (somente inserção e leitura). */
public interface EntryRepository {

    void insert(JournalEntry entry);

    Optional<JournalEntry> findById(UUID id);

    Optional<JournalEntry> findReversalOf(UUID entryId);

    /** Pedido já registrado com a Idempotency-Key: hash do corpo e lançamento criado. */
    record StoredRequest(String requestHash, UUID entryId) {}

    /**
     * Reserva a chave do cliente para o lançamento (antes de gravá-lo, na mesma transação).
     * Devolve false se a chave já existe; sob concorrência, espera a transação dona da chave terminar.
     */
    boolean tryReserveKey(UUID clientId, String idempotencyKey, String requestHash, UUID entryId, Instant at);

    Optional<StoredRequest> findRequest(UUID clientId, String idempotencyKey);
}
