#!/usr/bin/env python3
"""Manifest of 32 single-point semantic mutations for the InkGarnet reference solution."""
import argparse
import difflib
import json
import os

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_DIR = os.path.join(REPO, "solution", "reference-src")
APP_PREFIX = "environment/app/src/main/kotlin/inkgarnet/"

MANIFEST = [
    dict(id="M01", group="G1", file="Scriptd.kt",
         description="duplicate chapter-number guard disabled",
         old='''if (existing != null) fail(409, "chapter_number_taken", "chapter number already exists in this work")''',
         new='''if (existing != null && false) fail(409, "chapter_number_taken", "chapter number already exists in this work")'''),
    dict(id="M02", group="G1", file="Scriptd.kt",
         description="chapter list ordered descending",
         old='''from chapters where work_id = ? order by number asc''',
         new='''from chapters where work_id = ? order by number desc'''),
    dict(id="M03", group="G1", file="Scriptd.kt",
         description="draft filter disabled in public chapter list",
         old='''.filter { privileged || it.get("state").asText() == "published" }''',
         new='''.filter { true }'''),
    dict(id="M04", group="G2", file="Scriptd.kt",
         description="revoked invite still accepted",
         old='''if (inv.get("revoked").asBoolean()) fail(410, "invite_revoked", "invite was revoked")''',
         new='''if (inv.get("revoked").asBoolean() && false) fail(410, "invite_revoked", "invite was revoked")'''),
    dict(id="M05", group="G2", file="Scriptd.kt",
         description="expired invite still accepted",
         old='''if (inv.get("expired").asBoolean()) fail(410, "invite_expired", "invite has expired")''',
         new='''if (inv.get("expired").asBoolean() && false) fail(410, "invite_expired", "invite has expired")'''),
    dict(id="M06", group="G2", file="Scriptd.kt",
         description="invite token hash comparison disabled",
         old='''if (inv.get("token_hash").asText() != sha256Hex(body.reqText("token"))) fail(403, "invalid_token", "token does not match")''',
         new='''if (false) fail(403, "invalid_token", "token does not match")'''),
    dict(id="M07", group="G3", file="Scriptd.kt",
         description="duplicate paragraph id guard disabled",
         old='''if (id in used) fail(400, "duplicate_paragraph_id", "paragraph ids must be unique within a revision")''',
         new='''if (id in used && false) fail(400, "duplicate_paragraph_id", "paragraph ids must be unique within a revision")'''),
    dict(id="M08", group="G3", file="Scriptd.kt",
         description="next revision number no longer increments",
         old='''val next = c.one("select coalesce(max(number), 0) + 1 from chapter_revisions where chapter_id = ?", chapterId) { it.getInt(1) }!!''',
         new='''val next = c.one("select coalesce(max(number), 0) from chapter_revisions where chapter_id = ?", chapterId) { it.getInt(1) }!!'''),
    dict(id="M09", group="G4", file="Margind.kt",
         description="range upper bound check disabled",
         old='''if (end > graphemes.size) fail(400, "range_out_of_bounds", "range exceeds the paragraph")''',
         new='''if (end > graphemes.size && false) fail(400, "range_out_of_bounds", "range exceeds the paragraph")'''),
    dict(id="M10", group="G4", file="Margind.kt",
         description="reversed range guard reduced to negative check",
         old='''if (start < 0 || start >= end) fail(400, "invalid_range", "start must be non-negative and smaller than end")''',
         new='''if (start < 0) fail(400, "invalid_range", "start must be non-negative and smaller than end")'''),
    dict(id="M11", group="G4", file="Margind.kt",
         description="anchor indexing switched from grapheme clusters to UTF-16 units",
         old='''val graphemes = Graphemes.list(text)''',
         new='''val graphemes = text.map { it.toString() }'''),
    dict(id="M12", group="G5", file="Scriptd.kt",
         description="stale marking only when the paragraph disappears",
         old='''if (current == null || current != a.third) {''',
         new='''if (current == null) {'''),
    dict(id="M13", group="G6", file="Margind.kt",
         description="annotation creation progress guard disabled",
         old='''if (progress < ch.get("number").asInt()) fail(403, "spoiler", "update reading progress to this chapter before annotating")''',
         new='''if (false) fail(403, "spoiler", "update reading progress to this chapter before annotating")'''),
    dict(id="M14", group="G6", file="Margind.kt",
         description="direct annotation visibility returns true regardless of progress",
         old='''return progressOf(c, viewer, workId) >= a.get("chapter_number").asInt()''',
         new='''return true'''),
    dict(id="M15", group="G6", file="Hearthd.kt",
         description="notification preview redaction condition disabled",
         old='''if (progressOf(c, uid, workId) < chapterNumber) {''',
         new='''if (false) {'''),
    dict(id="M16", group="G7", file="Margind.kt",
         description="block check removed from annotation visibility",
         old='''if (blockedEither(c, viewer, a.get("author_id").asLong())) return false''',
         new='''if (false) return false'''),
    dict(id="M17", group="G7", file="Hearthd.kt",
         description="follow blocked guard disabled",
         old='''if (blockedEither(c, uid, targetId)) fail(403, "blocked", "follow is blocked")''',
         new='''if (false) fail(403, "blocked", "follow is blocked")'''),
    dict(id="M18", group="G8", file="Margind.kt",
         description="blocked authors no longer pruned from the reply tree",
         old='''if (blocked(n.author)) continue''',
         new='''if (false) continue'''),
    dict(id="M19", group="G8", file="Margind.kt",
         description="tombstones rendered as visible replies",
         old='''out.add(obj("id" to n.id, "parent_id" to n.parent, "status" to "deleted", "body" to null, "author" to null, "created_at" to n.createdAt, "children" to kids))''',
         new='''out.add(obj("id" to n.id, "parent_id" to n.parent, "status" to "visible", "body" to n.body, "author" to userBrief(c, n.author), "created_at" to n.createdAt, "children" to kids))'''),
    dict(id="M20", group="G8", file="Margind.kt",
         description="reply count taken from raw row count instead of the visible tree",
         old='''return Pair(tree, count[0])''',
         new='''return Pair(tree, rows.size)'''),
    dict(id="M21", group="G8", file="Margind.kt",
         description="hidden-parent reply guard disabled",
         old='''if (findReplyInTree(visibleTree, parentId) == null) fail(403, "not_visible", "parent reply is not visible to this reader")''',
         new='''if (false) fail(403, "not_visible", "parent reply is not visible to this reader")'''),
    dict(id="M22", group="G9", file="Hearthd.kt",
         description="self-follow guard disabled",
         old='''if (uid == targetId) fail(400, "self_follow", "cannot follow yourself")''',
         new='''if (false) fail(400, "self_follow", "cannot follow yourself")'''),
    dict(id="M23", group="G9", file="Margind.kt",
         description="like insert conflict handling removed",
         old='''c.exec("insert into annotation_likes(annotation_id, user_id, created_at) values (?,?,now()) on conflict (annotation_id, user_id) do nothing", annotationId, uid)''',
         new='''c.exec("insert into annotation_likes(annotation_id, user_id, created_at) values (?,?,now())", annotationId, uid)'''),
    dict(id="M24", group="G9", file="Margind.kt",
         description="unlike deletes likes of every user",
         old='''c.exec("delete from annotation_likes where annotation_id = ? and user_id = ?", annotationId, uid)''',
         new='''c.exec("delete from annotation_likes where annotation_id = ?", annotationId)'''),
    dict(id="M25", group="G10", file="Scriptd.kt",
         description="publish no longer requires a revision",
         old='''if (revId == null || revId.isNull) fail(409, "no_revision", "chapter has no revision")''',
         new='''if (false) fail(409, "no_revision", "chapter has no revision")'''),
    dict(id="M26", group="G10", file="OutboxRelay.kt",
         description="notification dedupe key made non-deterministic for chapter events",
         old='''r, p.toString(), key + ":" + r''',
         new='''r, p.toString(), key + ":" + r + ":" + System.nanoTime()'''),
    dict(id="M27", group="G10", file="OutboxRelay.kt",
         description="chapter notification recipients selected by wrong join column",
         old='''where f.followee_id = ? and u.status = 'active''',
         new='''where f.follower_id = ? and u.status = 'active'''),
    dict(id="M28", group="G11", file="Migration.kt",
         description="reconcile ignores per-key digest mismatches",
         old='''else if (p != v) out.add(obj("entity" to entity, "key" to k.toString(), "reason" to "digest_mismatch"))''',
         new='''else if (false) out.add(obj("entity" to entity, "key" to k.toString(), "reason" to "digest_mismatch"))'''),
    dict(id="M29", group="G11", file="Migration.kt",
         description="cutover no longer switches the legacy store to read-only",
         old='''m.exec("SET GLOBAL read_only = ON")''',
         new='''m.createStatement().use { it.execute("SELECT 1") }'''),
    dict(id="M30", group="G12", file="Hearthd.kt",
         description="takedown keeps the work publicly active",
         old='''c.exec("update works set takedown_state = 'taken_down' where work_id = ?", workId)''',
         new='''c.exec("update works set takedown_state = 'active' where work_id = ?", workId)'''),
    dict(id="M31", group="G12", file="Hearthd.kt",
         description="audit verifier no longer compares chain hashes",
         old='''if (r.get("prev_hash").asText() != prev || r.get("hash").asText() != expected) {''',
         new='''if (false) {'''),
    dict(id="M32", group="G12", file="Hearthd.kt",
         description="account deletion keeps email and bio",
         old='''c.exec("update users set handle = ?, display_name = '已注销读者', email = null, bio = null, status = 'deleted' where user_id = ?", newHandle, uid)''',
         new='''c.exec("update users set handle = ?, display_name = '已注销读者', status = 'deleted' where user_id = ?", newHandle, uid)'''),
]


