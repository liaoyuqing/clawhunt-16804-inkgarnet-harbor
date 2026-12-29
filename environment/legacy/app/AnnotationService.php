<?php
// Frozen legacy annotation service. Behavioural reference only.
namespace InkGarnet\Legacy;

final class AnnotationService
{
    public function __construct(private \PDO $db) {}

    public function create(int $chapterId, int $authorId, string $body): array
    {
        // Legacy accepted any offset, including negative and reversed ranges, and
        // measured offsets in bytes of the MySQL utf8mb4 column, never in graphemes.
        $st = $this->db->prepare('INSERT INTO legacy_annotations (chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body, created_at) VALUES (?,?,\'p-1\',?,?,?,NOW())');
        $st->execute([$chapterId, $authorId, $_POST['start'] ?? 0, $_POST['end'] ?? 0, $body]);
        return ['id' => (int)$this->db->lastInsertId()];
    }

    public function listForChapter(int $chapterId): array
    {
        // Legacy returned every annotation to every reader: spoilers leaked to new readers.
        return $this->db->query("SELECT * FROM legacy_annotations WHERE chapter_id = $chapterId")->fetchAll();
    }

    public function like(int $annotationId, int $userId): int
    {
        // Legacy did read-modify-write on a counter column, so concurrent likes were lost.
        $this->db->exec("UPDATE legacy_annotations SET likes = likes + 1 WHERE id = $annotationId");
        return (int)$this->db->query("SELECT likes FROM legacy_annotations WHERE id = $annotationId")->fetchColumn();
    }

    public function deleteReply(int $replyId): void
    {
        // Legacy hard-deleted replies and left children pointing at nothing.
        $this->db->exec("DELETE FROM legacy_replies WHERE id = $replyId");
    }
}
