-- Metadados do razão. As tabelas de contas e lançamentos chegam na fase B.
CREATE TABLE ledger_info (
    key        text PRIMARY KEY,
    value      text NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO ledger_info (key, value) VALUES
    ('currency', 'BRL'),
    ('amount_unit', 'cents');
