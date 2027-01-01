#!/usr/bin/env bash
# Builds the image in which the ai-service decodes videos (docs/ARCHITECTURE.md, section 6.7).
# Usage (from anywhere): infra/scripts/build-decoder.sh
#
# Run it once a month. It takes the newest packages of Debian, so that security fixes of ffmpeg arrive. Then
# start the ai-service again: it keeps the image with which it was started.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

# Without the cache, because it would keep the packages of the last time.
docker build --no-cache --pull --tag visual-memory-decoder:1 "$ROOT/infra/decoder"
