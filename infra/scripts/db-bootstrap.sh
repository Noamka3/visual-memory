#!/usr/bin/env bash
# Applies the idempotent role/schema bootstrap to the running postgres container.
# Usage (from anywhere): infra/scripts/db-bootstrap.sh
#
# The settings come from .env, which is read as text and never executed. Only plain NAME=value
# lines are understood, as in .env.example: a value is everything after the first "=". Quotes, a
# space, "$" and "#" mean different things to a shell and to Docker Compose, which reads the same
# file, so a value that holds anything but letters, digits and _ - . , : / @ % + = is refused.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ENV_FILE="$ROOT/.env"

if [[ ! -f "$ENV_FILE" ]]; then
  echo "Missing $ENV_FILE (copy .env.example and set real passwords)." >&2
  exit 1
fi

# Set here, so that a setting missing from the file is not taken from the caller's environment.
POSTGRES_DB="" POSTGRES_USER="" BACKEND_DB_PASSWORD="" AI_DB_PASSWORD=""
while IFS= read -r line || [[ -n "$line" ]]; do
  case "$line" in
    POSTGRES_DB=*)         POSTGRES_DB="${line#*=}" ;;
    POSTGRES_USER=*)       POSTGRES_USER="${line#*=}" ;;
    BACKEND_DB_PASSWORD=*) BACKEND_DB_PASSWORD="${line#*=}" ;;
    AI_DB_PASSWORD=*)      AI_DB_PASSWORD="${line#*=}" ;;
  esac
done < "$ENV_FILE"

readonly PLAIN_VALUE='^[A-Za-z0-9_.,:/@%+=-]+$'

# Stops unless the setting was found and its value is plain. The message never shows the value.
require_plain() {
  local name="$1" value="$2"
  if [[ -z "$value" ]]; then
    echo "$name is missing or empty in .env" >&2
    exit 1
  fi
  if [[ ! "$value" =~ $PLAIN_VALUE ]]; then
    echo "$name in .env is not a plain value: only letters, digits and _ - . , : / @ % + = are accepted" \
      "(no quotes, no spaces, no comment after the value)." >&2
    exit 1
  fi
}
require_plain POSTGRES_DB "$POSTGRES_DB"
require_plain POSTGRES_USER "$POSTGRES_USER"
require_plain BACKEND_DB_PASSWORD "$BACKEND_DB_PASSWORD"
require_plain AI_DB_PASSWORD "$AI_DB_PASSWORD"

# Passwords are passed by name only (-e VAR), so values never appear on the command line.
export BACKEND_DB_PASSWORD AI_DB_PASSWORD
docker compose --env-file "$ENV_FILE" -f "$ROOT/infra/docker-compose.yml" exec -T \
  -e BACKEND_DB_PASSWORD -e AI_DB_PASSWORD \
  postgres psql -v ON_ERROR_STOP=1 --single-transaction \
  -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
  < "$ROOT/infra/postgres/bootstrap/01-roles-and-schemas.sql"

echo "Bootstrap applied."
