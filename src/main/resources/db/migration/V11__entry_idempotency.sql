-- Idempotency-Key opcional em POST /v1/entries: a chave é reservada (por cliente) antes do
-- lançamento, na mesma transação; repetição com o mesmo corpo devolve o lançamento original.
CREATE TABLE entry_requests (
    client_id       uuid        NOT NULL REFERENCES api_clients (id),
    idempotency_key varchar(64) NOT NULL,
    request_hash    char(64)    NOT NULL,
    entry_id        uuid        NOT NULL UNIQUE REFERENCES journal_entries (id) DEFERRABLE INITIALLY DEFERRED,
    created_at      timestamptz NOT NULL,
    PRIMARY KEY (client_id, idempotency_key)
);

CREATE TRIGGER entry_requests_immutable BEFORE UPDATE OR DELETE ON entry_requests
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();
