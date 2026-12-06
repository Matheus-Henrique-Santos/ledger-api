package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ReconciliationRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcReconciliationRepository implements ReconciliationRepository {

    private static final String EFFECT = "CASE direction WHEN 'CREDIT' THEN amount_cents ELSE -amount_cents END";

    private final JdbcClient jdbc;

    JdbcReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Report run() {
        long total = jdbc.sql("SELECT COALESCE(SUM(" + EFFECT + "), 0) FROM postings").query(Long.class).single();
        String unbalanced = "SELECT entry_id FROM postings GROUP BY entry_id HAVING SUM(" + EFFECT + ") <> 0 OR COUNT(*) < 2";
        long unbalancedCount = jdbc.sql("SELECT COUNT(*) FROM (" + unbalanced + ") u").query(Long.class).single();
        List<UUID> sample = jdbc.sql(unbalanced + " ORDER BY entry_id LIMIT 20").query(UUID.class).list();
        long withoutPostings = jdbc.sql("""
                SELECT COUNT(*) FROM journal_entries e WHERE NOT EXISTS (SELECT 1 FROM postings p WHERE p.entry_id = e.id)
                """).query(Long.class).single();
        long mismatched = jdbc.sql("""
                SELECT COUNT(*) FROM transfers t
                WHERE NOT EXISTS (SELECT 1 FROM postings d WHERE d.entry_id = t.entry_id AND d.account_id = t.from_account_id
                                    AND d.direction = 'DEBIT' AND d.amount_cents = t.amount_cents)
                   OR NOT EXISTS (SELECT 1 FROM postings c WHERE c.entry_id = t.entry_id AND c.account_id = t.to_account_id
                                    AND c.direction = 'CREDIT' AND c.amount_cents = t.amount_cents)
                """).query(Long.class).single();
        return new Report(total, unbalancedCount, sample, withoutPostings, mismatched);
    }
}
