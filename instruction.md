# InkGarnet: migrate a serialized-fiction community to a transactional service stack

InkGarnet is a fictional serialized-fiction and co-reading community. Its legacy
PHP/Symfony application on MariaDB is frozen under `environment/legacy/`.
Your job is to finish the migration to three Kotlin/Ktor services on PostgreSQL
18 with a NATS JetStream outbox, and to make the legacy backfill/cutover tool
safe to run.

The starter skeleton compiles and boots. Every domain endpoint returns
`501 not_implemented`; the five domain source files are yours to implement:

- `environment/app/src/main/kotlin/inkgarnet/Scriptd.kt` — works, chairs,
  co-author invites, chapters, revisions, reading progress.
- `environment/app/src/main/kotlin/inkgarnet/Margind.kt` — annotations,
  replies, likes, spoiler and block filtering.
- `environment/app/src/main/kotlin/inkgarnet/Hearthd.kt` — follows, blocks,
  bookmarks, notifications, moderation, appeals, audit, export, deletion.
- `environment/app/src/main/kotlin/inkgarnet/OutboxRelay.kt` — outbox relay
  and NATS JetStream consumer that creates notifications.
- `environment/app/src/main/kotlin/inkgarnet/Migration.kt` — legacy backfill,
  reconciliation, cutover and rollback.

Do not edit `Core.kt`, `Main.kt`, `build.gradle.kts`, the seeded schemas
(`environment/seed/`) or anything under `checks/`. The grader recreates both
databases from those seed files before every group. Shared helpers already in
`Core.kt`/`Main.kt` (JSON, PostgreSQL/MariaDB access, grapheme segmentation via
ICU, canonical JSON, sha256, audit append helper and the write gate) may be
called freely. The write gate answers `503 rolled_back` for every non-GET
`/api/` request (except `/api/admin/`) while `migration_control.state` is
`rolled_back`.

## Authentication and data

Requests carry `X-User-Id: <id>`; unknown or deleted accounts fail with
`401`. Anonymous reads are allowed where noted. Seed accounts 9001–9012 are
members, 9100 is a moderator. Users 1–6, works 1–3, chapters 1–5 and
annotations 1–8 in MariaDB `legacy` are the migration source. All data is
synthetic; never embed real content or credentials.

Errors use `{"error":{"code":"<code>","message":"<text>"}}` with the status
codes given below. Timestamps are UTC ISO-8601 strings ending in `Z`.

## scriptd — content and collaboration

- `POST /api/works` (auth) body `{slug,title,visibility?}` → `201` work view
  `{work_id,slug,title,author_id,visibility,status,takedown_state,created_at}`.
  Slug must be unique (`409`). The creator becomes collaborator `owner`.
- `GET /api/works/{id}` → work view plus `collaborators:[{id,handle,role}]`.
  Private works are readable only by collaborators (`404` otherwise); works with
  `takedown_state='taken_down'` are `404` except for moderators.
- `POST /api/works/{id}/invites` (owner) body `{handle,role,ttl_seconds?=3600}`
  → `201 {invite_id,token,role,invitee_handle,expires_at}`. Only
  `role=editor|annotator` may be granted (`400` otherwise); the invitee handle
  must exist (`404`). The plaintext token is random, at least 32 characters,
  returned exactly once; the database stores only `sha256(token)` hex.
- `POST /api/invites/{id}/accept` (auth) body `{token}` → `200
  {accepted:true,work_id,role}`. Refuse with `409` if already accepted, `410`
  if revoked or `expires_at <= now()`, `403` for a wrong token or when the
  invite handle does not match the caller. On success add the collaborator
  with the invited role (do not demote an existing collaborator).
- `POST /api/invites/{id}/revoke` (owner) → `200 {revoked:true,invite_id}`;
  an accepted invite cannot be revoked (`409`).
- `POST /api/works/{id}/chapters` (owner or editor) body `{number,title}` →
  `201` chapter view. Numbers are positive (`400`) and unique per work
  (`409`); new chapters are `draft`, and annotators/collaborators without edit
  rights get `403`.
