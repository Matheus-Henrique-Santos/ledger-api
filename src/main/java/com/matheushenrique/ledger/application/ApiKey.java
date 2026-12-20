package com.matheushenrique.ledger.application;

import java.time.Instant;
import java.util.UUID;

/** Chave de API de um cliente, sem o segredo: só o hash é guardado. Revogada quando revokedAt está preenchido. */
public record ApiKey(UUID id, String name, boolean admin, Instant createdAt, Instant revokedAt) {

    public boolean active() {
        return revokedAt == null;
    }
}
