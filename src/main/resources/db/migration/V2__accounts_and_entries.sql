-- Contas, lançamentos e partidas. Lançamentos e partidas são imutáveis e sempre fecham em zero.
CREATE TABLE accounts (
    id          uuid PRIMARY KEY,
    holder_name text        NOT NULL CHECK (length(holder_name) BETWEEN 1 AND 120),
    document    varchar(14) CHECK (document ~ '^([0-9]{11}|[0-9]{14})$'),
    type        text        NOT NULL CHECK (type IN ('CUSTOMER', 'SYSTEM')),
    status      text        NOT NULL CHECK (status IN ('ACTIVE', 'BLOCKED')),
    created_at  timestamptz NOT NULL,
    CHECK (type = 'SYSTEM' OR document IS NOT NULL)
);

CREATE TABLE journal_entries (
    id          uuid PRIMARY KEY,
    description text        NOT NULL CHECK (length(description) BETWEEN 1 AND 200),
    reversal_of uuid UNIQUE REFERENCES journal_entries (id),
    created_at  timestamptz NOT NULL
);

CREATE TABLE postings (
    entry_id     uuid     NOT NULL REFERENCES journal_entries (id),
    line         smallint NOT NULL CHECK (line > 0),
    account_id   uuid     NOT NULL REFERENCES accounts (id),
    direction    text     NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_cents bigint   NOT NULL CHECK (amount_cents > 0),
    PRIMARY KEY (entry_id, line)
);

CREATE INDEX postings_account_idx ON postings (account_id);

-- Imutabilidade: correção é sempre um novo lançamento (estorno), nunca UPDATE/DELETE.
CREATE FUNCTION reject_ledger_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger rows are immutable (%.%)', TG_TABLE_NAME, TG_OP USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER journal_entries_immutable BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();
CREATE TRIGGER postings_immutable BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();
CREATE TRIGGER journal_entries_no_truncate BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();
CREATE TRIGGER postings_no_truncate BEFORE TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_change();

-- Partida dobrada garantida pelo banco no COMMIT: cada lançamento tem 2+ partidas e soma zero.
CREATE FUNCTION check_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    total bigint;
    lines integer;
BEGIN
    SELECT COALESCE(SUM(CASE direction WHEN 'CREDIT' THEN amount_cents ELSE -amount_cents END), 0), COUNT(*)
      INTO total, lines
      FROM postings WHERE entry_id = NEW.entry_id;
    IF lines < 2 OR total <> 0 THEN
        RAISE EXCEPTION 'unbalanced journal entry % (lines=%, total=%)', NEW.entry_id, lines, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER postings_balanced AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced();

-- Conta de liquidação: contrapartida de depósitos e saques (pode ficar negativa).
INSERT INTO accounts (id, holder_name, document, type, status, created_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'Liquidação', NULL, 'SYSTEM', 'ACTIVE', now());
