#!/usr/bin/env bash
# Applies the idempotent role/schema bootstrap to the running postgres container.
# Usage (from anywhere): infra/scripts/db-bootstrap.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ENV_FILE="$ROOT/.env"

if [[ ! -f "$ENV_FILE" ]]; then
  echo "Missing $ENV_FILE (copy .env.example and set real passwords)." >&2
  exit 1
fi

set -a
# shellcheck source=/dev/null
source "$ENV_FILE"
set +a

: "${POSTGRES_DB:?POSTGRES_DB is missing or empty in .env}"
: "${POSTGRES_USER:?POSTGRES_USER is missing or empty in .env}"
: "${BACKEND_DB_PASSWORD:?BACKEND_DB_PASSWORD is missing or empty in .env}"
: "${AI_DB_PASSWORD:?AI_DB_PASSWORD is missing or empty in .env}"

# Passwords are passed by name only (-e VAR), so values never appear on the command line.
docker compose --env-file "$ENV_FILE" -f "$ROOT/infra/docker-compose.yml" exec -T \
  -e BACKEND_DB_PASSWORD -e AI_DB_PASSWORD \
  postgres psql -v ON_ERROR_STOP=1 --single-transaction \
  -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
  < "$ROOT/infra/postgres/bootstrap/01-roles-and-schemas.sql"

echo "Bootstrap applied."
