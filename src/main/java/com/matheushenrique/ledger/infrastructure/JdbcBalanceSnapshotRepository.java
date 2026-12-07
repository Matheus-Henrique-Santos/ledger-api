package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.BalanceSnapshotRepository;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * O corte é por seq, não por horário: last_seq = maior seq das partidas lançadas antes do fim do dia, e o saldo
 * soma TODAS as partidas da conta até esse seq. Assim o snapshot vale exatamente para "seq &lt;= last_seq", que é
 * a ordem do extrato, mesmo se duas transações perto da meia-noite pegaram a trava fora da ordem do relógio.
 */
@Repository
class JdbcBalanceSnapshotRepository implements BalanceSnapshotRepository {

    private final JdbcClient jdbc;

    JdbcBalanceSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public int closeDay(LocalDate day, Instant dayEnd) {
        return jdbc.sql("""
                WITH prev AS (
                    SELECT DISTINCT ON (account_id) account_id, last_seq, balance_cents
                    FROM daily_balances
                    ORDER BY account_id, last_seq DESC
                ),
                cut AS (
                    SELECT p.account_id, MAX(p.seq) AS last_seq
                    FROM postings p
                    JOIN journal_entries e ON e.id = p.entry_id
                    LEFT JOIN prev ON prev.account_id = p.account_id
                    WHERE e.created_at < :dayEnd AND p.seq > COALESCE(prev.last_seq, 0)
                    GROUP BY p.account_id
                )
                INSERT INTO daily_balances (account_id, day, last_seq, balance_cents)
                SELECT c.account_id, :day, c.last_seq,
                       COALESCE(prev.balance_cents, 0) + (
                           SELECT SUM(CASE q.direction WHEN 'CREDIT' THEN q.amount_cents ELSE -q.amount_cents END)
                           FROM postings q
                           WHERE q.account_id = c.account_id
                             AND q.seq > COALESCE(prev.last_seq, 0) AND q.seq <= c.last_seq)
                FROM cut c
                LEFT JOIN prev ON prev.account_id = c.account_id
                WHERE NOT EXISTS (SELECT 1 FROM daily_balances d WHERE d.account_id = c.account_id AND d.day >= :day)
                ON CONFLICT (account_id, day) DO NOTHING
                """)
            .param("day", Date.valueOf(day))
            .param("dayEnd", Timestamp.from(dayEnd))
            .update();
    }
}
