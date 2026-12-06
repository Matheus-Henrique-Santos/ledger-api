package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.TransferRepository;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Transfer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcTransferRepository implements TransferRepository {

    private static final String COLUMNS =
        "id, idempotency_key, from_account_id, to_account_id, amount_cents, description, entry_id, created_at, request_hash";

    private final JdbcClient jdbc;

    JdbcTransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryInsert(UUID clientId, Transfer transfer, String fingerprint) {
        int inserted = jdbc.sql("""
                INSERT INTO transfers (id, client_id, idempotency_key, request_hash, from_account_id, to_account_id,
                                       amount_cents, description, entry_id, created_at)
                VALUES (:id, :clientId, :key, :hash, :from, :to, :amount, :description, :entryId, :createdAt)
                ON CONFLICT (client_id, idempotency_key) DO NOTHING
                """)
            .param("id", transfer.id())
            .param("clientId", clientId)
            .param("key", transfer.idempotencyKey())
            .param("hash", fingerprint)
            .param("from", transfer.fromAccountId())
            .param("to", transfer.toAccountId())
            .param("amount", transfer.amount().cents())
            .param("description", transfer.description())
            .param("entryId", transfer.entryId())
            .param("createdAt", Timestamp.from(transfer.createdAt()))
            .update();
        return inserted == 1;
    }

    @Override
    public Optional<Stored> findByKey(UUID clientId, String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE client_id = :clientId AND idempotency_key = :key")
            .param("clientId", clientId)
            .param("key", idempotencyKey)
            .query((rs, row) -> new Stored(map(rs), rs.getString("request_hash")))
            .optional();
    }

    @Override
    public Optional<Transfer> findById(UUID clientId, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transfers WHERE client_id = :clientId AND id = :id")
            .param("clientId", clientId)
            .param("id", id)
            .query((rs, row) -> map(rs))
            .optional();
    }

    private static Transfer map(ResultSet rs) throws SQLException {
        return new Transfer(
            rs.getObject("id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getObject("from_account_id", UUID.class),
            rs.getObject("to_account_id", UUID.class),
            Money.ofCents(rs.getLong("amount_cents")),
            rs.getString("description"),
            rs.getObject("entry_id", UUID.class),
            rs.getTimestamp("created_at").toInstant());
    }
}
