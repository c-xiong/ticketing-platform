-- Registrations and the seat counter they draw from.
--
-- The remaining-seat counter lives in its own table, not in events:
--   * Registering locks only this small row, so organizers editing an event and attendees
--     registering for it don't block each other.
--   * The Event entity is saved through JPA, which writes every column. A counter in events
--     would be overwritten with a stale value whenever an organizer saves (a lost update).
-- capacity stays on events (what the organizer set); remaining = capacity - seats taken.
CREATE TABLE event_seats (
    event_id  BIGINT PRIMARY KEY REFERENCES events (id) ON DELETE CASCADE,
    remaining INT    NOT NULL CHECK (remaining >= 0),   -- last line of defence: never below zero
    version   BIGINT NOT NULL DEFAULT 0                  -- used by the optimistic-locking strategy
);

-- Every existing event starts with all seats free (no registrations exist yet).
INSERT INTO event_seats (event_id, remaining)
SELECT id, capacity FROM events;

-- user_id is the "sub" of the access token; users live in another service, so no foreign key.
CREATE TABLE registrations (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id   BIGINT      NOT NULL REFERENCES events (id),
    user_id    BIGINT      NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- One registration per user per event. The database enforces it, so two concurrent
    -- requests from the same user cannot both succeed, whatever the application code does.
    CONSTRAINT uq_registrations_event_user UNIQUE (event_id, user_id)
);

-- "My registrations", newest first.
CREATE INDEX ix_registrations_user_created ON registrations (user_id, created_at DESC);
