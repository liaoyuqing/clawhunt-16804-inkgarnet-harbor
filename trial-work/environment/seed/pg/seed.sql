-- synthetic accounts for the InkGarnet evaluation environment
INSERT INTO users(user_id, handle, display_name, email, bio, role, status, created_at) VALUES
 (9001, 'aurora', 'Aurora Lin', 'aurora@example.invalid', 'Synthetic profile for the task author.', 'member', 'active', '2026-10-01T00:00:00Z'),
 (9002, 'bob', 'Bob Qiao', 'bob@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:01:00Z'),
 (9003, 'cora', 'Cora Ma', 'cora@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:02:00Z'),
 (9004, 'dax', 'Dax Wu', 'dax@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:03:00Z'),
 (9005, 'emma', 'Emma Su', 'emma@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:04:00Z'),
 (9006, 'finley', 'Finley Gu', 'finley@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:05:00Z'),
 (9007, 'gio', 'Gio Han', 'gio@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:06:00Z'),
 (9008, 'hana', 'Hana Lu', 'hana@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:07:00Z'),
 (9009, 'iris', 'Iris Bai', 'iris@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:08:00Z'),
 (9010, 'juno', 'Juno Ke', 'juno@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:09:00Z'),
 (9011, 'kai', 'Kai Ren', 'kai@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:10:00Z'),
 (9012, 'lark', 'Lark Ye', 'lark@example.invalid', 'Synthetic profile for a reader.', 'member', 'active', '2026-10-01T00:11:00Z'),
 (9100, 'moderator', 'Mira Moderator', 'moderator@example.invalid', 'Synthetic moderation account.', 'moderator', 'active', '2026-10-01T00:12:00Z');

INSERT INTO migration_control(id, state, legacy_read_only, reconcile_ok, updated_at) VALUES (1, 'legacy', false, false, '2026-10-01T00:00:00Z');

SELECT setval(pg_get_serial_sequence('users', 'user_id'), 9200, true);
SELECT setval(pg_get_serial_sequence('works', 'work_id'), 5000, true);
SELECT setval(pg_get_serial_sequence('chapters', 'chapter_id'), 5000, true);
SELECT setval(pg_get_serial_sequence('chapter_revisions', 'revision_id'), 5000, true);
SELECT setval(pg_get_serial_sequence('annotations', 'annotation_id'), 5000, true);
SELECT setval(pg_get_serial_sequence('annotation_replies', 'reply_id'), 5000, true);
SELECT setval(pg_get_serial_sequence('invites', 'invite_id'), 100, true);
SELECT setval(pg_get_serial_sequence('appeals', 'appeal_id'), 100, true);
SELECT setval(pg_get_serial_sequence('notifications', 'notification_id'), 100, true);
SELECT setval(pg_get_serial_sequence('outbox', 'outbox_id'), 100, true);
