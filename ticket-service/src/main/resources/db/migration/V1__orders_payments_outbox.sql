-- One order per seat held for a paid event (registration in event-service).
-- registration_id, event_id and user_id belong to other services: no foreign keys across databases.
CREATE TABLE orders (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    registration_id BIGINT       NOT NULL,
    event_id        BIGINT       NOT NULL,
    user_id         BIGINT       NOT NULL,
    event_title     VARCHAR(200) NOT NULL,
    amount_cents    BIGINT       NOT NULL CHECK (amount_cents > 0),
    currency        CHAR(3)      NOT NULL,
    status          VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING_PAYMENT', 'CONFIRMED', 'CANCELLED')),
    cancel_reason   VARCHAR(30),
    expires_at      TIMESTAMPTZ  NOT NULL,             -- pay before this, or the seat goes back
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- A redelivered RegistrationHeld message must not open a second order for the same seat.
    CONSTRAINT uq_orders_registration UNIQUE (registration_id)
);

-- The expiry scan: pending orders by deadline. Partial index: confirmed and cancelled orders
-- (almost all of them, over time) are not in it.
CREATE INDEX ix_orders_pending_expiry ON orders (expires_at) WHERE status = 'PENDING_PAYMENT';
CREATE INDEX ix_orders_user_created ON orders (user_id, created_at DESC);

-- Every payment notification received from the provider, once per idempotency key, with what
-- we did about it. A retried webhook finds its row and gets the same answer.
CREATE TABLE payments (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    idempotency_key     VARCHAR(100) NOT NULL,
    provider_payment_id VARCHAR(100) NOT NULL,
    order_id            BIGINT       NOT NULL,          -- as the provider sent it; may be unknown
    amount_cents        BIGINT       NOT NULL,
    currency            CHAR(3)      NOT NULL,
    provider_status     VARCHAR(20)  NOT NULL,
    outcome             VARCHAR(30)  NOT NULL,
    received_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_payments_idempotency_key UNIQUE (idempotency_key)
);
CREATE INDEX ix_payments_order ON payments (order_id);

-- Transactional outbox (same shape in every service; relayed by common's OutboxRelay).
CREATE TABLE outbox (
    id           UUID PRIMARY KEY,
    seq          BIGINT GENERATED ALWAYS AS IDENTITY,   -- write order; rows of one transaction share created_at
    topic        VARCHAR(100) NOT NULL,
    message_key  VARCHAR(100) NOT NULL,
    type         VARCHAR(100) NOT NULL,
    payload      JSONB        NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX ix_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;
