-- Saldo materializado por conta. Um gatilho atualiza a linha na MESMA transação de cada partida, então
-- nenhum caminho (aplicação ou SQL direto) grava partida sem mexer no saldo, e a leitura do saldo é O(1).
-- A conciliação continua somando as partidas e acusa qualquer divergência (health "ledger" DOWN).
CREATE TABLE account_balances (
    account_id    uuid PRIMARY KEY REFERENCES accounts (id),
    balance_cents bigint      NOT NULL,
    version       bigint      NOT NULL CHECK (version >= 0),
    last_seq      bigint      NOT NULL DEFAULT 0,
    updated_at    timestamptz NOT NULL
);

INSERT INTO account_balances (account_id, balance_cents, version, last_seq, updated_at)
SELECT a.id,
       COALESCE(SUM(CASE p.direction WHEN 'CREDIT' THEN p.amount_cents ELSE -p.amount_cents END), 0),
       COUNT(p.seq),
       COALESCE(MAX(p.seq), 0),
       now()
FROM accounts a LEFT JOIN postings p ON p.account_id = a.id
GROUP BY a.id;

CREATE FUNCTION open_account_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO account_balances (account_id, balance_cents, version, last_seq, updated_at)
    VALUES (NEW.id, 0, 0, 0, now());
    RETURN NULL;
END;
$$;

CREATE TRIGGER accounts_open_balance AFTER INSERT ON accounts
    FOR EACH ROW EXECUTE FUNCTION open_account_balance();

-- A conta já está travada (SELECT … FOR UPDATE) por quem lança, então esta linha nunca é disputada à toa.
CREATE FUNCTION apply_posting_to_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE account_balances
       SET balance_cents = balance_cents + CASE NEW.direction WHEN 'CREDIT' THEN NEW.amount_cents ELSE -NEW.amount_cents END,
           version       = version + 1,
           last_seq      = GREATEST(last_seq, NEW.seq),
           updated_at    = now()
     WHERE account_id = NEW.account_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'account % has no materialized balance', NEW.account_id USING ERRCODE = 'foreign_key_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER postings_apply_balance AFTER INSERT ON postings
    FOR EACH ROW EXECUTE FUNCTION apply_posting_to_balance();

-- O saldo só muda pelos gatilhos acima: UPDATE/DELETE direto (profundidade de gatilho 0) é recusado.
CREATE FUNCTION reject_direct_balance_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF pg_trigger_depth() <= 1 THEN
        RAISE EXCEPTION 'account_balances is maintained by triggers (%)', TG_OP USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN CASE TG_OP WHEN 'DELETE' THEN OLD ELSE NEW END;
END;
$$;

CREATE TRIGGER account_balances_guard BEFORE UPDATE OR DELETE ON account_balances
    FOR EACH ROW EXECUTE FUNCTION reject_direct_balance_change();

-- Ordem do extrato (V6): seq vem de uma sequência global e é atribuído no INSERT da partida. Toda partida
-- de uma conta é gravada com a conta travada, então, POR CONTA, seq cresce na mesma ordem dos COMMITs;
-- entre contas diferentes seq não promete ordem de COMMIT (e o extrato nunca mistura contas).
COMMENT ON COLUMN postings.seq IS
    'Ordem global de inserção; por conta, crescente na ordem de COMMIT (partidas só entram com a conta travada).';
