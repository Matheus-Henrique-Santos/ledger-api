-- Snapshot diário de saldo (dia local da instituição). Cada linha diz: "até a partida last_seq desta conta,
-- o saldo era balance_cents". O extrato parte do snapshot mais próximo em vez de somar o histórico inteiro.
CREATE TABLE daily_balances (
    account_id    uuid        NOT NULL REFERENCES accounts (id),
    day           date        NOT NULL,
    last_seq      bigint      NOT NULL CHECK (last_seq > 0),
    balance_cents bigint      NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, day)
);

CREATE UNIQUE INDEX daily_balances_account_seq_idx ON daily_balances (account_id, last_seq DESC);
