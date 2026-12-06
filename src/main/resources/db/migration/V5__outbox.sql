-- Outbox transacional: o evento nasce no mesmo COMMIT da transferência e um relay publica no Kafka depois.
CREATE TABLE outbox_events (
    id             bigserial PRIMARY KEY,
    event_id       uuid        NOT NULL UNIQUE,
    event_type     text        NOT NULL,
    aggregate_id   uuid        NOT NULL,
    partition_key  text        NOT NULL,
    payload        jsonb       NOT NULL,
    created_at     timestamptz NOT NULL,
    published_at   timestamptz
);

CREATE INDEX outbox_pending_idx ON outbox_events (id) WHERE published_at IS NULL;
