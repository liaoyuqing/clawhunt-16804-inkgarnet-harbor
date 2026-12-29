package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.sql.Connection

data class AnnotationRec(
    val id: Long,
    val chapterId: Long,
    val paragraphId: String,
    val authorId: Long,
    val revisionId: Long,
    val start: Int,
    val end: Int,
    val paragraphSha: String,
    val quote: String,
    val quoteSha: String,
    val body: String,
    val status: String,
    val createdAt: String?
)

data class ReplyRec(
    val id: Long,
    val annotationId: Long,
    val parentId: Long?,
    val authorId: Long,
    val body: String,
    val status: String,
    val createdAt: String?
)

fun Connection.annotationOf(id: Long): AnnotationRec? = one(
    "select annotation_id, chapter_id, paragraph_id, author_id, revision_id, start_grapheme, end_grapheme, paragraph_sha256, quote, quote_sha256, body, status, created_at from annotations where annotation_id = ?", id
) { rs ->
    AnnotationRec(
        rs.getLong("annotation_id"), rs.getLong("chapter_id"), rs.getString("paragraph_id"), rs.getLong("author_id"),
        rs.getLong("revision_id"), rs.getInt("start_grapheme"), rs.getInt("end_grapheme"),
        rs.getString("paragraph_sha256"), rs.getString("quote"), rs.getString("quote_sha256"),
        rs.getString("body"), rs.getString("status"), rs.getTimestamp("created_at")?.toInstant()?.toString()
    )
}

fun Connection.repliesOf(annotationId: Long): List<ReplyRec> = rows(
    "select reply_id, annotation_id, parent_id, author_id, body, status, created_at from annotation_replies where annotation_id = ? order by created_at, reply_id", annotationId
) { rs ->
    val pRaw = rs.getLong("parent_id")
    val parent = if (rs.wasNull()) null else pRaw
    ReplyRec(
        rs.getLong("reply_id"), rs.getLong("annotation_id"), parent, rs.getLong("author_id"),
        rs.getString("body"), rs.getString("status"), rs.getTimestamp("created_at")?.toInstant()?.toString()
    )
}

fun annotationVisibleForRead(a: AnnotationRec, ch: ChapterRec, w: WorkRec, uid: Long, c: Connection): Boolean {
    if (a.status == "deleted") return false
    if (ch.state != "published") return false
    if (!c.workReadable(w, uid)) return false
    if (a.authorId != uid && c.blockedBetween(uid, a.authorId)) return false
    if (!c.isModerator(uid) && c.progressOf(uid, w.workId) < ch.number) return false
    return true
}

fun Connection.annotationForReadOrFail(id: Long, viewer: Long): AnnotationRec {
    val a = annotationOf(id) ?: fail(404, "not_found", "annotation not found")
    if (a.status == "deleted") fail(404, "not_found", "annotation not found")
    val ch = chapterOf(a.chapterId) ?: fail(404, "not_found", "annotation not found")
    val w = workOf(ch.workId) ?: fail(404, "not_found", "annotation not found")
    if (!chapterReadable(ch, w, viewer)) fail(404, "not_found", "annotation not found")
    if (!annotationVisibleForRead(a, ch, w, viewer, this)) fail(403, "forbidden", "annotation is not visible")
    return a
}

fun Connection.treeContains(nodes: List<ObjectNode>, id: Long): Boolean {
    for (n in nodes) {
        if (n.get("id")?.asLong() == id) return true
        val kids = n.get("children")
        if (kids != null && kids.isArray) {
            val list = ArrayList<ObjectNode>()
            for (k in kids) { if (k is ObjectNode) list.add(k) }
            if (treeContains(list, id)) return true
        }
    }
    return false
}

