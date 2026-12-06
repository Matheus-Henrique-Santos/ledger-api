package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Transfer;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para transferências e suas chaves de idempotência (únicas por cliente de API). */
public interface TransferRepository {

    record Stored(Transfer transfer, String fingerprint) {}

    /**
     * Reserva a chave do cliente gravando a transferência. Devolve false se a chave já existe; se outra
     * transação estiver gravando a mesma chave, espera ela terminar (índice único) antes de responder.
     */
    boolean tryInsert(UUID clientId, Transfer transfer, String fingerprint);

    Optional<Stored> findByKey(UUID clientId, String idempotencyKey);

    /** Transferência do cliente; de outro cliente não aparece. */
    Optional<Transfer> findById(UUID clientId, UUID id);
}