def validate():
    problems = []
    for m in MANIFEST:
        path = os.path.join(SRC_DIR, m["file"])
        text = open(path, encoding="utf-8").read()
        n = text.count(m["old"])
        if n != 1:
            problems.append("%s: old snippet occurs %d times in %s" % (m["id"], n, m["file"]))
        if m["old"] == m["new"]:
            problems.append("%s: no-op mutation" % m["id"])
    ids = [m["id"] for m in MANIFEST]
    if len(set(ids)) != len(ids):
        problems.append("duplicate mutant ids")
    return problems


def emit():
    out_dir = os.path.join(REPO, "mutants")
    patch_dir = os.path.join(out_dir, "patches")
    os.makedirs(patch_dir, exist_ok=True)
    rows = []
    for m in MANIFEST:
        original = open(os.path.join(SRC_DIR, m["file"]), encoding="utf-8").read()
        mutated = original.replace(m["old"], m["new"])
        a = original.splitlines(keepends=True)
        b = mutated.splitlines(keepends=True)
        diff = "".join(difflib.unified_diff(a, b, fromfile="a/" + APP_PREFIX + m["file"],
                                            tofile="b/" + APP_PREFIX + m["file"], n=3))
        with open(os.path.join(patch_dir, m["id"] + ".patch"), "w", encoding="utf-8", newline="\n") as fh:
            fh.write(diff)
        rows.append(dict(id=m["id"], group=m["group"], file=m["file"], description=m["description"],
                         patch="mutants/patches/%s.patch" % m["id"]))
    with open(os.path.join(out_dir, "manifest.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump({"total": len(rows), "mutants": rows}, fh, ensure_ascii=False, indent=2)
    with open(os.path.join(out_dir, "index.tsv"), "w", encoding="utf-8", newline="\n") as fh:
        for r in rows:
            fh.write("%s\t%s\t%s\t%s\n" % (r["id"], r["group"], r["file"], r["description"]))
    return len(rows)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--validate", action="store_true")
    ap.add_argument("--emit", action="store_true")
    args = ap.parse_args()
    problems = validate()
    if problems:
        print("MANIFEST_INVALID")
        for p in problems:
            print("  " + p)
        raise SystemExit(1)
    print("MANIFEST_OK mutants=%d" % len(MANIFEST))
    if args.emit:
        print("EMITTED patches=%d" % emit())
