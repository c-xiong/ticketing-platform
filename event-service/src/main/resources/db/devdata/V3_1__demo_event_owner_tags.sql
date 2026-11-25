-- Dev only: give the demo events an owner and tags.
-- Owner 2 is the demo organizer olivia@example.com, the second account user-service creates
-- on an empty users_db in the dev profile. Ids are not shared across services, so this is a
-- development convenience, not a reference the database can check.
UPDATE events SET owner_id = 2, tags = '{tech,java}',
                  description = 'Talks and networking for Java developers.'
 WHERE title = 'Zurich Java Meetup';
UPDATE events SET owner_id = 2, tags = '{tech,kafka}',
                  description = 'Event streaming in practice.'
 WHERE title = 'Berlin Kafka Night';
UPDATE events SET owner_id = 2, tags = '{social,games}',
                  description = 'Board games and drinks.'
 WHERE title = 'Munich Board Game Social';
