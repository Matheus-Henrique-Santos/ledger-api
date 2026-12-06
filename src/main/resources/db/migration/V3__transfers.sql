-- Transferências: a chave de idempotência é única; o lançamento correspondente é gravado na mesma transação.
CREATE TABLE transfers (
    id              uuid PRIMARY KEY,
    idempotency_key varchar(64) NOT NULL UNIQUE,
    request_hash    char(64)    NOT NULL,
    from_account_id uuid        NOT NULL REFERENCES accounts (id) DEFERRABLE INITIALLY DEFERRED,
    to_account_id   uuid        NOT NULL REFERENCES accounts (id) DEFERRABLE INITIALLY DEFERRED,
    amount_cents    bigint      NOT NULL CHECK (amount_cents > 0),
    description     text        NOT NULL CHECK (length(description) BETWEEN 1 AND 140),
    entry_id        uuid        NOT NULL UNIQUE REFERENCES journal_entries (id) DEFERRABLE INITIALLY DEFERRED,
    created_at      timestamptz NOT NULL,
    CHECK (from_account_id <> to_account_id)
);

CREATE INDEX transfers_from_idx ON transfers (from_account_id, created_at);
CREATE INDEX transfers_to_idx ON transfers (to_account_id, created_at);

CREATE TRIGGER transfers_immutable BEFORE UPDATE OR DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();
