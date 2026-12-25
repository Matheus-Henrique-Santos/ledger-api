-- flyway:executeInTransaction=false
-- Contagem dos eventos venenosos para /metrics sem varrer a tabela (que guarda 7 dias de publicados).
-- CONCURRENTLY não bloqueia gravações; o Flyway roda esta migration fora de transação.
-- Um CONCURRENTLY interrompido deixa o índice INVALID; o DROP antes evita que o IF NOT EXISTS o aceite no repair.
DROP INDEX CONCURRENTLY IF EXISTS outbox_failed_idx;
CREATE INDEX CONCURRENTLY IF NOT EXISTS outbox_failed_idx ON outbox_events (id)
    WHERE failed_at IS NOT NULL AND published_at IS NULL;
