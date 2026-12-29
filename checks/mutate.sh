#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
python checks/mutants.py --validate
python checks/mutate.py "$@"
