-- One row per message handled. message_id is the outbox id of the message (Kafka header
-- "messageId"): a redelivered message hits the unique constraint and is not sent again.
CREATE TABLE notifications (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id UUID         NOT NULL,
    user_id    BIGINT       NOT NULL,
    kind       VARCHAR(40)  NOT NULL,
    subject    VARCHAR(200) NOT NULL,
    body       TEXT         NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_notifications_message UNIQUE (message_id)
);

CREATE INDEX ix_notifications_user_created ON notifications (user_id, created_at DESC);
