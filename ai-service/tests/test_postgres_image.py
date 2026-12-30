"""One PostgreSQL image everywhere, and always PostgreSQL 17.

Dependabot can only change the image of docker-compose.yml. This test then fails, so that nobody merges such
a change before the tests run with the new image too. Another major version of PostgreSQL cannot read the
existing data directory: it needs a migration of the data, planned on its own.
"""

import re
from pathlib import Path

REPOSITORY = Path(__file__).resolve().parents[2]
PLACES = (
    "infra/docker-compose.yml",
    "ai-service/tests/integration/conftest.py",
    "backend/src/test/java/dev/visualmemory/support/TestcontainersConfiguration.java",
)
IMAGE = re.compile(r"pgvector/pgvector:[\w.@:-]+")


def images_in(place: str) -> list[str]:
    return IMAGE.findall((REPOSITORY / place).read_text(encoding="utf-8"))


def test_development_and_all_tests_use_the_same_image() -> None:
    images = {place: images_in(place) for place in PLACES}

    assert all(len(found) == 1 for found in images.values()), images
    assert len({found[0] for found in images.values()}) == 1, images


def test_the_image_is_fixed_to_postgresql_17() -> None:
    for place in PLACES:
        for image in images_in(place):
            assert re.fullmatch(r"pgvector/pgvector:\d+\.\d+\.\d+-pg17", image), (place, image)
