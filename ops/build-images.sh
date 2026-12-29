#!/usr/bin/env bash
# One-time provisioning: build local images and both jars. Needs network (images, Maven, pip).
set -euo pipefail
export MSYS_NO_PATHCONV=1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT_WIN="$(cygpath -w "$ROOT" 2>/dev/null || printf '%s' "$ROOT")"
cd "$ROOT"
docker build -t inkgarnet/app:local -f environment/docker/Dockerfile.app environment/docker
docker build -t inkgarnet/grader:local -f environment/docker/Dockerfile.grader environment/docker
python ops/compile_jars.py
echo "IMAGES_READY"
