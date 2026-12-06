-- Paid events. Money is stored in the smallest unit (cents) as an integer: never a float.
-- 0 = free: registering confirms at once, as before.
ALTER TABLE events
    ADD COLUMN price_cents BIGINT NOT NULL DEFAULT 0 CHECK (price_cents >= 0);

-- A registration for a paid event holds its seat while the order waits for payment
-- (ticket-service). CONFIRMED once paid; deleted, and the seat given back, if the order is cancelled.
ALTER TABLE registrations
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'CONFIRMED'
        CHECK (status IN ('PENDING_PAYMENT', 'CONFIRMED'));

-- Transactional outbox: messages written in the same transaction as the change they announce,
-- published to Kafka afterwards by the relay (common's OutboxRelay).
CREATE TABLE outbox (
    id           UUID PRIMARY KEY,                    -- sent as the messageId header
    seq          BIGINT GENERATED ALWAYS AS IDENTITY, -- write order; rows of one transaction share created_at
    topic        VARCHAR(100) NOT NULL,
    message_key  VARCHAR(100) NOT NULL,
    type         VARCHAR(100) NOT NULL,
    payload      JSONB        NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ                          -- null until Kafka has acknowledged it
);

-- The relay's query: oldest unpublished first. Partial, so it stays as small as the backlog.
CREATE INDEX ix_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;
