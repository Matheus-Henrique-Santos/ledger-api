package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.LimitRepository;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.TransferLimits;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcLimitRepository implements LimitRepository {

    private final JdbcClient jdbc;

    JdbcLimitRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<TransferLimits> find(UUID accountId) {
        return jdbc.sql("SELECT daily_cents, nightly_cents FROM account_limits WHERE account_id = :id")
            .param("id", accountId)
            .query((rs, row) -> new TransferLimits(
                Money.ofCents(rs.getLong("daily_cents")), Money.ofCents(rs.getLong("nightly_cents"))))
            .optional();
    }

    @Override
    public void save(UUID accountId, TransferLimits limits) {
        jdbc.sql("""
                INSERT INTO account_limits (account_id, daily_cents, nightly_cents, updated_at)
                VALUES (:id, :daily, :nightly, now())
                ON CONFLICT (account_id) DO UPDATE
                   SET daily_cents = EXCLUDED.daily_cents, nightly_cents = EXCLUDED.nightly_cents, updated_at = now()
                """)
            .param("id", accountId)
            .param("daily", limits.daily().cents())
            .param("nightly", limits.nightly().cents())
            .update();
    }

    @Override
    public Money outgoingSince(UUID accountId, Instant since, UUID exceptTransferId) {
        Long cents = jdbc.sql("""
                SELECT COALESCE(SUM(amount_cents), 0) FROM transfers
                WHERE from_account_id = :id AND created_at >= :since
                  AND (CAST(:except AS uuid) IS NULL OR id <> CAST(:except AS uuid))
                  AND NOT EXISTS (SELECT 1 FROM journal_entries r WHERE r.reversal_of = transfers.entry_id)
                """)
            .param("id", accountId)
            .param("since", Timestamp.from(since))
            .param("except", exceptTransferId == null ? null : exceptTransferId.toString())
            .query(Long.class)
            .single();
        return Money.ofCents(cents);
    }
}
