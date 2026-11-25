-- Indexes for the public event search. Each one matches a query shape in EventSearchRepository.
--
-- Public listings only ever show PUBLISHED events, so the B-tree indexes are partial
-- (WHERE status = 'PUBLISHED'): drafts and cancelled events don't take space in them.
-- Column order follows the rule "equality columns first, then the range / sort columns":
-- city is compared with =, starts_at is a range and the sort key, id breaks ties for keyset paging.

-- Filter by city and date range, ordered by start time.
CREATE INDEX ix_events_published_city_starts
    ON events (city, starts_at, id) WHERE status = 'PUBLISHED';

-- Date range without a city, ordered by start time.
CREATE INDEX ix_events_published_starts
    ON events (starts_at, id) WHERE status = 'PUBLISHED';

-- "Contains this tag" (tags @> ARRAY['music']). A B-tree cannot search inside an array;
-- GIN (generalized inverted index) maps each tag to the rows that have it.
CREATE INDEX ix_events_tags ON events USING GIN (tags);

-- An organizer's own events ("my events").
CREATE INDEX ix_events_owner_starts ON events (owner_id, starts_at);
