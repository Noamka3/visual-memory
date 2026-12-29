"""The service can never show a simulated result: it has no way to reach a simulated model."""

import ast
from pathlib import Path

import pytest

from app.core.config import Settings
from app.indexing.analysis_step import AnalysisStep
from app.main import create_app

APP_DIR = Path(__file__).resolve().parents[1] / "app"


def imported_modules(source: str) -> set[str]:
    modules = set()
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.Import):
            modules.update(name.name for name in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module is not None:
            modules.add(node.module)
    return modules


def test_the_service_imports_nothing_from_the_tests() -> None:
    files = list(APP_DIR.rglob("*.py"))
    assert len(files) > 30, "the directory of the service was not found"

    offenders = [
        file.name for file in files for module in imported_modules(file.read_text()) if module.split(".")[0] == "tests"
    ]

    assert offenders == []


def test_the_service_makes_no_simulated_model() -> None:
    offenders = [file.name for file in APP_DIR.rglob("*.py") if "is_simulated=True" in file.read_text()]

    assert offenders == []


def test_the_service_never_allows_simulated_models() -> None:
    """AnalysisStep refuses them unless it is told otherwise (tests/indexing/test_analysis_step.py)."""
    offenders = [
        file.name
        for file in APP_DIR.rglob("*.py")
        if "allow_simulated_models=True" in file.read_text().replace(" ", "")
    ]

    assert offenders == []


def test_the_real_service_has_no_model(settings: Settings, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    given: list[dict[str, object]] = []
    original = AnalysisStep.__init__

    def remember(step: AnalysisStep, kinds: object, **arguments: object) -> None:
        given.append(arguments)
        original(step, kinds, **arguments)

    monkeypatch.setattr(AnalysisStep, "__init__", remember)
    monkeypatch.setattr("app.main.find_required_program", lambda name: name)
    create_app(settings.model_copy(update={"worker_enabled": True, "evidence_dir": tmp_path}))

    assert [arguments["stages"] for arguments in given] == [[]]
