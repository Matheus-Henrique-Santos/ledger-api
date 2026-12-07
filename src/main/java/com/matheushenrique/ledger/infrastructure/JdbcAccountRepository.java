package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.AccountRepository;
import com.matheushenrique.ledger.domain.Account;
import com.matheushenrique.ledger.domain.Document;
import com.matheushenrique.ledger.domain.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcAccountRepository implements AccountRepository {

    private static final String COLUMNS = "id, holder_name, document, type, status, created_at";

    private final JdbcClient jdbc;

    JdbcAccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(Account account, UUID ownerClientId) {
        jdbc.sql("""
                INSERT INTO accounts (id, holder_name, document, type, status, created_at, client_id)
                VALUES (:id, :holderName, :document, :type, :status, :createdAt, :clientId)
                """)
            .param("id", account.id())
            .param("clientId", ownerClientId)
            .param("holderName", account.holderName())
            .param("document", account.document() == null ? null : account.document().digits())
            .param("type", account.type().name())
            .param("status", account.status().name())
            .param("createdAt", Timestamp.from(account.createdAt()))
            .update();
    }

    @Override
    public Optional<Account> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id")
            .param("id", id)
            .query(JdbcAccountRepository::map)
            .optional();
    }

    @Override
    public Set<UUID> ownedBy(UUID clientId, Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(jdbc.sql("SELECT id FROM accounts WHERE client_id = :clientId AND id IN (:ids)")
            .param("clientId", clientId)
            .param("ids", ids)
            .query(UUID.class)
            .list());
    }

    @Override
    public Set<UUID> systemAccounts(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND id IN (:ids)")
            .param("ids", ids)
            .query(UUID.class)
            .list());
    }

    @Override
    public List<Account> lockInIdOrder(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id IN (:ids) ORDER BY id FOR UPDATE")
            .param("ids", ids)
            .query(JdbcAccountRepository::map)
            .list();
    }

    @Override
    public Money balanceOf(UUID accountId) {
        Long cents = jdbc.sql("SELECT balance_cents FROM account_balances WHERE account_id = :id")
            .param("id", accountId)
            .query(Long.class)
            .single();
        return Money.ofCents(cents);
    }

    @Override
    public void updateStatus(UUID accountId, Account.Status status) {
        jdbc.sql("UPDATE accounts SET status = :status WHERE id = :id")
            .param("status", status.name())
            .param("id", accountId)
            .update();
    }

    private static Account map(ResultSet rs, int row) throws SQLException {
        String document = rs.getString("document");
        return new Account(
            rs.getObject("id", UUID.class),
            rs.getString("holder_name"),
            document == null ? null : new Document(document),
            Account.Type.valueOf(rs.getString("type")),
            Account.Status.valueOf(rs.getString("status")),
            rs.getTimestamp("created_at").toInstant());
    }
}
