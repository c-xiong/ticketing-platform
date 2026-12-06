-- Database-per-service: each service owns its schema and never reads another service's tables.
-- One Postgres instance locally to save resources; separate instances in production.
--
-- Idempotent (psql's \gexec runs each generated statement), because it runs twice: by the
-- postgres image on an empty volume, and by the create-databases service in compose.yaml on
-- every start, which adds the databases of new services to an existing volume.
SELECT format('CREATE DATABASE %I', name)
  FROM unnest(ARRAY['users_db', 'events_db', 'tickets_db', 'notifications_db']) AS name
 WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = name)
\gexec