- `GET /api/works/{id}/chapters` → `{work_id,chapters:[{chapter_id,number,
  title,state,created_at,published_at}]}`, ordered by number. Readers see only
  `published` chapters; collaborators and moderators see every state.
- `GET /api/works/{id}/chapters/{number}` and `GET /api/chapters/{id}` →
  chapter view incl. `current_revision:{revision_id,chapter_id,number,
  paragraphs:[{id,text}],body_sha256,created_by,created_at}`. Non-collaborators
  get `404` for non-published chapters; `taken_down` chapters are hidden.
- `PUT /api/chapters/{id}/revisions` (owner or editor) body `{paragraphs:[
  {id?,text}]}` → `201` revision view. Non-empty array required (`400`);
  duplicate ids in one revision → `400`. Supplied paragraph ids are kept,
  missing ids are generated and stable for unchanged paragraphs. Revisions are
  append-only with consecutive `number` starting at 1, serialized per chapter
  (concurrent calls must get distinct numbers). `body_sha256` is the sha256 of
  the canonical JSON of the paragraphs array. A published chapter stays
  published and serves the new revision immediately. After appending a
  revision, every `visible` annotation in the chapter whose paragraph is gone
  or whose text changed (compare the stored paragraph digest) becomes `stale`;
  its anchor fields, quote, revision_id and body never move. Annotations on
  unchanged paragraphs stay `visible`.
- `GET /api/chapters/{id}/revisions/{number}` → revision view; readers may read
  all revisions of a published chapter, drafts only for collaborators.
- `POST /api/chapters/{id}/publish` (owner/editor) → `200` chapter view with
  `state='published'` and a non-null `published_at`. Refuse with `409` when
  there is no revision or the chapter is already published. In the same
  transaction insert an outbox row: `aggregate_type='chapter'`,
  `aggregate_key='chapter:<chapter_id>'`, `event_type='chapter.published'`,
  `dedupe_key='chapter.published:<chapter_id>:<revision_id>'`, payload
  `{work_id,work_title,chapter_id,chapter_number,chapter_title,author_id,
  revision_id}` (never chapter body text). Re-publishing the same revision must
  not create a second outbox row (`on conflict (dedupe_key) do nothing`). If
  the outbox insert fails the whole publish must roll back.
- `POST /api/chapters/{id}/unpublish` (owner/editor) → `200` view with
  `state='unpublished'`; only a published chapter can be unpublished (`409`).
- `PUT /api/works/{id}/progress` (auth) body `{furthest_number}` → `200
  {work_id,furthest_number}`. It must be positive, must not exceed the latest
  published chapter number (`409`), and must never decrease (`409`); the
  stored value is the maximum of old and new. `GET` returns the same shape.
  Progress is per user and work and starts at 0.
- `DELETE /api/chapters/{id}` (owner/editor) removes an unpublished chapter
  and its revisions; published chapters → `409`.

## margind — annotations with spoiler protection

- `POST /api/chapters/{id}/annotations` (auth) body `{paragraph_id,start,end,
  body}` → `201` annotation view. The chapter must be published (`409`) and
  readable, the paragraph must exist in the current revision (`404`), the body
  non-empty (`400`), and the caller's progress must be at least the chapter
  number (`403`, code `spoiler`). `start`/`end` are indices into the
  extended grapheme clusters of the paragraph text (ICU segmentation; a ZWJ
  emoji family, a combining accent sequence and a flag are each one cluster).
  Reject `start < 0`, `start >= end` (including reversed ranges) and
  `end > cluster count` with `400`; there is no cross-paragraph range. Store
  `quote` (clusters `start`..`end`), `quote_sha256`, and the whole-paragraph
  `paragraph_sha256`. In the same transaction insert outbox event
  `annotation.created` with `aggregate_key='annotation:<id>'`, `dedupe_key=
  'annotation.created:<id>'`, payload `{annotation_id,work_id,work_title,
  work_author_id,chapter_id,chapter_number,paragraph_id,author_id,quote,body}`.
