"""The scan that CI runs on reports and logs before it uploads them (.github/scripts/check-no-credentials.sh).

The script runs on made-up files. It must report every credential-like line by file name and count
only, never by its text, and must leave masked values alone.
"""

import os
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[3] / ".github" / "scripts" / "check-no-credentials.sh"
# Every value is made up. One line for each pattern of the script.
CREDENTIAL_LIKE = [
    pytest.param("password=Tk3Wq8Zr5Lm2", id="a key and its value"),
    pytest.param('api_key: "Tk3Wq8Zr5Lm2Xv9"', id="a quoted key and value"),
    pytest.param("postgresql://made_up_user:Tk3Wq8Zr5Lm2@db.example:5432/made_up", id="a password in a URL"),
    pytest.param("postgresql://made_up_user:**Tk3Wq8@db.example:5432/made_up", id="a password that starts with asterisks"),
    pytest.param("-----BEGIN OPENSSH PRIVATE KEY-----", id="a private key"),
    pytest.param("ghp_" + "A" * 36, id="a GitHub token"),
    pytest.param("github_pat_" + "B" * 22, id="a fine-grained GitHub token"),
    pytest.param("PGPASSWORD=", id="the psql password variable"),
]
HARMLESS = [
    pytest.param("password=***", id="a masked value"),
    pytest.param("password: [REDACTED]", id="a redacted value"),
    pytest.param("secret=${DB_SECRET}", id="a placeholder"),
    pytest.param("Engine(postgresql+psycopg://made_up_user:***@127.0.0.1:1/made_up)", id="a URL with a masked password"),
    pytest.param("http://127.0.0.1:8000/health/ready", id="a URL without credentials"),
    pytest.param("('Tk3Wq8Zr5Lm2', 'Xv9Tb4Kc7Nh3')", id="plain strings"),
]


def scan(folder: Path, *paths: str) -> subprocess.CompletedProcess[str]:
    """Runs the script in the folder, on paths relative to it."""
    return subprocess.run(
        ["bash", str(SCRIPT), *paths], cwd=folder, capture_output=True, text=True, timeout=30, check=False
    )


@pytest.mark.parametrize("line", CREDENTIAL_LIKE)
def test_reports_a_credential_like_line_by_file_and_count_only(tmp_path: Path, line: str) -> None:
    (tmp_path / "report.txt").write_text(f"first line\n{line}\nlast line\n")

    finished = scan(tmp_path, "report.txt")

    # Looked for on a line of its own: a failing assertion then shows True or False, not the output.
    shows_the_line = line in finished.stdout + finished.stderr
    assert finished.returncode == 1
    assert "report.txt (1 matching line(s))" in finished.stderr
    assert not shows_the_line


@pytest.mark.parametrize("line", HARMLESS)
def test_passes_a_line_that_holds_no_credential(tmp_path: Path, line: str) -> None:
    (tmp_path / "report.txt").write_text(f"{line}\n")

    finished = scan(tmp_path, "report.txt")

    assert finished.returncode == 0
    assert finished.stdout == "No credential-like content found in: report.txt\n"


def test_searches_folders_and_names_only_the_files_that_match(tmp_path: Path) -> None:
    (tmp_path / "reports" / "nested").mkdir(parents=True)
    (tmp_path / "reports" / "clean.txt").write_text("nothing here\n")
    (tmp_path / "reports" / "nested" / "leaky.log").write_text("password=Tk3Wq8Zr5Lm2\nPGPASSWORD=\nharmless\n")

    finished = scan(tmp_path, "reports", "no-such-folder")

    assert finished.returncode == 1
    assert "reports/nested/leaky.log (2 matching line(s))" in finished.stderr
    assert "clean.txt" not in finished.stderr


def test_paths_that_do_not_exist_are_nothing_to_check(tmp_path: Path) -> None:
    finished = scan(tmp_path, "no-such-folder")

    assert (finished.returncode, finished.stdout) == (0, "No files to check.\n")


def test_called_without_a_path_is_a_usage_error(tmp_path: Path) -> None:
    assert scan(tmp_path).returncode == 2


@pytest.mark.skipif(os.geteuid() == 0, reason="root can read every file, so the scan cannot fail to read one")
def test_a_file_that_cannot_be_read_is_an_error_not_a_clean_result(tmp_path: Path) -> None:
    unreadable = tmp_path / "unreadable.txt"
    unreadable.write_text("password=Tk3Wq8Zr5Lm2\n")
    unreadable.chmod(0o000)

    finished = scan(tmp_path, "unreadable.txt")

    assert finished.returncode == 2
    assert "Credential scan failed" in finished.stderr
