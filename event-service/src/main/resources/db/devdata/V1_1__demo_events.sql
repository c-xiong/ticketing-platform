-- Dev-only demo rows. Loaded only with the `dev` profile (see application-dev.yml), never in prod or tests.
INSERT INTO events (title, city, starts_at, capacity, status) VALUES
    ('Zurich Java Meetup',      'Zurich', now() + interval '7 days',  100, 'PUBLISHED'),
    ('Berlin Kafka Night',      'Berlin', now() + interval '14 days',  50, 'PUBLISHED'),
    ('Munich Board Game Social','Munich', now() + interval '3 days',   20, 'PUBLISHED');
