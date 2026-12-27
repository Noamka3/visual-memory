"""Alembic configuration shared by alembic/env.py and the tests.

Autogenerate and the version table are restricted to the retrieval schema:

- Migrations connect with search_path = public, so retrieval is never the connection's
  default schema. Tables are then always reflected with their explicit schema name and
  match the explicitly qualified metadata (MetaData(schema="retrieval")).
- include_schemas=True with include_name() limits reflection to retrieval. The default
  schema (public) and core are never inspected, so no operations are generated for them.
"""

from typing import Any

from app.db.base import DB_SCHEMA
from app.db.models import Base  # through models, so that every table is registered

MIGRATION_SEARCH_PATH = "public"


def include_name(name: str | None, type_: str, parent_names: dict[str, str | None]) -> bool:
    """Reflect only the retrieval schema; name is None for the connection's default schema."""
    if type_ == "schema":
        return name == DB_SCHEMA
    return True


def migration_context_options() -> dict[str, Any]:
    return {
        "target_metadata": Base.metadata,
        "version_table_schema": DB_SCHEMA,
        "include_schemas": True,
        "include_name": include_name,
    }
