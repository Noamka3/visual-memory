-- Idempotent bootstrap of service roles and schemas.
-- Safe to run repeatedly. Run as POSTGRES_USER against POSTGRES_DB
-- via infra/scripts/db-bootstrap.sh (never through docker-entrypoint-initdb.d).
\set ON_ERROR_STOP on

-- Read passwords from the container environment (never hard-coded).
\getenv backend_password BACKEND_DB_PASSWORD
\getenv ai_password AI_DB_PASSWORD

-- Two of the statements below contain a password. PostgreSQL logs a statement that fails, and every
-- statement if the administrator has asked for it. Only for this session, neither happens.
SET log_min_error_statement = panic;
SET log_statement = none;
SET log_min_duration_statement = -1;

-- 1. Roles: create only if missing.
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'backend_app') THEN
    CREATE ROLE backend_app LOGIN;
  END IF;
  IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'ai_app') THEN
    CREATE ROLE ai_app LOGIN;
  END IF;
END
$$;

-- 2. Enforce attributes and passwords on every run.
ALTER ROLE backend_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
  NOREPLICATION NOBYPASSRLS PASSWORD :'backend_password';
ALTER ROLE ai_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
  NOREPLICATION NOBYPASSRLS PASSWORD :'ai_password';

-- 3. Database level: only our roles may connect.
REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO backend_app, ai_app;

-- 4. Nobody creates objects in "public" (USAGE stays: pgvector's type lives there).
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 5. One schema per service, owned by that service's role.
CREATE SCHEMA IF NOT EXISTS core AUTHORIZATION backend_app;
ALTER SCHEMA core OWNER TO backend_app;
REVOKE ALL ON SCHEMA core FROM PUBLIC;

CREATE SCHEMA IF NOT EXISTS retrieval AUTHORIZATION ai_app;
ALTER SCHEMA retrieval OWNER TO ai_app;
REVOKE ALL ON SCHEMA retrieval FROM PUBLIC;

-- 6. Default schema lookup per role.
ALTER ROLE backend_app IN DATABASE :"DBNAME" SET search_path = core;
ALTER ROLE ai_app      IN DATABASE :"DBNAME" SET search_path = retrieval, public;

-- 7. When PostgreSQL refuses a row, its error quotes the whole row, and so what is said or shown in a
-- video, or a title. "terse" keeps this out of the server log; the service still gets the full error.
-- It does not cover the first line of an error, or values that are part of the SQL text itself.
-- For new connections of every user. Only a superuser can change it.
ALTER DATABASE :"DBNAME" SET log_error_verbosity = terse;
