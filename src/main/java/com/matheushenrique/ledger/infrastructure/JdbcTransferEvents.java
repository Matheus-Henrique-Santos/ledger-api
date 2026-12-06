package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.TransferEvents;
import com.matheushenrique.ledger.domain.Transfer;
import java.sql.Timestamp;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Grava o evento no outbox dentro da transação corrente; só existe evento se a transferência foi confirmada. */
@Component
class JdbcTransferEvents implements TransferEvents {

    static final String TRANSFER_COMPLETED = "TransferCompleted";

    private final JdbcClient jdbc;

    JdbcTransferEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void transferCompleted(Transfer transfer) {
        UUID eventId = UUID.randomUUID();
        // Só UUIDs, números e instante ISO: nenhum texto livre do cliente entra no JSON.
        String payload = """
            {"eventId":"%s","type":"%s","transferId":"%s","entryId":"%s","fromAccountId":"%s","toAccountId":"%s",\
            "amountCents":%d,"occurredAt":"%s"}""".formatted(eventId, TRANSFER_COMPLETED, transfer.id(), transfer.entryId(),
            transfer.fromAccountId(), transfer.toAccountId(), transfer.amount().cents(), transfer.createdAt());
        jdbc.sql("""
                INSERT INTO outbox_events (event_id, event_type, aggregate_id, partition_key, payload, created_at)
                VALUES (:eventId, :type, :aggregateId, :key, CAST(:payload AS jsonb), :createdAt)
                """)
            .param("eventId", eventId)
            .param("type", TRANSFER_COMPLETED)
            .param("aggregateId", transfer.id())
            .param("key", transfer.fromAccountId().toString())
            .param("payload", payload)
            .param("createdAt", Timestamp.from(transfer.createdAt()))
            .update();
    }
}
