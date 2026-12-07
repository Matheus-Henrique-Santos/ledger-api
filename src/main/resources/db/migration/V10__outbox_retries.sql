-- Relay resiliente: tentativas por evento, evento venenoso marcado (failed_at) para não travar a fila,
-- e índice para a limpeza dos publicados antigos.
ALTER TABLE outbox_events
    ADD COLUMN attempts   integer     NOT NULL DEFAULT 0,
    ADD COLUMN last_error text,
    ADD COLUMN failed_at  timestamptz;

DROP INDEX outbox_pending_idx;
CREATE INDEX outbox_pending_idx ON outbox_events (id) WHERE published_at IS NULL AND failed_at IS NULL;
CREATE INDEX outbox_published_at_idx ON outbox_events (published_at) WHERE published_at IS NOT NULL;
