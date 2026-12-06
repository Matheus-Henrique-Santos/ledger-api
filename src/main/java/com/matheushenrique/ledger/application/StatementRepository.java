package com.matheushenrique.ledger.application;

import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Porta de saída para o extrato paginado por cursor (keyset), do mais recente para o mais antigo. */
public interface StatementRepository {

    record Line(long seq, UUID entryId, Posting.Direction direction, Money amount, String description,
                Instant createdAt, Money balanceAfter) {}

    /** Linhas com seq menor que beforeSeq (ou as mais recentes, se null), no máximo limit. */
    List<Line> page(UUID accountId, Long beforeSeq, int limit);
}
