-- Docker entrypoint init script.
-- The database and user are created by docker-compose environment variables
-- (POSTGRES_DB / POSTGRES_USER / POSTGRES_PASSWORD). Schema is managed by Flyway.
-- Extensions that must exist before Flyway runs go here.
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";
CREATE EXTENSION IF NOT EXISTS vector;
