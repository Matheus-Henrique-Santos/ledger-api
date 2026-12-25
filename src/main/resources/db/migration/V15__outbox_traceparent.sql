-- Rastreio W3C do pedido que gerou o evento: o relay manda no header traceparent da mensagem do Kafka e o
-- consumidor continua o mesmo trace. Coluna nula, sem default: ALTER só de catálogo, sem reescrever a tabela.
SET LOCAL lock_timeout = '3s';
ALTER TABLE outbox_events ADD COLUMN IF NOT EXISTS traceparent text;
