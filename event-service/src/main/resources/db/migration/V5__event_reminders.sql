-- Reminders sent to attendees the day before an event, one row per sending.
--
-- Deliberately no unique constraint on event_id: this table records what was actually sent, like
-- an email provider's log. If two instances both run the reminder job, two rows (two emails) appear.
-- Preventing that is the job lock's responsibility (see the scheduled job and its tests).
CREATE TABLE event_reminders (
    id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id BIGINT      NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    sent_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_by  TEXT        NOT NULL   -- instance that sent it, to see which one ran the job
);

CREATE INDEX ix_event_reminders_event ON event_reminders (event_id);
