"""Unit test (no Docker, not marked integration): what the tests' throwaway database reports when it cannot start.

No container is started: the library's own start is replaced by one that fails the way a database
that never becomes ready does.
"""

import traceback

import pytest
from testcontainers.community.postgres import PostgresContainer

from tests.integration.conftest import started_database

# In the form of the library's own error, which quotes its readiness command. The password is made up.
LIBRARY_ERROR = "Command: sh -c PGPASSWORD='made-up-admin-password' psql --username test_admin"


def test_a_database_that_cannot_be_started_is_reported_without_the_librarys_text(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def start_that_times_out(container: PostgresContainer) -> None:
        raise TimeoutError(LIBRARY_ERROR)

    monkeypatch.setattr(PostgresContainer, "start", start_that_times_out)

    with pytest.raises(RuntimeError) as error, started_database():
        pytest.fail("the block must not run without a database")

    # Looked for on a line of its own: a failing assertion then shows True, not the text.
    quotes_the_library = "PGPASSWORD" in "".join(traceback.format_exception(error.value))
    assert str(error.value) == "The test database container could not be started."
    assert not quotes_the_library
