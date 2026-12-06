package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Transfer;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para transferências e suas chaves de idempotência. */
public interface TransferRepository {

    record Stored(Transfer transfer, String fingerprint) {}

    /**
     * Reserva a chave gravando a transferência. Devolve false se a chave já existe; se outra transação
     * estiver gravando a mesma chave, espera ela terminar (índice único) antes de responder.
     */
    boolean tryInsert(Transfer transfer, String fingerprint);

    Optional<Stored> findByKey(String idempotencyKey);

    Optional<Transfer> findById(UUID id);
}
