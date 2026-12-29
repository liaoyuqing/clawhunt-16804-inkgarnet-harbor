# Legacy defects that the migration fixes

The frozen PHP/Symfony + MariaDB implementation under `environment/legacy/`
has these defects; the Kotlin services and the accept criteria exist to
eliminate them.

1. Chapter numbers were not guarded; duplicates threw raw PDO errors and the
   list was ordered descending.
2. Draft chapters were listed to every reader.
3. Invite tokens were stored in plaintext, never expired and granted any role,
   including `owner`.
4. Saving a revision overwrote the chapter body in place, losing old versions
   and paragraph identity.
5. Annotation offsets were byte offsets in utf8mb4 with no range validation;
   changing a paragraph silently moved anchors.
6. Every annotation was returned to every reader: no spoiler protection by
   reading progress.
7. Blocking was not enforced on annotations, replies, follows or notifications.
8. Reply deletion hard-deleted parents and exposed orphans.
9. Like counters were read-modify-write, so concurrent likes were lost.
10. Publishing was followed by a cron notification with no shared transaction
    and no dedupe; failures half-published content.
11. Backfill ran as a single un-resumable copy and cutover had no per-key
    reconciliation; the legacy store stayed writable after cutover.
12. Moderation had no audit trail and account deletion left personal data and
    notifications behind.

The new stack's twelve grading groups each map to one of these behaviours.