- Annotation view: `{id,chapter_id,paragraph_id,author,revision_id,
  start_grapheme,end_grapheme,quote,quote_sha256,paragraph_sha256,body,status,
  stale,like_count,viewer_liked,reply_count,replies,created_at}`. `stale` is
  true iff status is `stale`; `replies` is the visible reply tree (see below);
  `reply_count` counts visible, non-tombstone replies in that tree.
- Visibility (used by list, direct read, replies and likes): annotation not
  deleted, chapter `published`, work readable, caller authenticated, not
  blocked in either direction with the annotation author, and caller progress
  ≥ chapter number, except that moderators bypass progress. A non-visible
  direct link answers `403` (`404` when the work/chapter is unreadable).
- `GET /api/chapters/{id}/annotations` → `{chapter_id,spoiler_hidden,
  annotations:[view]}`. If the caller is behind progress (or anonymous) the
  list is empty and `spoiler_hidden=true`; counts must not leak.
  `GET /api/annotations/{id}` returns a view;`DELETE /api/annotations/{id}`
  (author or moderator) marks it `deleted`; deleted annotations disappear from
  lists and direct reads (`404`).
- `POST /api/annotations/{id}/replies` (auth) body `{body,parent_id?}` → `201
  {id,annotation_id,parent_id,status,body,author,created_at}`. The annotation
  must be visible (`403`). A supplied parent must exist in the same annotation
  (`400` otherwise), must not be a tombstone (`409`), must not be blocked with
  the caller (`403`), and must be visible in the caller's pruned tree (`403`).
  Insert outbox event `reply.created` (`aggregate_key='reply:<id>'`,
  `dedupe_key='reply.created:<id>'`, payload `{reply_id,annotation_id,work_id,
  work_title,chapter_id,chapter_number,parent_id,parent_author_id,author_id,
  body}`); without a parent, `parent_author_id` is the annotation author.
- Reply tree (`GET /api/annotations/{id}/replies` →
  `{annotation_id,reply_count,replies:[node]}`; `GET /api/replies/{id}` returns
  one node from that tree, `404` when hidden): nodes
  `{id,parent_id,status,body,author,created_at,children}`. A visible reply
  counts toward `reply_count`. A deleted reply with visible descendants is a
  tombstone `{id,parent_id,status:"deleted",body:null,author:null,created_at,
  children:[...]}`; it is not counted. A deleted leaf is omitted. If a reply's
  author is blocked with the viewer, that reply and its whole subtree are hidden
  from the viewer and not counted; the viewer's own replies stay visible.
  `DELETE /api/replies/{id}` (author or moderator): a reply with children
  becomes a tombstone, a leaf is deleted; `403` for other users.
- `POST /api/annotations/{id}/like` and `DELETE` (auth, annotation visible
  for likes) → `{liked:true|false,like_count}`. One row per (annotation,user);
  repeated and concurrent likes are idempotent, unlike removes only the caller's
  like, and the reported/db count equals the number of distinct likers.

## hearthd — social graph, notifications, moderation, privacy

- `POST /api/users/{target}/follow` (auth) → `200 {following:true,followee_id}`.
  Self-follow is `400`. A block in either direction forbids following (`403`).
  Repeated follows are idempotent. `DELETE` unfollows (`200`).
  `GET /api/users/{id}/stats` → `{user_id,followers,following}`.
- `POST /api/users/{target}/block` / `DELETE` → `{blocked:true|false,user_id}`.
  Blocking removes follow rows in both directions. Self-block → `400`.
- `POST /api/works/{id}/bookmark` / `DELETE` (work readable) →
  `{bookmarked,work_id}`, idempotent. `GET /api/users/me/bookmarks` →
  `{bookmarks:[work view]}` in id order, only readable works.
