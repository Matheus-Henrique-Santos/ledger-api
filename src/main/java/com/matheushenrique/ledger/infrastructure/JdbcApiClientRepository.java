package com.matheushenrique.ledger.infrastructure;

import com.matheushenrique.ledger.application.ApiClientRepository;
import com.matheushenrique.ledger.application.Caller;
import java.sql.Timestamp;
import java.time.Instant;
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
    public void insert(Caller client, String keyHash, Instant createdAt) {
        if (!insertIfAbsent(client, keyHash, createdAt)) {
            throw new IllegalStateException("chave de API repetida");
        }
    }

    @Override
    public boolean insertIfAbsent(Caller client, String keyHash, Instant createdAt) {
        return jdbc.sql("""
                INSERT INTO api_clients (id, name, key_hash, admin, active, created_at)
                VALUES (:id, :name, :hash, :admin, true, :createdAt)
                ON CONFLICT (key_hash) DO NOTHING
                """)
            .param("id", client.clientId())
            .param("name", client.name())
            .param("hash", keyHash)
            .param("admin", client.admin())
            .param("createdAt", Timestamp.from(createdAt))
            .update() == 1;
    }

    @Override
    public Optional<Caller> findActiveByKeyHash(String keyHash) {
        return jdbc.sql("SELECT id, name, admin FROM api_clients WHERE key_hash = :hash AND active")
            .param("hash", keyHash)
            .query((rs, row) -> new Caller(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("admin")))
            .optional();
    }
}
