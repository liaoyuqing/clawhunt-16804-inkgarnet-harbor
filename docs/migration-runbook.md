# Runbook

## Build images (network needed once)

```bash
bash ops/build-images.sh
```

This pulls the pinned infrastructure images, builds `inkgarnet/app:local` and
`inkgarnet/grader:local`, starts the `ig-builder` Gradle container, compiles
the starter and reference jars into `build/jars/{empty,ref}/app.jar` and copies
the runtime classpath into `build/jars/runtime`.

## Cold start

```bash
bash ops/coldboot.sh        # three fresh-volume starts on the internal network
```

## Grading

```bash
bash checks/grade.sh                     # reference vs starter, writes evidence/ac2/grade.json
bash checks/grade.sh --group G6          # one group against the running jar
```

The grader resets PostgreSQL, MariaDB and the NATS stream before every group,
then drives the services only over HTTP/PostgreSQL/MariaDB/NATS. It runs
inside the `grader` container on the internal compose network.

## Mutants

```bash
bash checks/mutate.sh                    # 32 mutants, compile + swap jar + target group
```

`checks/mutate.py` rewrites one reference source file at a time inside the
builder container, runs `gradle jar`, copies the jar to
`build/jars/<id>/app.jar`, recreates the three app containers with
`IG_JAR=<id>` and runs the mutant's target group. Rows are appended to
`evidence/ac3/kill-matrix.jsonl`.

## Migration operations (inside the stack)

```bash
# admin routes (moderator 9100) or CLI:
java -cp /app/app.jar:/app/runtime/* inkgarnet.MainKt migrate backfill --max-rows 2
java -cp /app/app.jar:/app/runtime/* inkgarnet.MainKt migrate reconcile
java -cp /app/app.jar:/app/runtime/* inkgarnet.MainKt migrate cutover
java -cp /app/app.jar:/app/runtime/* inkgarnet.MainKt migrate rollback
```

`backfill` is staged users → works → chapters → annotations and resumes from
`migration_checkpoint`. `reconcile` hashes every legacy key on both sides and
refuses on any mismatch; `cutover` additionally sets MariaDB `read_only=ON`.
`rollback` reopens the legacy store and the shared write gate turns every
write request on the new stack into `503 rolled_back`.

## Evidence scripts

```bash
python ops/dagcheck.py
python ops/trial_audit.py
python ops/rights_scan.py
```
