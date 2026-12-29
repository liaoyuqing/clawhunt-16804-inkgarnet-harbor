# Frozen legacy application (behavioural reference)

This directory is the frozen PHP/Symfony 5.4 + MariaDB 10.6 implementation of
InkGarnet as migrated by the task. It is never started by the compose stack and
it is not required to run; it documents the legacy semantics that the new
services must preserve or deliberately fix (see docs/legacy-defects.md).

Contents:
- schema.sql — legacy MariaDB tables (also seeded by environment/seed/maria)
- app/ContentRepository.php — works, chapters and the naive offset logic
- app/InviteService.php — co-author invites with plaintext tokens
- app/AnnotationService.php — annotations, replies and counters