fun Connection.replyTree(annotationId: Long, viewer: Long?): Pair<List<ObjectNode>, Int> {
    val all = repliesOf(annotationId)
    val byParent = all.groupBy { it.parentId }
    fun build(parent: Long?): Pair<List<ObjectNode>, Int> {
        val nodes = ArrayList<ObjectNode>()
        var count = 0
        for (r in byParent[parent] ?: emptyList()) {
            if (viewer != null && r.authorId != viewer && blockedBetween(viewer, r.authorId)) continue
            val (children, childCount) = build(r.id)
            if (r.status == "deleted") {
                if (children.isEmpty()) continue
                nodes.add(obj(
                    "id" to r.id, "parent_id" to r.parentId, "status" to "deleted",
                    "body" to null, "author" to null, "created_at" to r.createdAt, "children" to arr(children)
                ))
                count += childCount
            } else {
                nodes.add(obj(
                    "id" to r.id, "parent_id" to r.parentId, "status" to r.status,
                    "body" to r.body, "author" to authorJson(r.authorId), "created_at" to r.createdAt,
                    "children" to arr(children)
                ))
                count += 1 + childCount
            }
        }
        return Pair(nodes, count)
    }
    return build(null)
}

fun Connection.annotationView(a: AnnotationRec, viewer: Long?): ObjectNode {
    val likeCount = one("select count(*) from annotation_likes where annotation_id = ?", a.id) { it.getInt(1) } ?: 0
    val viewerLiked = viewer != null && one("select 1 from annotation_likes where annotation_id = ? and user_id = ?", a.id, viewer) { it.getInt(1) } != null
    val tree = replyTree(a.id, viewer)
    return obj(
        "id" to a.id, "chapter_id" to a.chapterId, "paragraph_id" to a.paragraphId,
        "author" to authorJson(a.authorId), "revision_id" to a.revisionId,
        "start_grapheme" to a.start, "end_grapheme" to a.end,
        "quote" to a.quote, "quote_sha256" to a.quoteSha, "paragraph_sha256" to a.paragraphSha,
        "body" to a.body, "status" to a.status, "stale" to (a.status == "stale"),
        "like_count" to likeCount, "viewer_liked" to viewerLiked,
        "reply_count" to tree.second, "replies" to arr(tree.first), "created_at" to a.createdAt
    )
}

