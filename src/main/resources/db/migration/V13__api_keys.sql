-- Um cliente passa a ter várias chaves, com escopos diferentes: a admin do backoffice deposita e a comum do
-- aplicativo transfere, as duas nas mesmas contas. A chave que cada cliente já usa continua valendo.
CREATE TABLE api_keys (
    id         uuid PRIMARY KEY,
    client_id  uuid        NOT NULL REFERENCES api_clients (id),
    name       text        NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    key_hash   char(64)    NOT NULL UNIQUE CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    admin      boolean     NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    revoked_at timestamptz
);
CREATE INDEX api_keys_client_idx ON api_keys (client_id, created_at);

INSERT INTO api_keys (id, client_id, name, key_hash, admin, created_at)
SELECT gen_random_uuid(), id, 'principal', key_hash, admin, created_at FROM api_clients;

-- api_clients.active segue desligando o cliente inteiro, com todas as chaves. As colunas antigas ficam nesta versão
-- para a anterior continuar autenticando durante a troca (ou se for preciso voltar); saem numa migration seguinte.
ALTER TABLE api_clients ALTER COLUMN key_hash DROP NOT NULL;
COMMENT ON COLUMN api_clients.key_hash IS 'obsoleta: ver api_keys';
COMMENT ON COLUMN api_clients.admin IS 'obsoleta: ver api_keys';
