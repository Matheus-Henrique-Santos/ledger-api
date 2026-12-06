-- Sequência global das partidas: ordem estável para o extrato paginado por cursor.
ALTER TABLE postings ADD COLUMN seq bigserial;
ALTER TABLE postings ADD CONSTRAINT postings_seq_key UNIQUE (seq);
CREATE INDEX postings_account_seq_idx ON postings (account_id, seq DESC);
