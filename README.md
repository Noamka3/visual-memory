# Visual Memory

A multimodal video search engine: agentic RAG over video content and a custom-trained neural network for video moment retrieval. Architecture and decisions: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

| Folder | Contents |
|--------|----------|
| `backend/` | Java 21, Spring Boot (Maven Wrapper) |
| `ai-service/` | Python 3.11, FastAPI (uv) |
| `frontend/` | TypeScript, React, Vite (npm) |
| `infra/` | Docker Compose for local PostgreSQL + pgvector |
| `docs/` | Technical documentation |

## Running the tests locally

Requirements: Docker (running), Java 21, Node.js 26, [uv](https://docs.astral.sh/uv/), `ffmpeg` with `ffprobe` (`brew install ffmpeg`), and the image in which videos are decoded (`infra/scripts/build-decoder.sh`). No secrets and no development database are needed: every suite starts its own throwaway database. Details are in [docs/TESTING.md](docs/TESTING.md).

These are the same commands the CI jobs run:

```bash
# backend job: tests once + executable jar
(cd backend && ./mvnw --batch-mode verify)

# ai-service job: unit + integration (E2E excluded)
(cd ai-service && uv sync --locked && uv run --locked ruff check . && uv run --locked ruff format --check . \
  && uv run --locked pytest -m "not e2e")

# frontend job
(cd frontend && npm ci && npm run typecheck && npm run lint && npm test && npm run build)

# e2e job: needs the jar from the backend step above
(cd ai-service && uv run --locked playwright install --only-shell chromium && uv run --locked pytest -m e2e)
```

## Continuous integration

[.github/workflows/ci.yml](.github/workflows/ci.yml) runs on every pull request and on pushes to `main`. It uses one workflow with five jobs on `ubuntu-24.04`:

```
backend ──────┐
              ├──► e2e
ai-service ───┘

decoder
frontend
```

| Job | What it does |
|-----|--------------|
| `backend` | Temurin Java 21, Maven cache. `./mvnw verify` runs the tests once and builds the executable jar, which is uploaded as the `backend-jar` artifact (with its SHA-256 as a job output). |
| `ai-service` | uv 0.13.16; Python from `ai-service/.python-version`. Installs ffmpeg and builds the decoder's image. `uv sync --locked`, Ruff (lint and formatting), then unit and integration tests. E2E tests are excluded. |
| `decoder` | Builds the decoder's image, and runs the tests of the pictures and the sound once more, in containers. |
| `frontend` | Node.js from `frontend/.nvmrc`. `npm ci`, then type check, lint, tests and build. |
| `e2e` | Runs after both jobs. Downloads `backend-jar` from the same run and verifies its SHA-256 against the backend job's output. Then runs `pytest -m e2e`: the backend jar, the ai-service and an isolated database, including a database that hangs mid-query, and the frontend in a headless Chromium. |

- **Versions:**
  - Java comes from `backend/pom.xml`.
  - Python comes from `ai-service/.python-version`; uv installs it.
  - The project does not declare a uv version. The workflow pins the uv that created `uv.lock` (`UV_VERSION`); update it there when upgrading uv.
- **Security:**
  - `contents: read` permission only.
  - No secrets.
  - Checkout without persisted credentials.
  - Every action pinned to a full commit SHA, with its version in a comment.
  - Dependabot proposes updates once a month (`.github/dependabot.yml`); nothing is merged automatically. See [TESTING.md](docs/TESTING.md#updates-of-dependencies).
- **Limits:** a timeout per job (20/20/20/10/20 min). Superseded pull request runs are cancelled; runs on `main` always complete.
- **Artifacts:**
  - `backend-jar` is always uploaded.
  - Test reports and E2E service logs are uploaded only when a job fails, and kept for 7 days.
  - Before any report or log is uploaded, `.github/scripts/check-no-credentials.sh` scans it. If it finds credential-like content, nothing is uploaded. The scan prints only file names and counts.
  - The tests themselves never write their random database passwords to reports, and E2E service logs are redacted when each process stops.
