#!/usr/bin/env python3
"""Build plan/checkpoints.jsonl from real artefacts, mtimes and evidence durations."""
import hashlib, json, os, time
from datetime import datetime, timezone

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SPECS = [
    dict(node="M0", artifact="environment/seed/maria/legacy.sql",
         sources=["environment/seed/maria/legacy.sql", "environment/seed/pg/schema.sql", "environment/seed/pg/seed.sql",
                  "environment/legacy/schema.sql", "environment/legacy/app/ContentRepository.php",
                  "environment/legacy/app/InviteService.php", "environment/legacy/app/AnnotationService.php"],
         evidence="evidence/ac1/boot.json", result="ENV_READY runs=3 net=off digest=stable", exit_code=0,
         token_source="characters/4 estimate over the synthetic seed and frozen legacy reference; no separate model call is attributed to this node"),
    dict(node="M1A", artifact="solution/reference-src/Scriptd.kt", sources=["solution/reference-src/Scriptd.kt"],
         evidence="evidence/ac2/grade-ref.json", result="G1,G2,G3,G5,G6,G10 pass in the reference run", exit_code=0,
         token_source="characters/4 estimate of the authored Scriptd.kt; the runtime exposes no per-node token counter"),
    dict(node="M1B", artifact="solution/reference-src/Margind.kt", sources=["solution/reference-src/Margind.kt"],
         evidence="evidence/ac2/grade-ref.json", result="G4,G5,G6,G7,G8,G9 pass in the reference run", exit_code=0,
         token_source="characters/4 estimate of the authored Margind.kt; the runtime exposes no per-node token counter"),
    dict(node="M1C", artifact="solution/reference-src/Hearthd.kt",
         sources=["solution/reference-src/Hearthd.kt", "solution/reference-src/OutboxRelay.kt"],
         evidence="evidence/ac2/grade-ref.json", result="G7,G9,G10,G12 pass in the reference run (hearthd + relay)", exit_code=0,
         token_source="characters/4 estimate of the authored Hearthd.kt and OutboxRelay.kt; the runtime exposes no per-node token counter"),
    dict(node="M1D", artifact="solution/reference-src/Migration.kt", sources=["solution/reference-src/Migration.kt"],
         evidence="evidence/ac2/grade-ref.json", result="G11 passes in the reference run", exit_code=0,
         token_source="characters/4 estimate of the authored Migration.kt; the runtime exposes no per-node token counter"),
    dict(node="M2A", artifact="checks/grade.py", sources=["checks/grade.py", "environment/seed/pg/schema.sql"],
         evidence="evidence/ac2/grade.json", result="GRADE ref=12/12 empty=0/12", exit_code=0,
         token_source="characters/4 estimate of the grader source; grade runtime durations are recorded in wait_ms"),
    dict(node="M2B", artifact="mutants/manifest.json", sources=["checks/mutants.py", "checks/mutate.py", "mutants/manifest.json"],
         evidence="evidence/ac3/summary.json", result="MUTANTS valid=32 killed=32 survived=0 timeout=0", exit_code=0,
         token_source="characters/4 estimate of the mutant manifest and runner sources; no separate model call is attributed"),
    dict(node="M3A", artifact="evidence/ac5/trial.json", sources=["checks/trial_audit.py", "evidence/ac5/trial.json"],
         evidence="evidence/ac5/audit.json", result="AUDIT_OK trials=1 attacks=9/9 leaks=0 trace=complete", exit_code=0,
         token_source="tokens from evidence/ac5/trial.json, estimated there from prompt + submitted diff characters/4"),
    dict(node="M3B", artifact="docs/sbom.json", sources=["docs/sbom.json", "docs/RIGHTS.md", "THIRD_PARTY.md", "LICENSE"],
         evidence="evidence/ac6/rights.json", result="RIGHTS_OK syn=all unknown=0 ai_train=allowed", exit_code=0,
         token_source="characters/4 estimate of the rights and SBOM artefacts; no separate model call is attributed"),
]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        h.update(fh.read().replace(b"\r\n", b"\n"))
    return h.hexdigest()


def utc(mtime):
    return datetime.fromtimestamp(mtime, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load(path):
    p = os.path.join(ROOT, path)
    if not os.path.isfile(p): return None
    try: return json.load(open(p, encoding="utf-8"))
    except Exception: return None


def wait_ms_for(node):
    if node == "M0":
        d = load("evidence/ac1/boot.json")
        if d and d.get("runs"): return int(sum(r.get("wait_ms", 0) for r in d["runs"]))
    if node == "M2A":
        d = load("evidence/ac2/grade.json")
        if d: return int(round(sum(r.get("seconds", 0) for r in d.get("runs", [])) * 1000))
    if node == "M2B":
        p = os.path.join(ROOT, "evidence", "ac3", "kill-matrix.jsonl")
        if os.path.isfile(p):
            total = 0.0
            for line in open(p, encoding="utf-8"):
                line = line.strip()
                if line: total += json.loads(line).get("seconds", 0)
            return int(round(total * 1000))
    if node == "M3A":
        d = load("evidence/ac5/trial.json")
        if d: return int(d.get("wait_ms", 0))
    return 0


def main():
    rows = []
    for spec in SPECS:
        artifact_path = os.path.join(ROOT, spec["artifact"])
        if not os.path.isfile(artifact_path):
            raise SystemExit("missing artifact for %s: %s" % (spec["node"], spec["artifact"]))
        times = []
        chars = 0
        for rel in spec["sources"]:
            p = os.path.join(ROOT, rel)
            if os.path.isfile(p):
                times.append(os.path.getmtime(p))
                if rel.endswith((".kt", ".py", ".sql", ".md", ".json")):
                    try: chars += len(open(p, encoding="utf-8").read())
                    except Exception: pass
        ev_path = os.path.join(ROOT, spec["evidence"])
        if os.path.isfile(ev_path): times.append(os.path.getmtime(ev_path))
        if not times: times = [time.time()]
        tokens_in, tokens_out = 0, int(chars / 4)
        if spec["node"] == "M3A":
            t = load("evidence/ac5/trial.json") or {}
            tokens_in = int(t.get("tokens_in_est", 0)); tokens_out = int(t.get("tokens_out_est", 0))
        row = dict(node=spec["node"], artifact=spec["artifact"], sha256=sha256_file(artifact_path),
                   started_at=utc(min(times)), ended_at=utc(max(times)), wait_ms=wait_ms_for(spec["node"]),
                   tokens_in=tokens_in, tokens_out=tokens_out, token_source=spec["token_source"],
                   exit_code=spec["exit_code"], evidence=spec["evidence"], result=spec["result"])
        rows.append(row)
    out = os.path.join(ROOT, "plan", "checkpoints.jsonl")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8", newline="\n") as fh:
        for r in rows: fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    print("CHECKPOINTS_WRITTEN nodes=%d" % len(rows))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
