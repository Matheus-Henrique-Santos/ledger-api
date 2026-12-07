package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.Transfer;

/** Porta de saída para eventos de domínio. Deve gravar na mesma transação do caso de uso (outbox). */
public interface TransferEvents {

    void transferCompleted(Transfer transfer);

    /** Estorno confirmado (de transferência ou de lançamento avulso); consumidores desfazem o efeito do original. */
    void entryReversed(JournalEntry reversal);
}
