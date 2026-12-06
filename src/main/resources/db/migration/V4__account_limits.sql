-- Limites de transferência por conta (sem linha = padrão da configuração). Configuração, não razão: pode mudar.
CREATE TABLE account_limits (
    account_id    uuid PRIMARY KEY REFERENCES accounts (id),
    daily_cents   bigint      NOT NULL CHECK (daily_cents > 0),
    nightly_cents bigint      NOT NULL CHECK (nightly_cents > 0 AND nightly_cents <= daily_cents),
    updated_at    timestamptz NOT NULL
);
