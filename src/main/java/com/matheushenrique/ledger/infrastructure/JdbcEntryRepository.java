package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.EntryRepository;
import com.matheushenrique.ledger.domain.JournalEntry;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcEntryRepository implements EntryRepository {

    private record Header(UUID id, String description, UUID reversalOf, Instant createdAt) {}

    private final JdbcClient jdbc;

    JdbcEntryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(JournalEntry entry) {
        jdbc.sql("""
                INSERT INTO journal_entries (id, description, reversal_of, created_at)
                VALUES (:id, :description, :reversalOf, :createdAt)
                """)
            .param("id", entry.id())
            .param("description", entry.description())
            .param("reversalOf", entry.reversalOf())
            .param("createdAt", Timestamp.from(entry.createdAt()))
            .update();
        int line = 0;
        for (Posting posting : entry.postings()) {
            jdbc.sql("""
                    INSERT INTO postings (entry_id, line, account_id, direction, amount_cents)
                    VALUES (:entryId, :line, :accountId, :direction, :amount)
                    """)
                .param("entryId", entry.id())
                .param("line", ++line)
                .param("accountId", posting.accountId())
                .param("direction", posting.direction().name())
                .param("amount", posting.amount().cents())
                .update();
        }
    }

    @Override
    public Optional<JournalEntry> findById(UUID id) {
        return find("id = :id", id);
    }

    @Override
    public Optional<JournalEntry> findReversalOf(UUID entryId) {
        return find("reversal_of = :id", entryId);
    }

    @Override
    public boolean tryReserveKey(UUID clientId, String idempotencyKey, String requestHash, UUID entryId, Instant at) {
        return jdbc.sql("""
                INSERT INTO entry_requests (client_id, idempotency_key, request_hash, entry_id, created_at)
                VALUES (:clientId, :key, :hash, :entryId, :at)
                ON CONFLICT (client_id, idempotency_key) DO NOTHING
                """)
            .param("clientId", clientId)
            .param("key", idempotencyKey)
            .param("hash", requestHash)
            .param("entryId", entryId)
            .param("at", Timestamp.from(at))
            .update() == 1;
    }

    @Override
    public Optional<StoredRequest> findRequest(UUID clientId, String idempotencyKey) {
        return jdbc.sql("SELECT request_hash, entry_id FROM entry_requests WHERE client_id = :clientId AND idempotency_key = :key")
            .param("clientId", clientId)
            .param("key", idempotencyKey)
            .query((rs, n) -> new StoredRequest(rs.getString(1), rs.getObject(2, UUID.class)))
            .optional();
    }

    private Optional<JournalEntry> find(String condition, UUID id) {
        return jdbc.sql("SELECT id, description, reversal_of, created_at FROM journal_entries WHERE " + condition)
            .param("id", id)
            .query((rs, row) -> new Header(
                rs.getObject("id", UUID.class),
                rs.getString("description"),
                rs.getObject("reversal_of", UUID.class),
                rs.getTimestamp("created_at").toInstant()))
            .optional()
            .map(this::withPostings);
    }

    private JournalEntry withPostings(Header header) {
        List<Posting> postings = jdbc.sql("""
                SELECT account_id, direction, amount_cents FROM postings
                WHERE entry_id = :id ORDER BY line
                """)
            .param("id", header.id())
            .query((rs, row) -> new Posting(
                rs.getObject("account_id", UUID.class),
                Posting.Direction.valueOf(rs.getString("direction")),
                Money.ofCents(rs.getLong("amount_cents"))))
            .list();
        return new JournalEntry(header.id(), header.description(), postings, header.reversalOf(), header.createdAt());
    }
}
