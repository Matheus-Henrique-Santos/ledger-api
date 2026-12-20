package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ApiClientRepository;
import com.matheushenrique.ledger.application.ApiKey;
import com.matheushenrique.ledger.application.Caller;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcApiClientRepository implements ApiClientRepository {

    private final JdbcClient jdbc;

    JdbcApiClientRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insertClient(UUID clientId, String name, Instant createdAt) {
        jdbc.sql("INSERT INTO api_clients (id, name, active, created_at) VALUES (:id, :name, true, :createdAt)")
            .param("id", clientId)
            .param("name", name)
            .param("createdAt", Timestamp.from(createdAt))
            .update();
    }

    @Override
    public void insertKey(UUID clientId, ApiKey key, String keyHash) {
        jdbc.sql("""
                INSERT INTO api_keys (id, client_id, name, key_hash, admin, created_at)
                VALUES (:id, :clientId, :name, :hash, :admin, :createdAt)
                """)
            .param("id", key.id())
            .param("clientId", clientId)
            .param("name", key.name())
            .param("hash", keyHash)
            .param("admin", key.admin())
            .param("createdAt", Timestamp.from(key.createdAt()))
            .update();
    }

    @Override
    public boolean keyExists(String keyHash) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM api_keys WHERE key_hash = :hash)")
            .param("hash", keyHash)
            .query(Boolean.class)
            .single();
    }

    @Override
    public Optional<Caller> findActiveByKeyHash(String keyHash) {
        return jdbc.sql("""
                SELECT c.id, c.name, k.admin
                  FROM api_keys k JOIN api_clients c ON c.id = k.client_id
                 WHERE k.key_hash = :hash AND k.revoked_at IS NULL AND c.active
                """)
            .param("hash", keyHash)
            .query((rs, row) -> new Caller(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("admin")))
            .optional();
    }

    @Override
    public List<NamedClient> clientsNamed(String name) {
        return jdbc.sql("SELECT id, active FROM api_clients WHERE name = :name")
            .param("name", name)
            .query((rs, row) -> new NamedClient(rs.getObject("id", UUID.class), rs.getBoolean("active")))
            .list();
    }

    @Override
    public void lockName(String name) {
        // pg_advisory_xact_lock devolve void: o CASE entrega um valor que o driver sabe ler.
        jdbc.sql("SELECT CASE WHEN pg_advisory_xact_lock(hashtext('api_clients'), hashtext(:name)) IS NULL THEN 0 ELSE 1 END")
            .param("name", name)
            .query(Integer.class)
            .single();
    }

    @Override
    public void lockClient(UUID clientId) {
        jdbc.sql("SELECT id FROM api_clients WHERE id = :id FOR UPDATE")
            .param("id", clientId)
            .query(UUID.class)
            .optional();
    }

    @Override
    public List<ApiKey> keysOf(UUID clientId) {
        return jdbc.sql("""
                SELECT id, name, admin, created_at, revoked_at
                  FROM api_keys WHERE client_id = :clientId ORDER BY created_at, id
                """)
            .param("clientId", clientId)
            .query((rs, row) -> {
                Timestamp revokedAt = rs.getTimestamp("revoked_at");
                return new ApiKey(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("admin"),
                    rs.getTimestamp("created_at").toInstant(), revokedAt == null ? null : revokedAt.toInstant());
            })
            .list();
    }

    @Override
    public void revoke(UUID keyId, Instant revokedAt) {
        jdbc.sql("UPDATE api_keys SET revoked_at = :revokedAt WHERE id = :id")
            .param("revokedAt", Timestamp.from(revokedAt))
            .param("id", keyId)
            .update();
    }
}
