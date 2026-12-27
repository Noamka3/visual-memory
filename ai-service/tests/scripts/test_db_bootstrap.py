"""infra/scripts/db-bootstrap.sh reads .env as data, and hands the settings on without showing them.

A copy of the script runs in a made-up tree with its own .env, and a stand-in for the docker
command records what it is given. No container is involved and the repository's .env is never read.
"""

import os
import shutil
import subprocess
from pathlib import Path

import pytest

from tests.conftest import leaked_pieces

SCRIPT = Path(__file__).resolve().parents[3] / "infra" / "scripts" / "db-bootstrap.sh"
SQL = "SELECT 'stands in for the bootstrap statements';\n"
# Made up. Shaped like generated secrets, with the punctuation that the script accepts.
BACKEND_PASSWORD = "Hq7Zx2Lw9Vb4Nk6Tr1Yp8Ds3+/="
AI_PASSWORD = "Jm5Gc0Qe8Uf3Wa7Xo2Ri6Bt9_.,:@%-"
# The last line has no line feed: it must count all the same.
PLAIN_DOTENV = f"""# Made-up values in the form of .env.example.
POSTGRES_DB=made_up_db
POSTGRES_USER=made_up_admin
POSTGRES_PASSWORD=not-read-by-this-script

BACKEND_DB_PASSWORD={BACKEND_PASSWORD}
VIDEO_MAX_UPLOAD_SIZE=1GB
AI_DB_PASSWORD={AI_PASSWORD}"""
STAND_IN_DOCKER = """#!/usr/bin/env bash
# Stands in for docker: records its arguments, its input and the two passwords of its environment.
here="$(dirname "$0")"
printf '%s\\n' "$@" > "$here/arguments"
printf '%s' "${BACKEND_DB_PASSWORD-}" > "$here/backend-password"
printf '%s' "${AI_DB_PASSWORD-}" > "$here/ai-password"
cat > "$here/input"
"""


def run_script(tmp_path: Path, dotenv: str | None, **environment: str) -> subprocess.CompletedProcess[str]:
    """Runs a copy of the script in a made-up tree, with the stand-in docker first on PATH."""
    tree = tmp_path / "tree"
    (tree / "infra" / "scripts").mkdir(parents=True)
    (tree / "infra" / "postgres" / "bootstrap").mkdir(parents=True)
    script = Path(shutil.copy(SCRIPT, tree / "infra" / "scripts"))
    (tree / "infra" / "postgres" / "bootstrap" / "01-roles-and-schemas.sql").write_text(SQL)
    if dotenv is not None:
        (tree / ".env").write_bytes(dotenv.encode())
    docker = tmp_path / "bin" / "docker"
    docker.parent.mkdir()
    docker.write_text(STAND_IN_DOCKER)
    docker.chmod(0o755)
    path = f"{docker.parent}{os.pathsep}{os.environ['PATH']}"
    return subprocess.run(
        ["bash", str(script)],
        env={"PATH": path, **environment},
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )


def recorded(tmp_path: Path, name: str) -> Path:
    """A file that the stand-in docker writes when the script calls it."""
    return tmp_path / "bin" / name


def with_ai_password(value: str) -> str:
    return PLAIN_DOTENV.replace(AI_PASSWORD, value)


def test_hands_the_names_to_psql_and_the_passwords_through_the_environment_only(tmp_path: Path) -> None:
    finished = run_script(tmp_path, PLAIN_DOTENV)

    assert finished.returncode == 0
    arguments = recorded(tmp_path, "arguments").read_text().splitlines()
    shown = "\n".join([*arguments, finished.stdout, finished.stderr])
    assert arguments[-4:] == ["-U", "made_up_admin", "-d", "made_up_db"]
    assert recorded(tmp_path, "backend-password").read_text() == BACKEND_PASSWORD
    assert recorded(tmp_path, "ai-password").read_text() == AI_PASSWORD
    assert recorded(tmp_path, "input").read_text() == SQL
    assert leaked_pieces(shown, BACKEND_PASSWORD) == []
    assert leaked_pieces(shown, AI_PASSWORD) == []


def test_a_line_that_is_a_command_is_ignored_and_never_run(tmp_path: Path) -> None:
    marker = tmp_path / "was-run"
    dotenv = f"touch {marker}\nNOT_READ=$(touch {marker})\n{PLAIN_DOTENV}\n"

    finished = run_script(tmp_path, dotenv)

    assert finished.returncode == 0
    assert not marker.exists()


def test_a_command_inside_a_setting_is_refused_and_never_run(tmp_path: Path) -> None:
    marker = tmp_path / "was-run"

    finished = run_script(tmp_path, with_ai_password(f"$(touch {marker})"))

    assert finished.returncode == 1
    assert not marker.exists()
    assert not recorded(tmp_path, "arguments").exists()


@pytest.mark.parametrize(
    "value",
    [
        pytest.param('"Rz5Kq8WnGt3Hy6Vb"', id="double quotes"),
        pytest.param("'Rz5Kq8WnGt3Hy6Vb'", id="single quotes"),
        pytest.param("Rz5Kq8Wn Gt3Hy6Vb", id="a space"),
        pytest.param("Rz5Kq8WnGt3Hy6Vb ", id="a space at the end"),
        pytest.param("Rz5Kq8WnGt3Hy6Vb # the ai-service's role", id="a comment after the value"),
        pytest.param("Rz5Kq8Wn$Gt3Hy6Vb", id="a dollar sign"),
        pytest.param("Rz5Kq8Wn\\Gt3Hy6Vb", id="a backslash"),
        pytest.param("Rz5Kq8Wn`Gt3Hy6Vb`", id="backquotes"),
        pytest.param("Rz5Kq8WnGt3Hy6Vb\r", id="a Windows line ending"),
    ],
)
def test_a_value_that_is_not_plain_is_refused_without_being_shown(tmp_path: Path, value: str) -> None:
    finished = run_script(tmp_path, with_ai_password(value))

    output = finished.stdout + finished.stderr
    # Looked for on a line of its own: a failing assertion then shows True or False, not the output.
    names_the_setting = "AI_DB_PASSWORD in .env is not a plain value" in finished.stderr
    assert finished.returncode == 1
    assert names_the_setting
    assert leaked_pieces(output, "Rz5Kq8Wn") == []
    assert leaked_pieces(output, "Gt3Hy6Vb") == []
    assert not recorded(tmp_path, "arguments").exists()


@pytest.mark.parametrize("missing", ["POSTGRES_DB", "POSTGRES_USER", "BACKEND_DB_PASSWORD", "AI_DB_PASSWORD"])
def test_a_setting_missing_from_the_file_is_not_taken_from_the_environment(tmp_path: Path, missing: str) -> None:
    dotenv = "\n".join(line for line in PLAIN_DOTENV.splitlines() if not line.startswith(f"{missing}="))

    finished = run_script(tmp_path, dotenv, **{missing: "Vn4Jw7Qs2Ek9"})

    assert finished.returncode == 1
    assert f"{missing} is missing or empty in .env" in finished.stderr
    assert not recorded(tmp_path, "arguments").exists()


def test_without_a_dotenv_file_nothing_is_run(tmp_path: Path) -> None:
    finished = run_script(tmp_path, None)

    assert finished.returncode == 1
    assert "Missing" in finished.stderr
    assert not recorded(tmp_path, "arguments").exists()