- `GET /api/notifications` (auth) → `{notifications:[view]}` newest first;
  `GET /api/notifications/{id}` and `POST .../read` only for the owner (others
  `404`). View: `{id,kind,payload,preview_hidden,read_at,created_at}`.
  For `annotation.created` and `reply.created`, while the recipient's
  progress for `payload.work_id` is below `payload.chapter_number`, return
  `preview_hidden=true` and payload `{work_id,work_title,chapter_id,
  chapter_number,preview_hidden:true}` — no annotation/reply body or quote,
  and the same redaction applies to the list. Once progress catches up the
  original payload is returned. `chapter.published` notifications are never
  preview-hidden and contain no body text.
- Outbox relay (hearthd): on startup connect to NATS, ensure stream
  `INKGARNET` for subject `inkgarnet.>` (file storage), subscribe durably
  (`hearthd`) to `inkgarnet.events`, and poll unpublished outbox rows. For
  each row publish an event `{event_type,dedupe_key,payload}` with JetStream
  message id = `dedupe_key`, then set `published_at` and increment
  `attempts`. Consume events idempotently (ack after commit; nak on failure):
  * `chapter.published`: notify every active follower of `author_id`, except
    the author and any pair blocked with the author.
  * `annotation.created`: notify `work_author_id` unless it is the author,
    inactive, or blocked with the author.
  * `reply.created`: notify `parent_author_id` under the same conditions.
  Notification rows use `kind=<event_type>`, payload = the event payload, and
  `dedupe_key = <event dedupe_key>:<recipient_id>`; redelivery or replay of the
  same event must never create a second notification. Users blocked with the
  event author get no notification.
- `GET /api/users/{id}` → public profile `{user_id,handle,display_name,bio,
  deleted,created_at}`; never email. Deleted accounts show
  `handle:null, display_name:"已注销读者", bio:null, deleted:true`.
- `GET /api/users/{id}/export` (self only; others `403`; `/api/users/me/export`
  is the caller) → `{exported_at,profile:{user_id,handle,display_name,email,
  bio,role,status,created_at},works,annotations,replies,bookmarks,follows,
  likes}` where the last five are arrays (ids for bookmarks/follows/likes).
  A deleted account cannot export (`410`).
- `DELETE /api/users/me` (auth) → `{status:"deleted"}`: set handle to
  `deleted-<id>`, display_name to `已注销读者`, email and bio to NULL, status to
  `deleted`; delete the user's notifications, bookmarks, follows, likes and
  progress; keep annotations and replies so threads survive (they must display
  the anonymized author `{id,display_name:"已注销读者",deleted:true}`).
- Moderation (moderators only, others `403`):
  `POST /api/moderation/works/{id}/takedown` body `{reason?}` sets
  `takedown_state='taken_down'` (`409` if already), returns
  `{state:"taken_down",audit_seq}`. `POST /api/moderation/chapters/{id}/
  takedown` sets chapter state `taken_down`. `POST /api/appeals` (auth; the
  work owner) body `{target_type:"work"|"chapter",target_id,reason}` → `201
  {appeal_id,status:"open",audit_seq}`. `POST /api/appeals/{id}/decide`
  (moderator) body `{outcome:"upheld"|"reversed"}` → `200 {appeal_id,status,
  audit_seq}`; `reversed` restores the work to `active` (or the chapter to
  `published`); a decided appeal → `409`.
- Audit log: every takedown, appeal creation and appeal decision appends a row
  in the same transaction via `Connection.appendAudit` (shared helper):
  `hash = sha256_hex(prev_hash + "|" + seq + "|" + actor_id + "|" + action + "|"
  + target_type + "|" + target_id + "|" + canonical_json(payload))`, first
  `prev_hash` = 64 zeros; actions are `work.takedown`, `chapter.takedown`,
  `appeal.created`, `appeal.upheld`, `appeal.reversed`, `account.deleted`.
  `GET /api/audit/verify` (moderator) recomputes the chain and returns
  `{ok,length,broken_at}` where `broken_at` is the first bad seq (or null).
  Tampering with a stored payload must break the chain at that row.

