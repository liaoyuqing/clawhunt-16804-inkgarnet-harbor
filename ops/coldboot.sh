#!/usr/bin/env bash
# Three fresh-volume cold starts on the internal (egress-free) compose network.
set -euo pipefail
export MSYS_NO_PATHCONV=1
export IG_JAR=ref
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT_WIN="$(cygpath -w "$ROOT" 2>/dev/null || printf '%s' "$ROOT")"
COMPOSE=(docker compose -f "$ROOT_WIN/environment/compose.yaml" -p inkgarnet)
mkdir -p "$ROOT/evidence/ac1"
IMAGES=("postgres:18" "mariadb:10.6" "nats:2.11-alpine" "inkgarnet/app:local" "inkgarnet/grader:local")

digest_line() {
  for img in "${IMAGES[@]}"; do docker image inspect "$img" --format '{{.Id}}'; done | sha256sum | awk '{print $1}'
}

JAR_SHA="$(python -c 'import hashlib,sys;print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$(cygpath -w "$ROOT/build/jars/ref/app.jar")")"
EXPECTED_SHA="$(python -c 'import json,sys;print(json.load(open(sys.argv[1]))["ref"]["sha256"])' "$(cygpath -w "$ROOT/build/jars/manifest.json")")"
if [ "$JAR_SHA" != "$EXPECTED_SHA" ]; then echo "COLD_BOOT_FAILED jar drift" >&2; exit 1; fi

RUNDIR=""
PREV_DIGEST=""
for run in 1 2 3; do
  s0="$(date +%s%3N)"
  started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  "${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
  "${COMPOSE[@]}" up -d --wait >/dev/null
  if ! "${COMPOSE[@]}" run --rm -T --no-deps --entrypoint python grader /checks/probe.py > "$ROOT/evidence/ac1/probe-$run.json"; then
    echo "COLD_BOOT_FAILED run=$run" >&2; cat "$ROOT/evidence/ac1/probe-$run.json" >&2 || true; exit 1
  fi
  ENDED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  s1="$(date +%s%3N)"
  WAIT_MS=$((s1 - s0))
  DIGEST="$(digest_line)"
  if [ -n "$PREV_DIGEST" ] && [ "$DIGEST" != "$PREV_DIGEST" ]; then echo "COLD_BOOT_FAILED digest drift" >&2; exit 1; fi
  PREV_DIGEST="$DIGEST"
  RUNDIR="${RUNDIR}${RUNDIR:+,}{\"run\":$run,\"started_at\":\"$started\",\"ended_at\":\"$ENDED\",\"wait_ms\":$WAIT_MS,\"image_digest\":\"$DIGEST\"}"
  echo "cold-start run $run ok digest=$DIGEST"
done

cat > "$ROOT/evidence/ac1/boot.json" <<EOF
{
  "generated_at": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "runs": [$RUNDIR],
  "run_count": 3,
  "network": "internal",
  "image_digest": "$PREV_DIGEST",
  "digest_stable": true,
  "jar_sha256": "$JAR_SHA",
  "jar_matches_manifest": true,
  "result": "ENV_READY runs=3 net=off digest=stable"
}
EOF
echo "ENV_READY runs=3 net=off digest=stable"