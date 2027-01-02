#!/usr/bin/env bash
# Installs ffmpeg and ffprobe on a computer of GitHub. The tests make their own videos with them.
#
# Ubuntu's package servers are sometimes so slow that one download lasts longer than the whole job may.
# So a download has a time limit, and is tried again. What has already arrived is kept.
set -euo pipefail

readonly MAX_ATTEMPTS=3
readonly MAX_SECONDS_FOR_LISTS=60
readonly MAX_SECONDS_FOR_PACKAGES=120

download() {
  sudo timeout "$MAX_SECONDS_FOR_LISTS" apt-get update -qq &&
    sudo timeout "$MAX_SECONDS_FOR_PACKAGES" apt-get install -y -qq --no-install-recommends --download-only ffmpeg
}

attempt=1
until download; do
  if [[ "$attempt" -eq "$MAX_ATTEMPTS" ]]; then
    echo "ffmpeg could not be downloaded in $MAX_ATTEMPTS attempts" >&2
    exit 1
  fi
  echo "Attempt $attempt to download ffmpeg failed or took too long, trying again" >&2
  attempt=$((attempt + 1))
done

# Without a time limit: an installation must not be ended in the middle. It needs no network any more.
sudo apt-get install -y -qq --no-install-recommends --no-download ffmpeg
