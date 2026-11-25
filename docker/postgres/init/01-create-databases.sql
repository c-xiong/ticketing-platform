-- Database-per-service: each service owns its schema and never reads another service's tables.
-- One Postgres instance locally to save resources; separate instances in production.
CREATE DATABASE users_db;
CREATE DATABASE events_db;
