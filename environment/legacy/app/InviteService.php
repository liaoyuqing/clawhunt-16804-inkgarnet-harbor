<?php
// Frozen legacy invite service. Behavioural reference only.
namespace InkGarnet\Legacy;

final class InviteService
{
    public function __construct(private \PDO $db) {}

    public function create(int $workId, string $inviteeHandle, string $role): array
    {
        // Legacy stored the token in plaintext and never expired it.
        $token = bin2hex(random_bytes(8));
        $st = $this->db->prepare('INSERT INTO legacy_invites (work_id, handle, role, token, created_at) VALUES (?,?,?,?,NOW())');
        $st->execute([$workId, $inviteeHandle, $role, $token]);
        return ['token' => $token, 'role' => $role];
    }

    public function accept(string $token): void
    {
        // Legacy matched any token and granted whatever role was stored, including owner.
        $st = $this->db->prepare('SELECT * FROM legacy_invites WHERE token = ? LIMIT 1');
        $st->execute([$token]);
        $invite = $st->fetch();
        if ($invite) {
            $this->db->exec("UPDATE legacy_works SET author_id = " . (int)$invite['user_id'] . " WHERE id = " . (int)$invite['work_id']);
        }
    }
}
