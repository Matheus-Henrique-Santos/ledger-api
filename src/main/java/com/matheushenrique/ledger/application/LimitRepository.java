package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.TransferLimits;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Porta de saída para limites por conta e para o total já transferido numa janela. */
public interface LimitRepository {

    Optional<TransferLimits> find(UUID accountId);

    void save(UUID accountId, TransferLimits limits);

    /** Soma das transferências que saíram da conta desde o instante dado, ignorando a transferência informada. */
    Money outgoingSince(UUID accountId, Instant since, UUID exceptTransferId);
}
