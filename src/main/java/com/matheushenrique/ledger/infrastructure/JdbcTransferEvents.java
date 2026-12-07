package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.TransferEvents;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.Transfer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Grava o evento no outbox dentro da transação corrente; só existe evento se a transferência foi confirmada. */
@Component
class JdbcTransferEvents implements TransferEvents {

    static final String TRANSFER_COMPLETED = "TransferCompleted";
    static final String ENTRY_REVERSED = "EntryReversed";

    private final JdbcClient jdbc;

    JdbcTransferEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void entryReversed(JournalEntry reversal) {
        UUID eventId = UUID.randomUUID();
        // Estorno de transferência usa a mesma chave de partição (conta de origem) do TransferCompleted:
        // no tópico, o estorno nunca chega antes da transferência que ele desfaz.
        record Origin(UUID transferId, UUID fromAccountId) {}
        Origin origin = jdbc.sql("SELECT id, from_account_id FROM transfers WHERE entry_id = :entryId")
            .param("entryId", reversal.reversalOf())
            .query((rs, n) -> new Origin(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
            .optional()
            .orElse(null);
        String key = origin != null ? origin.fromAccountId().toString() : reversal.postings().getFirst().accountId().toString();
        String transferId = origin != null ? "\"" + origin.transferId() + "\"" : "null";
        String payload = """
            {"eventId":"%s","type":"%s","entryId":"%s","reversalOf":"%s","transferId":%s,"occurredAt":"%s"}"""
            .formatted(eventId, ENTRY_REVERSED, reversal.id(), reversal.reversalOf(), transferId, reversal.createdAt());
        insert(eventId, ENTRY_REVERSED, reversal.reversalOf(), key, payload, reversal.createdAt());
    }

    private void insert(UUID eventId, String type, UUID aggregateId, String key, String payload, Instant createdAt) {
        jdbc.sql("""
                INSERT INTO outbox_events (event_id, event_type, aggregate_id, partition_key, payload, created_at)
                VALUES (:eventId, :type, :aggregateId, :key, CAST(:payload AS jsonb), :createdAt)
                """)
            .param("eventId", eventId)
            .param("type", type)
            .param("aggregateId", aggregateId)
            .param("key", key)
            .param("payload", payload)
            .param("createdAt", Timestamp.from(createdAt))
            .update();
    }

    @Override
    public void transferCompleted(Transfer transfer) {
        UUID eventId = UUID.randomUUID();
        // Só UUIDs, números e instante ISO: nenhum texto livre do cliente entra no JSON.
        String payload = """
            {"eventId":"%s","type":"%s","transferId":"%s","entryId":"%s","fromAccountId":"%s","toAccountId":"%s",\
            "amountCents":%d,"occurredAt":"%s"}""".formatted(eventId, TRANSFER_COMPLETED, transfer.id(), transfer.entryId(),
            transfer.fromAccountId(), transfer.toAccountId(), transfer.amount().cents(), transfer.createdAt());
        insert(eventId, TRANSFER_COMPLETED, transfer.id(), transfer.fromAccountId().toString(), payload, transfer.createdAt());
    }
}
