package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.StatementRepository;
import com.matheushenrique.ledger.domain.Money;
import com.matheushenrique.ledger.domain.Posting;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcStatementRepository implements StatementRepository {

    private final JdbcClient jdbc;

    JdbcStatementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Line> page(UUID accountId, Long beforeSeq, int limit) {
        return jdbc.sql("""
                SELECT p.seq, p.entry_id, p.direction, p.amount_cents, e.description, e.created_at,
                       COALESCE(s.balance_cents, 0) + COALESCE((
                           SELECT SUM(CASE q.direction WHEN 'CREDIT' THEN q.amount_cents ELSE -q.amount_cents END)
                           FROM postings q
                           WHERE q.account_id = p.account_id AND q.seq > COALESCE(s.last_seq, 0) AND q.seq <= p.seq
                       ), 0) AS balance_after
                FROM postings p JOIN journal_entries e ON e.id = p.entry_id
                -- Parte do snapshot diário mais próximo: soma só as partidas desde ele, não o histórico inteiro.
                LEFT JOIN LATERAL (
                    SELECT d.last_seq, d.balance_cents FROM daily_balances d
                    WHERE d.account_id = p.account_id AND d.last_seq <= p.seq
                    ORDER BY d.last_seq DESC LIMIT 1
                ) s ON true
                WHERE p.account_id = :account AND (CAST(:before AS bigint) IS NULL OR p.seq < CAST(:before AS bigint))
                ORDER BY p.seq DESC
                LIMIT :limit
                """)
            .param("account", accountId)
            .param("before", beforeSeq)
            .param("limit", limit)
            .query((rs, row) -> new Line(
                rs.getLong("seq"),
                rs.getObject("entry_id", UUID.class),
                Posting.Direction.valueOf(rs.getString("direction")),
                Money.ofCents(rs.getLong("amount_cents")),
                rs.getString("description"),
                rs.getTimestamp("created_at").toInstant(),
                Money.ofCents(rs.getLong("balance_after"))))
            .list();
    }
}
