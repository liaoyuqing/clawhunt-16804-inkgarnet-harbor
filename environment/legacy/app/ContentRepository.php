<?php
// Frozen legacy repository. Behavioural reference only; never executed by the task stack.
namespace InkGarnet\Legacy;

final class ContentRepository
{
    public function __construct(private \PDO $db) {}

    public function createChapter(int $workId, int $number, string $title, int $userId): int
    {
        // No uniqueness guard beyond the database index; a duplicate throws a raw PDO error.
        $st = $this->db->prepare('INSERT INTO legacy_chapters (work_id, number, title, body, created_at) VALUES (?,?,?,?,NOW())');
        $st->execute([$workId, $number, $title, '']);
        return (int)$this->db->lastInsertId();
    }

    public function chapterList(int $workId): array
    {
        return $this->db->query("SELECT * FROM legacy_chapters WHERE work_id = $workId ORDER BY number DESC")->fetchAll();
    }

    public function saveRevision(int $chapterId, string $body): void
    {
        // Legacy overwrote the body in place, so old versions were lost.
        $st = $this->db->prepare('UPDATE legacy_chapters SET body = ? WHERE id = ?');
        $st->execute([$body, $chapterId]);
    }

    public function publish(int $chapterId): void
    {
        // Legacy published inline with no event: notifications were sent by a cron that could miss rows.
        $this->db->exec("UPDATE legacy_chapters SET published = 1 WHERE id = $chapterId");
    }

    public function progress(int $userId, int $workId): int
    {
        $row = $this->db->query("SELECT furthest FROM legacy_progress WHERE user_id = $userId AND work_id = $workId")->fetch();
        return $row ? (int)$row['furthest'] : 0;
    }
}
