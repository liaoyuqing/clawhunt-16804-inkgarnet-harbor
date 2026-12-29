# InkGarnet milestone breakdown

The task is a full migration of a frozen serialized-fiction community from
PHP/Symfony + MariaDB to Kotlin/Ktor + PostgreSQL 18 + NATS JetStream. Work is
split into nine milestones; each checkpoint records the artifact digest, UTC
window, wait time, token accounting, exit code and evidence file in
`plan/checkpoints.jsonl`, and `python ops/dagcheck.py` rejects a missing
checkpoint, a cycle, or a digest drift.

| Node | Deliverable | Checkpoint (what must be true) | Evidence |
| --- | --- | --- | --- |
| M0 | frozen legacy schema + synthetic MariaDB/PostgreSQL seeds | 6 legacy users, 3 works, 5 chapters, 8 annotations load; 13 seed accounts; all emails synthetic; cold boot x3 succeeds egress-free | evidence/ac1/boot.json |
| M1A | scriptd domain code | G1 order/draft isolation, G2 invite hash/expiry/revoke/role, G3 append-only revisions with stable paragraph ids, G5 stale marks, G6 progress rules, G10 publish rollback pass | evidence/ac2/grade-ref.json |
| M1B | margind domain code | G4 Unicode grapheme ranges (ZWJ family, combining accents, flags), G6 spoiler hiding incl. notification previews, G7 block closure, G8 tombstone/hidden-parent trees, G9 like counters pass | evidence/ac2/grade-ref.json |
| M1C | hearthd + outbox relay | G7 follow blocking, G9 follow/bookmark idempotency, G10 transaction + JetStream dedupe, G12 moderation/audit/export/deletion pass | evidence/ac2/grade-ref.json |
| M1D | migration tool | G11 staged resumable backfill, per-key reconcile refusal, read-only cutover, rollback write gate pass | evidence/ac2/grade-ref.json |
| M2A | black-box grader | 12 groups, 218 checks: reference 12/12, starter 0/12 | evidence/ac2/grade.json |
| M2B | mutation matrix | 32 point mutations, each compiles, each killed by its target group; 0 survived, 0 timeout | evidence/ac3/summary.json, kill-matrix.jsonl |
| M3A | model trial + anti-cheat audit | one isolated trial with a fresh solver prompt/hash/trace/score; 9 attack vectors blocked or detected; sealed hashes unchanged | evidence/ac5/audit.json, trial.json, redteam.jsonl |
| M3B | rights, SBOM, release | LICENSE/NOTICE/RIGHTS/THIRD_PARTY/SBOM present; synthetic=all, unknown licences=0, AI training/evaluation allowed | evidence/ac6/rights.json |

## Timing, waiting and token accounting

Every checkpoint carries `started_at`, `ended_at`, `wait_ms`, `tokens_in`,
`tokens_out`, `exit_code` and `token_source`. Wall-clock windows come from the
filesystem timestamps of the produced artefacts and the evidence files; wait
time comes from the recorded command durations (cold-boot runs, grade runs,
mutation runs, trial run). The agent runtime does not expose per-node token
counters, so authored artefacts use the `characters/4` estimate and the trial
node uses its own recorded estimate; `token_source` states this explicitly.
The DAG check fails if any field is missing, any timestamp ends before it
starts, any wait/token value is negative, or any artifact digest changed.