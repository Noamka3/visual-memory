"""What a rejected configuration prints: the names of the settings and their rules, never a value.

A secret can be typed into the wrong variable, and a rule that looks at several settings is handed
all of them. Whatever is printed then must hold no part of any value. This is checked on the error
itself and on the output of the two commands that build the settings outside tests.
"""

import os
import subprocess
import sys
import traceback
from pathlib import Path

import pydantic
import pytest

from app.core.config import Settings
from tests.conftest import leaked_pieces

AI_SERVICE_DIR = Path(__file__).resolve().parents[2]
# Made up for these tests. Shaped like a generated secret, so that no part of it occurs by chance.
MADE_UP_SECRET = "Zq7Jx2LmPv9Rt4KcWb6NhYd3Sf8GuEa5Ti0OwXl1MnBr"
# A rule that compares two settings is handed all of them, the password included.
FAILED_RULE_ACROSS_SETTINGS = pytest.param(
    {"AI_DB_PASSWORD": MADE_UP_SECRET, "DB_READINESS_TIMEOUT_SECONDS": "2"}, id="a rule across settings fails"
)
# A variable that is not a secret holds one: the rejected input is the secret itself.
SECRET_IN_THE_WRONG_VARIABLE = [
    pytest.param({"AI_DB_PASSWORD": "placeholder", "DB_PORT": MADE_UP_SECRET}, id="a secret typed into DB_PORT"),
    pytest.param({"AI_DB_USER": MADE_UP_SECRET}, id="a secret typed into AI_DB_USER and no password"),
]
COMMANDS = [
    pytest.param(
        ["-m", "uvicorn", "app.main:create_app", "--factory", "--host", "127.0.0.1", "--port", "0"],
        id="the service",
    ),
    pytest.param(["-m", "alembic", "current"], id="the alembic command line"),
]
# What a child process needs in order to run at all; the tested settings are added to these.
INHERITED_VARIABLES = ("PATH", "HOME", "TMPDIR", "LANG", "SYSTEMROOT")


@pytest.mark.parametrize("environment", [FAILED_RULE_ACROSS_SETTINGS, *SECRET_IN_THE_WRONG_VARIABLE])
def test_the_error_holds_no_part_of_any_value(monkeypatch: pytest.MonkeyPatch, environment: dict[str, str]) -> None:
    for name, value in environment.items():
        monkeypatch.setenv(name, value)

    with pytest.raises(pydantic.ValidationError) as error:
        Settings()

    printed = "\n".join([str(error.value), repr(error.value), *traceback.format_exception(error.value)])
    assert leaked_pieces(printed, MADE_UP_SECRET) == []


# The rule across settings is left to the test above. pydantic shortens a long input to its two ends,
# and with the database address that these child processes are given the password is in the part
# left out, so that row could not fail here.
@pytest.mark.parametrize("command", COMMANDS)
@pytest.mark.parametrize("environment", SECRET_IN_THE_WRONG_VARIABLE)
def test_a_refused_start_prints_no_part_of_any_value(command: list[str], environment: dict[str, str]) -> None:
    inherited = {name: os.environ[name] for name in INHERITED_VARIABLES if name in os.environ}
    # Nothing listens on port 1: even a configuration accepted by mistake could reach no database.
    unreachable_database = {"DB_HOST": "127.0.0.1", "DB_PORT": "1"}

    finished = subprocess.run(
        [sys.executable, *command],
        cwd=AI_SERVICE_DIR,
        env=inherited | unreachable_database | environment,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )

    output = finished.stdout + finished.stderr
    # Looked for on a line of its own: a failing assertion then shows True or False, not the output.
    names_the_rejection = "validation error for Settings" in output
    assert finished.returncode == 1
    assert names_the_rejection
    assert leaked_pieces(output, MADE_UP_SECRET) == []
