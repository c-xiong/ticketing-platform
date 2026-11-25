-- Ownership, richer content, tags and optimistic locking.
-- owner_id is the user id from the access token ("sub"). There is no foreign key: users live in
-- another service's database (database per service), so the reference cannot be enforced here.
ALTER TABLE events
    ADD COLUMN owner_id    BIGINT,
    ADD COLUMN description TEXT        NOT NULL DEFAULT '',
    ADD COLUMN tags        TEXT[]      NOT NULL DEFAULT '{}',
    ADD COLUMN version     BIGINT      NOT NULL DEFAULT 0,    -- incremented on every update (@Version)
    ADD COLUMN updated_at  TIMESTAMPTZ NOT NULL DEFAULT now();

-- Rows created before ownership existed get a placeholder owner (0 = no real user).
UPDATE events SET owner_id = 0 WHERE owner_id IS NULL;
ALTER TABLE events ALTER COLUMN owner_id SET NOT NULL;

ALTER TABLE events
    ADD CONSTRAINT ck_events_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'CANCELLED'));
