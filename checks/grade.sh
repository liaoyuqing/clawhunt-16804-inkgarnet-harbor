#!/usr/bin/env bash
# Grade the stack. With no args: reference then starter, writing evidence/ac2/grade.json.
# With args (e.g. --group G6): one run against whatever jar is mounted.
set -uo pipefail
export MSYS_NO_PATHCONV=1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT_WIN="$(cygpath -w "$ROOT" 2>/dev/null || printf '%s' "$ROOT")"
COMPOSE=(docker compose -f "$ROOT_WIN/environment/compose.yaml" -p inkgarnet)
mkdir -p "$ROOT/evidence/ac2"
if [ "$#" -gt 0 ]; then
  "${COMPOSE[@]}" exec -T grader python /checks/grade.py --label "${IG_LABEL:-ref}" "$@"
  exit $?
fi
IG_JAR=ref "${COMPOSE[@]}" up -d --wait >/dev/null 2>&1 || true
IG_JAR=ref "${COMPOSE[@]}" up -d --wait scriptd margind hearthd >/dev/null 2>&1 || true
"${COMPOSE[@]}" exec -T grader python /checks/grade.py --label ref --out /evidence/ac2/grade-ref.json > "$ROOT/evidence/ac2/grade-ref.log" 2>&1 || true
IG_JAR=empty "${COMPOSE[@]}" up -d --wait --force-recreate scriptd margind hearthd >/dev/null 2>&1 || true
"${COMPOSE[@]}" exec -T grader python /checks/grade.py --label empty --out /evidence/ac2/grade-empty.json > "$ROOT/evidence/ac2/grade-empty.log" 2>&1 || true
IG_JAR=ref "${COMPOSE[@]}" up -d --wait --force-recreate scriptd margind hearthd >/dev/null 2>&1 || true
python "$(cygpath -w "$ROOT/checks/combine_grade.py")" "$ROOT_WIN"
RC=$?
cat "$ROOT/evidence/ac2/grade-ref.log"
cat "$ROOT/evidence/ac2/grade-empty.log"
exit $RC
