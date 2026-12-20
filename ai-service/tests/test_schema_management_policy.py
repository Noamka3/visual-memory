"""Guard: tables are created and changed only by Alembic migrations, never by SQLAlchemy."""

from pathlib import Path

import pytest

SERVICE_ROOT = Path(__file__).resolve().parents[1]
SOURCE_DIRECTORIES = ("app", "alembic")
FORBIDDEN_CALLS = ("create_all(", "drop_all(")


def source_files() -> list[Path]:
    return sorted(
        path for directory in SOURCE_DIRECTORIES for path in (SERVICE_ROOT / directory).rglob("*.py")
    )


def test_source_files_are_found() -> None:
    assert source_files(), "guard would be vacuous without source files"


@pytest.mark.parametrize("path", source_files(), ids=lambda path: str(path.relative_to(SERVICE_ROOT)))
def test_no_automatic_schema_creation(path: Path) -> None:
    content = path.read_text(encoding="utf-8")

    for call in FORBIDDEN_CALLS:
        assert call not in content, f"{call} found in {path.relative_to(SERVICE_ROOT)}; use an Alembic migration"
