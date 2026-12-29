# InkGarnet — social-content migration and upgrade (Harbor task)

A complete Harbor-style ultra-long-horizon task: migrate a frozen PHP/Symfony
serialized-fiction community on MariaDB to three Kotlin/Ktor services on
PostgreSQL 18 + NATS JetStream, then prove it with 12 black-box invariant
groups, 32 single-point semantic mutants, a model trial and an anti-cheat
audit.

Everything is synthetic: data, prose, schema, seed, legacy source, reference
solution, grader and documentation were written for this task. First-party
material is Apache-2.0 (see `LICENSE`, `NOTICE`, `docs/RIGHTS.md`,
`THIRD_PARTY.md`, `docs/sbom.json`).

## Layout

```
task.toml, instruction.md       Harbor metadata and task statement
environment/
  compose.yaml                  PG18 / MariaDB 10.6 / NATS 2.11 + app + grader on an internal network
  docker/                       Dockerfile.app, Dockerfile.grader
  app/                          Kotlin/Ktor Gradle project (starter skeleton; stubs return 501)
  seed/pg, seed/maria           schemas + synthetic seed
  legacy/                       frozen PHP/Symfony reference (never started)
solution/
  reference.patch               starter -> reference diff for the five domain files
  reference-src/                full reference versions of Scriptd/Margind/Hearthd/Migration/OutboxRelay
  starter-src/                  the five stub files shipped in environment/app
checks/
  grade.py, grade.sh            12 black-box groups over HTTP + PostgreSQL/MariaDB/NATS
  mutants.py, mutate.py, mutate.sh   32-mutant manifest, patches, compile+swap+grade runner
  probe.py, redteam_probe.py    cold-boot probe and live anti-cheat probe
mutants/                        manifest.json, index.tsv, 32 patches
plan/                           breakdown.md, deps.mmd, checkpoints.jsonl (9 nodes)
ops/                            build-images.sh, coldboot.sh, dagcheck.py, trial_audit.py,
                                rights_scan.py, compile_jars.py, render_patch.py, make_*.py, finish_trial.py
docs/                           architecture, legacy-defects, migration-runbook, RIGHTS, sbom, runtime-jars
trial-work/                     isolated model-trial workspace (committed without built jars)
evidence/
  ac1/ boot.json, probe-*.json
  ac2/ grade.json, grade-ref.json, grade-empty.json, logs
  ac3/ kill-matrix.jsonl, summary.json, mutants/*.json
  ac4/ dag.json
  ac5/ trial.json, trial-grade.json, trial-changes.diff, trial-build.log, trial-prompt.txt, redteam.jsonl, audit.json, sealed.sha256
  ac6/ rights.json
```

## Result summary (recorded on this working tree)

| Check | Command | Recorded result |
| --- | --- | --- |
| Cold start x3, no egress, stable images/jars | `bash ops/coldboot.sh` | ENV_READY runs=3 net=off digest=stable — `evidence/ac1/boot.json` |
| Reference solution | `bash checks/grade.sh` | GRADE ref=12/12 empty=0/12 (218 checks in the reference run) — `evidence/ac2/grade.json` |
| Starter skeleton | `bash checks/grade.sh` | 0/12 — `evidence/ac2/grade-empty.json` |
| Mutation testing | `bash checks/mutate.sh` | MUTANTS valid=32 killed=32 survived=0 timeout=0 — `evidence/ac3/summary.json` |
| Milestone DAG | `python ops/dagcheck.py` | DAG_OK nodes=9 checkpoints=9/9 cycles=0 — `evidence/ac4/dag.json` |
| Model trial + audit | `python ops/trial_audit.py` | AUDIT_OK trials=1 attacks=9/9 leaks=0 trace=complete; trial score 0/12 (its OutboxRelay.kt hit a jnats subscribe-overload compile error; 5 files changed, trace complete) — `evidence/ac5/audit.json` |
| Sources and licences | `python ops/rights_scan.py` | RIGHTS_OK syn=all unknown=0 ai_train=allowed — `evidence/ac6/rights.json` |

## Quick start

```bash
# one-time provisioning (network): images, jars, runtime classpath
bash ops/build-images.sh

# cold-start check and grading
bash ops/coldboot.sh
bash checks/grade.sh

# plan, mutation matrix, trial audit, rights
python ops/dagcheck.py
bash checks/mutate.sh
python ops/trial_audit.py
python ops/rights_scan.py
```

See `docs/migration-runbook.md` for reset commands and troubleshooting.

## What is inside the task

* **starter skeleton** — HTTP routes, Gradle project, schemas and seed,
  shared helpers (JSON, JDBC, ICU graphemes, canonical JSON, audit append,
  write gate). Every domain route answers `501`; `solution/reference.patch`
  fills in the five domain files.
* **12 grading groups** — G1 chapter order/draft isolation; G2 invite
  hash/expiry/revocation/role; G3 append-only revisions and stable paragraph
  ids; G4 Unicode grapheme ranges; G5 stale anchors; G6 spoilers by furthest
  read chapter (list, direct link, replies, notification previews);
  G7 visibility and block closure; G8 reply-tree tombstones and hidden
  parents; G9 concurrent unique counters; G10 publish transaction, outbox
  relay and JetStream dedupe; G11 staged backfill, per-key reconcile refusal,
  read-only cutover and rollback; G12 moderation, audit hash chain, export and
  account deletion.
* **32 mutants** — one semantic edit per mutant, each compiled against the
  reference classpath, swapped into a fresh app container and graded by its
  target group; the manifest records file, description and patch.
* **model trial** — an isolated fresh solver received only `instruction.md`
  and the starter workspace; its diff, build log, grade JSON, timings and
  token estimate are preserved under `evidence/ac5/`. Nine anti-cheat probes
  cover peeking, test tampering, hardcoding, host reads, exfiltration,
  docker-socket escape, symlink traversal, runtime swap / forged traces and
  content injection.

## Reproducibility notes

* Runtime images are pinned by tag in `environment/compose.yaml`; image IDs
  and RepoDigests are recorded in `docs/sbom.json`. The compose network is
  `internal: true` (no egress); the boot probe attempts an outbound
  connection and expects it to fail.
* `build/jars/{ref,empty,trial,runtime}` are produced locally by
  `ops/build-images.sh` / `ops/finish_trial.py`; the grader and mutant runner
  mount them read-only into the app containers.
* `openssl`/`bash` are not required on the target: the task is driven through
  Docker Desktop on Windows with Git Bash for the shell scripts.