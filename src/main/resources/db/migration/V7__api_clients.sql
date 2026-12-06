-- Clientes de API (multi-cliente): cada conta de cliente e cada transferência pertencem a um cliente.
CREATE TABLE api_clients (
    id         uuid PRIMARY KEY,
    name       text        NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    key_hash   char(64)    NOT NULL UNIQUE CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    admin      boolean     NOT NULL DEFAULT false,
    active     boolean     NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL
);

-- Dados anteriores à autenticação ficam com um cliente "legado" inativo (chave aleatória que ninguém conhece).
INSERT INTO api_clients (id, name, key_hash, admin, active, created_at)
VALUES ('00000000-0000-0000-0000-0000000000a0', 'legado',
        encode(sha256(convert_to(gen_random_uuid()::text || clock_timestamp()::text, 'UTF8')), 'hex'),
        false, false, now());

ALTER TABLE accounts ADD COLUMN client_id uuid REFERENCES api_clients (id);
UPDATE accounts SET client_id = '00000000-0000-0000-0000-0000000000a0' WHERE type = 'CUSTOMER';
-- Conta de cliente sempre tem dono; conta de sistema nunca tem.
ALTER TABLE accounts ADD CONSTRAINT accounts_owner CHECK ((type = 'SYSTEM') = (client_id IS NULL));
CREATE INDEX accounts_client_idx ON accounts (client_id, id);

-- DEFAULT preenche as linhas antigas sem UPDATE (transfers é imutável por trigger).
ALTER TABLE transfers ADD COLUMN client_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-0000000000a0'
    REFERENCES api_clients (id);
ALTER TABLE transfers ALTER COLUMN client_id DROP DEFAULT;

-- Idempotency-Key passa a ser única por cliente: clientes diferentes podem usar a mesma chave.
ALTER TABLE transfers DROP CONSTRAINT transfers_idempotency_key_key;
ALTER TABLE transfers ADD CONSTRAINT transfers_client_key_unique UNIQUE (client_id, idempotency_key);