fun Route.margindRoutes(cfg: Config, db: Db) {
    post("/api/chapters/{chapterId}/annotations") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val body = call.bodyJson()
        val paragraphId = body.get("paragraph_id")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } ?: fail(400, "invalid", "paragraph_id is required")
        val text = body.get("body")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } ?: fail(400, "invalid", "body is required")
        val start = body.reqInt("start")
        val end = body.reqInt("end")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "chapter not found")
            if (ch.state != "published") fail(409, "not_published", "chapter is not published")
            if (!c.isModerator(uid) && c.progressOf(uid, w.workId) < ch.number) fail(403, "spoiler", "progress does not reach this chapter")
            val revId = ch.currentRevisionId ?: fail(409, "conflict", "chapter has no revision")
            val rev = c.revisionOf(revId) ?: fail(409, "conflict", "chapter has no revision")
            val para = rev.paragraphs.firstOrNull { it.id == paragraphId } ?: fail(404, "not_found", "paragraph not found in current revision")
            val clusters = Graphemes.list(para.text)
            if (start < 0 || start >= end || end > clusters.size) fail(400, "invalid_range", "invalid grapheme range")
            val quote = clusters.subList(start, end).joinToString("")
            val quoteSha = sha256Hex(quote)
            val paraSha = paragraphSha(para.text)
            val aid = c.one("insert into annotations(chapter_id, paragraph_id, author_id, revision_id, start_grapheme, end_grapheme, paragraph_sha256, quote, quote_sha256, body, status, created_at) values (?,?,?,?,?,?,?,?,?,?, 'visible', now()) returning annotation_id", cid, paragraphId, uid, revId, start, end, paraSha, quote, quoteSha, text) { it.getLong(1) }!!
            val payload = obj(
                "annotation_id" to aid, "work_id" to w.workId, "work_title" to w.title,
                "work_author_id" to w.authorId, "chapter_id" to cid, "chapter_number" to ch.number,
                "paragraph_id" to paragraphId, "author_id" to uid, "quote" to quote, "body" to text
            )
            c.exec("insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('annotation', ?, 'annotation.created', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing", "annotation:" + aid, "annotation.created:" + aid, payload.toString())
            c.annotationView(c.annotationOf(aid)!!, uid)
        }
        call.respondJson(201, out)
    }

    get("/api/chapters/{chapterId}/annotations") {
        val uid = call.userIdOrNull()
        val cid = call.pathId("chapterId")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.chapterReadable(ch, w, uid)) fail(404, "not_found", "chapter not found")
            if (uid == null) {
                obj("chapter_id" to cid, "spoiler_hidden" to true, "annotations" to arr(emptyList<Any?>()))
            } else {
                val mod = c.isModerator(uid)
                val hidden = !mod && (ch.state != "published" || c.progressOf(uid, w.workId) < ch.number)
                if (hidden) {
                    obj("chapter_id" to cid, "spoiler_hidden" to true, "annotations" to arr(emptyList<Any?>()))
                } else {
                    val ids = c.rows("select annotation_id from annotations where chapter_id = ? and status <> 'deleted' order by annotation_id", cid) { it.getLong(1) }
                    val views = ArrayList<ObjectNode>()
                    for (id in ids) {
                        val a = c.annotationOf(id) ?: continue
                        if (a.authorId != uid && c.blockedBetween(uid, a.authorId)) continue
                        if (a.status == "deleted") continue
                        views.add(c.annotationView(a, uid))
                    }
                    obj("chapter_id" to cid, "spoiler_hidden" to false, "annotations" to arr(views))
                }
            }
        }
        call.respondJson(out)
    }

    get("/api/annotations/{annotationId}") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            val a = c.annotationForReadOrFail(aid, uid)
            c.annotationView(a, uid)
        }
        call.respondJson(out)
    }

    delete("/api/annotations/{annotationId}") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = c.annotationOf(aid) ?: fail(404, "not_found", "annotation not found")
            if (a.status == "deleted") fail(404, "not_found", "annotation not found")
            if (a.authorId != uid && !c.isModerator(uid)) fail(403, "forbidden", "only the author or a moderator may delete")
            c.exec("update annotations set status = 'deleted' where annotation_id = ?", aid)
            obj("deleted" to true, "annotation_id" to aid)
        }
        call.respondJson(out)
    }

    post("/api/annotations/{annotationId}/replies") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val body = call.bodyJson()
        val text = body.get("body")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } ?: fail(400, "invalid", "body is required")
        val parentNode = body.get("parent_id")
        val parentId: Long? = when {
            parentNode == null || parentNode.isNull -> null
            parentNode.isIntegralNumber -> parentNode.asLong()
            parentNode.isTextual -> parentNode.asText().toLongOrNull() ?: fail(400, "invalid", "parent_id must be an integer")
            else -> fail(400, "invalid", "parent_id must be an integer")
        }
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = c.annotationOf(aid) ?: fail(404, "not_found", "annotation not found")
            if (a.status == "deleted") fail(404, "not_found", "annotation not found")
            val ch = c.chapterOf(a.chapterId) ?: fail(404, "not_found", "annotation not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "annotation not found")
            if (!c.chapterReadable(ch, w, uid)) fail(404, "not_found", "annotation not found")
            if (!annotationVisibleForRead(a, ch, w, uid, c)) fail(403, "forbidden", "annotation is not visible")
            var parentAuthor: Long = a.authorId
            if (parentId != null) {
                val p = c.one("select annotation_id, author_id, status from annotation_replies where reply_id = ?", parentId) { rs ->
                    Triple(rs.getLong(1), rs.getLong(2), rs.getString(3))
                } ?: fail(400, "invalid_parent", "parent reply does not exist")
                if (p.first != aid) fail(400, "invalid_parent", "parent reply belongs to another annotation")
                if (p.third == "deleted") fail(409, "tombstone", "cannot reply to a deleted reply")
                if (p.second != uid && c.blockedBetween(uid, p.second)) fail(403, "forbidden", "parent author is blocked")
                val tree = c.replyTree(aid, uid).first
                if (!c.treeContains(tree, parentId)) fail(403, "forbidden", "parent reply is not visible")
                parentAuthor = p.second
            }
            val rid = c.one("insert into annotation_replies(annotation_id, parent_id, author_id, body, status, created_at) values (?,?,?,?, 'visible', now()) returning reply_id", aid, parentId, uid, text) { it.getLong(1) }!!
            val payload = obj(
                "reply_id" to rid, "annotation_id" to aid, "work_id" to w.workId, "work_title" to w.title,
                "chapter_id" to ch.chapterId, "chapter_number" to ch.number, "parent_id" to parentId,
                "parent_author_id" to parentAuthor, "author_id" to uid, "body" to text
            )
            c.exec("insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('reply', ?, 'reply.created', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing", "reply:" + rid, "reply.created:" + rid, payload.toString())
            val createdAt = c.one("select created_at from annotation_replies where reply_id = ?", rid) { it.getTimestamp(1).toInstant().toString() }
            obj("id" to rid, "annotation_id" to aid, "parent_id" to parentId, "status" to "visible", "body" to text, "author" to c.authorJson(uid), "created_at" to createdAt)
        }
        call.respondJson(201, out)
    }

    get("/api/annotations/{annotationId}/replies") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            c.annotationForReadOrFail(aid, uid)
            val tree = c.replyTree(aid, uid)
            obj("annotation_id" to aid, "reply_count" to tree.second, "replies" to arr(tree.first))
        }
        call.respondJson(out)
    }

    get("/api/replies/{replyId}") {
        val uid = call.userId()
        val rid = call.pathId("replyId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            val aid = c.one("select annotation_id from annotation_replies where reply_id = ?", rid) { it.getLong(1) } ?: fail(404, "not_found", "reply not found")
            c.annotationForReadOrFail(aid, uid)
            val tree = c.replyTree(aid, uid).first
            if (!c.treeContains(tree, rid)) fail(404, "not_found", "reply not found")
            var found: ObjectNode? = null
            fun search(nodes: List<ObjectNode>) {
                for (n in nodes) {
                    if (n.get("id")?.asLong() == rid) { found = n; return }
                    val kids = n.get("children")
                    if (kids != null && kids.isArray) {
                        val list = ArrayList<ObjectNode>()
                        for (k in kids) { if (k is ObjectNode) list.add(k) }
                        search(list)
                    }
                }
            }
            search(tree)
            found ?: fail(404, "not_found", "reply not found")
        }
        call.respondJson(out)
    }

    delete("/api/replies/{replyId}") {
        val uid = call.userId()
        val rid = call.pathId("replyId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val r = c.one("select author_id, status from annotation_replies where reply_id = ?", rid) { rs -> Pair(rs.getLong(1), rs.getString(2)) }
                ?: fail(404, "not_found", "reply not found")
            if (r.first != uid && !c.isModerator(uid)) fail(403, "forbidden", "only the author or a moderator may delete")
            val childCount = c.one("select count(*) from annotation_replies where parent_id = ?", rid) { it.getInt(1) } ?: 0
            if (childCount > 0) {
                c.exec("update annotation_replies set status = 'deleted' where reply_id = ?", rid)
            } else {
                c.exec("delete from annotation_replies where reply_id = ?", rid)
            }
            obj("deleted" to true, "reply_id" to rid)
        }
        call.respondJson(out)
    }

    post("/api/annotations/{annotationId}/like") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.annotationForReadOrFail(aid, uid)
            c.one("select pg_advisory_xact_lock(hashtext(?))", "like:" + aid) { it.getObject(1) }
            c.exec("insert into annotation_likes(annotation_id, user_id, created_at) values (?,?, now()) on conflict (annotation_id, user_id) do nothing", aid, uid)
            val count = c.one("select count(*) from annotation_likes where annotation_id = ?", aid) { it.getInt(1) } ?: 0
            obj("liked" to true, "like_count" to count)
        }
        call.respondJson(out)
    }

    delete("/api/annotations/{annotationId}/like") {
        val uid = call.userId()
        val aid = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.annotationForReadOrFail(aid, uid)
            c.one("select pg_advisory_xact_lock(hashtext(?))", "like:" + aid) { it.getObject(1) }
            c.exec("delete from annotation_likes where annotation_id = ? and user_id = ?", aid, uid)
            val count = c.one("select count(*) from annotation_likes where annotation_id = ?", aid) { it.getInt(1) } ?: 0
            obj("liked" to false, "like_count" to count)
        }
        call.respondJson(out)
    }
}
