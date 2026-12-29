-- Read-only verification of the role/schema bootstrap. Expect pass = t on every row.
-- Run as POSTGRES_USER against POSTGRES_DB.
\set ON_ERROR_STOP on

SELECT check_name, pass FROM (VALUES
  ('core is owned by backend_app',
     (SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'core') = 'backend_app'),
  ('retrieval is owned by ai_app',
     (SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'retrieval') = 'ai_app'),
  ('backend_app has no access to retrieval', NOT has_schema_privilege('backend_app', 'retrieval', 'USAGE')),
  ('ai_app has no access to core',           NOT has_schema_privilege('ai_app', 'core', 'USAGE')),
  ('backend_app cannot create in public',    NOT has_schema_privilege('backend_app', 'public', 'CREATE')),
  ('ai_app cannot create in public',         NOT has_schema_privilege('ai_app', 'public', 'CREATE')),
  ('both roles can connect',
     has_database_privilege('backend_app', current_database(), 'CONNECT')
     AND has_database_privilege('ai_app', current_database(), 'CONNECT')),
  ('PUBLIC cannot connect', NOT has_database_privilege('public', current_database(), 'CONNECT')),
  ('roles have no elevated attributes',
     NOT EXISTS (SELECT FROM pg_roles WHERE rolname IN ('backend_app', 'ai_app')
                 AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls))),
  ('errors are logged without the refused row', current_setting('log_error_verbosity') = 'terse')
) AS checks(check_name, pass);

-- ai_app can use the pgvector type from "public".
SET ROLE ai_app;
SELECT '[1,2,3]'::vector AS ai_app_can_use_vector;
RESET ROLE;