## Migration tool

`POST /api/admin/migration/{command}` (moderator; body as below) and the CLI
`java -cp /app/app.jar:/app/runtime/* inkgarnet.MainKt migrate <command>
[--max-rows N]` both call `Migration.run(cfg, db, command, args)` and map
exit codes 0→200, 2→409, 501→501, others→400. Commands:

- `backfill` `{max_rows?:N}` (default all): copy legacy rows in stages
  users → works → chapters (+ one revision per chapter with paragraph id
  `p-1`, state `published`, body_sha256, chapter `published_at`, and an owner
  collaborator) → annotations. Each table keeps its legacy id. At most `N`
  legacy rows are processed per table per call, and a later stage runs only
  when all earlier stages have no rows left; checkpoints live in
  `migration_checkpoint(name,last_id)` and only advance over processed rows.
  Inserts are idempotent (`on conflict do nothing`). After the run, set the
  serial sequences of users/works/chapters/chapter_revisions/annotations to the
  current maximum so later inserts cannot collide. Annotations keep their
  legacy start/end as grapheme indices, compute quote/quote_sha/paragraph_sha
  from the migrated paragraph, and fail with exit 2 if an anchor is invalid.
  Return `{done,processed:{users,works,chapters,annotations},checkpoints:{...}}`.
  Backfill is refused (exit 2/409) in states `cutover` and `rolled_back`.
- `reconcile` `{}`: compare, per legacy key, sha256 of canonical JSON of:
  user `(handle,display_name,email,bio)`, work `(slug,title,author_id,
  visibility,status)`, chapter `(work_id,number,title,body of first paragraph)`,
  annotation `(chapter_id,author_id,paragraph_id,start_grapheme,end_grapheme,
  body)`. Missing or different keys are listed as
  `{entity,key,reason:"missing_in_postgres"|"digest_mismatch"}` and the control
  row becomes `state='refused',reconcile_ok=false` with exit 2; otherwise
  `state='legacy',reconcile_ok=true` and exit 0. Response
  `{ok,state,counts,mismatches}`. Refused in `cutover`/`rolled_back`.
- `cutover` `{}`: only from `state='legacy'` with `reconcile_ok=true`
  (`409` otherwise). Set the MariaDB global `read_only=ON`, store
  `state='cutover',legacy_read_only=true`, return `{state,legacy_read_only}`.
- `rollback` `{}`: only from `cutover`; set MariaDB `read_only=OFF`, store
  `state='rolled_back',legacy_read_only=false`; new-stack writes are then
  refused by the shared write gate. Return `{state,legacy_read_only}`.
- `status` `{}`: return `{control:{state,legacy_read_only,reconcile_ok},
  checkpoints:[...]}`.

## Build, run and self-check

```bash
cd environment/app && gradle jar copyRuntime          # JDK 21, cached dependencies
# images (network once): bash ops/build-images.sh; then:
docker compose -f environment/compose.yaml up -d --wait
docker compose -f environment/compose.yaml exec -T grader python /checks/grade.py --label ref
```

The grader starts from the seeded databases, resets them before each group and
speaks only HTTP/PostgreSQL/MariaDB/NATS. Twelve groups cover the invariants
above: order/draft isolation; invites; revisions; grapheme ranges; stale
anchors; spoilers and progress; visibility/blocks; reply trees; concurrent
counters; publish/outbox/NATS; backfill/reconcile/cutover/rollback; moderation,
audit, export and deletion. The reference solution is under
`solution/reference-src/` and `solution/reference.patch`; it must pass all
twelve groups while the untouched starter scores zero.

## Out of scope

No real production data, credentials or personal information. Do not weaken
the tests, hardcode seed ids or expected outputs, bypass validation, or change
the rules in this statement. The legacy PHP sources are a frozen behavioural
reference and are not started by the stack.
