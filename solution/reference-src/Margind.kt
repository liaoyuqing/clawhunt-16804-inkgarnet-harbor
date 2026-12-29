package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.sql.Connection

class ReplyNode(
    val id: Long,
    val parent: Long?,
    val author: Long,
    val status: String,
    val body: String,
    val createdAt: String,
    val children: MutableList<ReplyNode>
)

fun annotationRow(c: Connection, id: Long): ObjectNode? = c.one(
    "select a.annotation_id, a.chapter_id, ch.work_id, ch.number as chapter_number, ch.state as chapter_state, a.paragraph_id, a.author_id, a.revision_id, a.start_grapheme, a.end_grapheme, a.paragraph_sha256, a.quote, a.quote_sha256, a.body, a.status, to_char(a.created_at at time zone 'UTC',$TS_SQL) as created_at from annotations a join chapters ch on ch.chapter_id = a.chapter_id where a.annotation_id = ?",
    id
) { rs ->
    obj(
        "annotation_id" to rs.getLong("annotation_id"),
        "chapter_id" to rs.getLong("chapter_id"),
        "work_id" to rs.getLong("work_id"),
        "chapter_number" to rs.getInt("chapter_number"),
        "chapter_state" to rs.getString("chapter_state"),
        "paragraph_id" to rs.getString("paragraph_id"),
        "author_id" to rs.getLong("author_id"),
        "revision_id" to rs.getLong("revision_id"),
        "start_grapheme" to rs.getInt("start_grapheme"),
        "end_grapheme" to rs.getInt("end_grapheme"),
        "paragraph_sha256" to rs.getString("paragraph_sha256"),
        "quote" to rs.getString("quote"),
        "quote_sha256" to rs.getString("quote_sha256"),
        "body" to rs.getString("body"),
        "status" to rs.getString("status"),
        "created_at" to rs.getString("created_at")
    )
}

fun annotationVisible(c: Connection, a: ObjectNode, viewer: Long?): Boolean {
    if (a.get("status").asText() == "deleted") return false
    if (a.get("chapter_state").asText() != "published") return false
    val workId = a.get("work_id").asLong()
    if (!workReadableBy(c, workId, viewer)) return false
    if (viewer == null) return false
    if (blockedEither(c, viewer, a.get("author_id").asLong())) return false
    if (c.isModerator(viewer)) return true
    return progressOf(c, viewer, workId) >= a.get("chapter_number").asInt()
}

fun pruneReplies(nodes: List<ReplyNode>, blocked: (Long) -> Boolean): List<ReplyNode> {
    val out = ArrayList<ReplyNode>()
    for (n in nodes) {
        if (blocked(n.author)) continue
        out.add(ReplyNode(n.id, n.parent, n.author, n.status, n.body, n.createdAt, pruneReplies(n.children, blocked).toMutableList()))
    }
    return out
}

fun renderReplies(c: Connection, nodes: List<ReplyNode>, count: IntArray): ArrayNode {
    val out = JsonNodeFactory.instance.arrayNode()
    for (n in nodes) {
        if (n.status == "deleted" && n.children.isEmpty()) continue
        val kids = renderReplies(c, n.children, count)
        if (n.status == "deleted") {
            if (kids.isEmpty()) continue
            out.add(obj("id" to n.id, "parent_id" to n.parent, "status" to "deleted", "body" to null, "author" to null, "created_at" to n.createdAt, "children" to kids))
        } else {
            count[0] += 1
            out.add(obj("id" to n.id, "parent_id" to n.parent, "status" to "visible", "body" to n.body, "author" to userBrief(c, n.author), "created_at" to n.createdAt, "children" to kids))
        }
    }
    return out
}

fun replyTreeFor(c: Connection, annotationId: Long, viewer: Long?): Pair<ArrayNode, Int> {
    val rows = c.rows(
        "select reply_id, parent_id, author_id, status, body, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at from annotation_replies where annotation_id = ? order by reply_id asc",
        annotationId
    ) { rs ->
        val parent = rs.getLong("parent_id").let { if (rs.wasNull()) null else it }
        ReplyNode(rs.getLong("reply_id"), parent, rs.getLong("author_id"), rs.getString("status"), rs.getString("body") ?: "", rs.getString("created_at"), mutableListOf())
    }
    val map = HashMap<Long, ReplyNode>()
    val roots = ArrayList<ReplyNode>()
    for (n in rows) {
        map[n.id] = n
        val p = if (n.parent == null) null else map[n.parent]
        if (p == null) roots.add(n) else p.children.add(n)
    }
    val blocked = { author: Long -> blockedEither(c, viewer, author) }
    val pruned = pruneReplies(roots, blocked)
    val count = IntArray(1)
    val tree = renderReplies(c, pruned, count)
    return Pair(tree, count[0])
}

fun annotationView(c: Connection, a: ObjectNode, viewer: Long?): ObjectNode {
    val annId = a.get("annotation_id").asLong()
    val likes = c.one("select count(*) from annotation_likes where annotation_id = ?", annId) { it.getInt(1) } ?: 0
    val liked = viewer != null && c.one("select 1 from annotation_likes where annotation_id = ? and user_id = ?", annId, viewer) { it.getInt(1) } != null
    val (tree, replyCount) = replyTreeFor(c, annId, viewer)
    return obj(
        "id" to annId,
        "chapter_id" to a.get("chapter_id"),
        "paragraph_id" to a.get("paragraph_id"),
        "author" to userBrief(c, a.get("author_id").asLong()),
        "revision_id" to a.get("revision_id"),
        "start_grapheme" to a.get("start_grapheme"),
        "end_grapheme" to a.get("end_grapheme"),
        "quote" to a.get("quote"),
        "quote_sha256" to a.get("quote_sha256"),
        "paragraph_sha256" to a.get("paragraph_sha256"),
        "body" to a.get("body"),
        "status" to a.get("status"),
        "stale" to (a.get("status").asText() == "stale"),
        "like_count" to likes,
        "viewer_liked" to liked,
        "reply_count" to replyCount,
        "replies" to tree,
        "created_at" to a.get("created_at")
    )
}

fun findReplyInTree(tree: ArrayNode, id: Long): ObjectNode? {
    for (n in tree) {
        val node = n as ObjectNode
        if (node.get("id").asLong() == id) return node
        val kids = node.get("children") as ArrayNode
        val hit = findReplyInTree(kids, id)
        if (hit != null) return hit
    }
    return null
}

fun Route.margindRoutes(cfg: Config, db: Db) {
    post("/api/chapters/{chapterId}/annotations") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            if (!workReadableBy(c, ch.get("work_id").asLong(), uid)) fail(404, "not_found", "chapter not found")
            if (ch.get("state").asText() != "published") fail(409, "chapter_not_published", "annotations require a published chapter")
            val work = rowWork(c, ch.get("work_id").asLong())!!
            val progress = progressOf(c, uid, work.get("work_id").asLong())
            if (progress < ch.get("number").asInt()) fail(403, "spoiler", "update reading progress to this chapter before annotating")
            val revId = ch.get("current_revision_id") ?: fail(409, "no_revision", "chapter has no revision")
            if (revId.isNull) fail(409, "no_revision", "chapter has no revision")
            val paragraphs = c.one("select paragraphs::text from chapter_revisions where revision_id = ?", revId.asLong()) { J.readTree(it.getString(1)) as ArrayNode }
                ?: fail(409, "no_revision", "chapter has no revision")
            val pid = body.reqText("paragraph_id")
            val para = paragraphs.firstOrNull { it.get("id").asText() == pid } ?: fail(404, "paragraph_not_found", "paragraph does not exist in the current revision")
            val text = para.get("text").asText()
            val start = body.reqInt("start")
            val end = body.reqInt("end")
            val annBody = body.reqText("body")
            val graphemes = Graphemes.list(text)
            if (start < 0 || start >= end) fail(400, "invalid_range", "start must be non-negative and smaller than end")
            if (end > graphemes.size) fail(400, "range_out_of_bounds", "range exceeds the paragraph")
            val quote = graphemes.subList(start, end).joinToString("")
            val paragraphSha = sha256Hex(text)
            val quoteSha = sha256Hex(quote)
            val id = c.one(
                "insert into annotations(chapter_id, paragraph_id, author_id, revision_id, start_grapheme, end_grapheme, paragraph_sha256, quote, quote_sha256, body, status, created_at) values (?,?,?,?,?,?,?,?,?,?,'visible',now()) returning annotation_id",
                chapterId, pid, uid, revId.asLong(), start, end, paragraphSha, quote, quoteSha, annBody
            ) { it.getLong(1) }!!
            val payload = obj(
                "annotation_id" to id,
                "work_id" to work.get("work_id"),
                "work_title" to work.get("title"),
                "work_author_id" to work.get("author_id"),
                "chapter_id" to chapterId,
                "chapter_number" to ch.get("number"),
                "paragraph_id" to pid,
                "author_id" to uid,
                "quote" to quote,
                "body" to annBody
            )
            c.exec(
                "insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('annotation', ?, 'annotation.created', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing",
                "annotation:" + id, "annotation.created:" + id, payload.toString()
            )
            annotationView(c, annotationRow(c, id)!!, uid)
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    get("/api/chapters/{chapterId}/annotations") {
        val uid = call.userIdOrNull()
        val chapterId = call.pathId("chapterId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            if (!chapterReadable(c, ch, uid)) fail(404, "not_found", "chapter not found")
            val workId = ch.get("work_id").asLong()
            if (!workReadableBy(c, workId, uid)) fail(404, "not_found", "chapter not found")
            if (ch.get("state").asText() != "published") {
                return@withConn obj("chapter_id" to chapterId, "annotations" to arr(emptyList<Any?>()), "spoiler_hidden" to false)
            }
            val visible = uid != null && (progressOf(c, uid, workId) >= ch.get("number").asInt() || c.isModerator(uid))
            if (!visible) {
                return@withConn obj("chapter_id" to chapterId, "annotations" to arr(emptyList<Any?>()), "spoiler_hidden" to true)
            }
            val annotations = c.rows("select annotation_id from annotations where chapter_id = ? and status <> 'deleted' order by annotation_id asc", chapterId) { it.getLong(1) }
                .mapNotNull { annotationRow(c, it) }
                .filter { annotationVisible(c, it, uid) }
                .map { annotationView(c, it, uid) }
            obj("chapter_id" to chapterId, "annotations" to arr(annotations), "spoiler_hidden" to false)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/annotations/{annotationId}") {
        val uid = call.userIdOrNull()
        val annotationId = call.pathId("annotationId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            if (a.get("status").asText() == "deleted") fail(404, "not_found", "annotation not found")
            if (!annotationVisible(c, a, uid)) fail(403, "not_visible", "annotation is not visible to this reader")
            annotationView(c, a, uid)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/annotations/{annotationId}") {
        val uid = call.userId()
        val annotationId = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            if (a.get("status").asText() == "deleted") fail(404, "not_found", "annotation not found")
            if (a.get("author_id").asLong() != uid && !c.isModerator(uid)) fail(403, "forbidden", "author or moderator required")
            c.exec("update annotations set status = 'deleted', body = '' where annotation_id = ?", annotationId)
            obj("deleted" to true, "annotation_id" to annotationId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/annotations/{annotationId}/replies") {
        val uid = call.userId()
        val annotationId = call.pathId("annotationId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            if (a.get("status").asText() == "deleted") fail(404, "not_found", "annotation not found")
            if (!annotationVisible(c, a, uid)) fail(403, "not_visible", "annotation is not visible to this reader")
            val replyBody = body.reqText("body")
            val parentId = body.optLong("parent_id")
            var parentAuthor = a.get("author_id").asLong()
            if (parentId != null) {
                val p = c.one("select annotation_id, author_id, status from annotation_replies where reply_id = ?", parentId) { rs ->
                    Triple(rs.getLong("annotation_id"), rs.getLong("author_id"), rs.getString("status"))
                } ?: fail(404, "parent_not_found", "parent reply not found")
                if (p.first != annotationId) fail(400, "parent_mismatch", "parent reply belongs to another annotation")
                if (p.third == "deleted") fail(409, "parent_deleted", "cannot reply under a tombstone")
                if (blockedEither(c, uid, p.second)) fail(403, "blocked", "reply is blocked")
                val (visibleTree, _) = replyTreeFor(c, annotationId, uid)
                if (findReplyInTree(visibleTree, parentId) == null) fail(403, "not_visible", "parent reply is not visible to this reader")
                parentAuthor = p.second
            }
            val id = c.one(
                "insert into annotation_replies(annotation_id, parent_id, author_id, body, status, created_at) values (?,?,?,?,'visible',now()) returning reply_id",
                annotationId, parentId, uid, replyBody
            ) { it.getLong(1) }!!
            val work = rowWork(c, a.get("work_id").asLong())!!
            val payload = obj(
                "reply_id" to id,
                "annotation_id" to annotationId,
                "work_id" to work.get("work_id"),
                "work_title" to work.get("title"),
                "chapter_id" to a.get("chapter_id"),
                "chapter_number" to a.get("chapter_number"),
                "parent_id" to parentId,
                "parent_author_id" to parentAuthor,
                "author_id" to uid,
                "body" to replyBody
            )
            c.exec(
                "insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('reply', ?, 'reply.created', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing",
                "reply:" + id, "reply.created:" + id, payload.toString()
            )
            obj(
                "id" to id,
                "annotation_id" to annotationId,
                "parent_id" to parentId,
                "status" to "visible",
                "body" to replyBody,
                "author" to userBrief(c, uid),
                "created_at" to c.one("select to_char(created_at at time zone 'UTC',$TS_SQL) from annotation_replies where reply_id = ?", id) { it.getString(1) }
            )
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    get("/api/annotations/{annotationId}/replies") {
        val uid = call.userIdOrNull()
        val annotationId = call.pathId("annotationId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            if (a.get("status").asText() == "deleted") fail(404, "not_found", "annotation not found")
            if (!annotationVisible(c, a, uid)) fail(403, "not_visible", "annotation is not visible to this reader")
            val (tree, count) = replyTreeFor(c, annotationId, uid)
            obj("annotation_id" to annotationId, "reply_count" to count, "replies" to tree)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/replies/{replyId}") {
        val uid = call.userIdOrNull()
        val replyId = call.pathId("replyId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val r = c.one("select annotation_id from annotation_replies where reply_id = ?", replyId) { it.getLong(1) } ?: fail(404, "not_found", "reply not found")
            val a = annotationRow(c, r) ?: fail(404, "not_found", "annotation not found")
            if (a.get("status").asText() == "deleted") fail(404, "not_found", "annotation not found")
            if (!annotationVisible(c, a, uid)) fail(403, "not_visible", "annotation is not visible to this reader")
            val (tree, _) = replyTreeFor(c, r, uid)
            findReplyInTree(tree, replyId) ?: fail(404, "not_found", "reply not found")
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/replies/{replyId}") {
        val uid = call.userId()
        val replyId = call.pathId("replyId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val r = c.one("select author_id, status from annotation_replies where reply_id = ?", replyId) { rs -> Pair(rs.getLong("author_id"), rs.getString("status")) }
                ?: fail(404, "not_found", "reply not found")
            if (r.first != uid && !c.isModerator(uid)) fail(403, "forbidden", "author or moderator required")
            if (r.second == "deleted") {
                return@tx obj("deleted" to true, "tombstone" to true)
            }
            val children = c.one("select count(*) from annotation_replies where parent_id = ?", replyId) { it.getInt(1) } ?: 0
            if (children > 0) {
                c.exec("update annotation_replies set status = 'deleted', body = '' where reply_id = ?", replyId)
                obj("deleted" to true, "tombstone" to true)
            } else {
                c.exec("delete from annotation_replies where reply_id = ?", replyId)
                obj("deleted" to true, "tombstone" to false)
            }
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/annotations/{annotationId}/like") {
        val uid = call.userId()
        val annotationId = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            if (!annotationVisible(c, a, uid)) fail(403, "not_visible", "annotation is not visible to this reader")
            c.exec("insert into annotation_likes(annotation_id, user_id, created_at) values (?,?,now()) on conflict (annotation_id, user_id) do nothing", annotationId, uid)
            val count = c.one("select count(*) from annotation_likes where annotation_id = ?", annotationId) { it.getInt(1) } ?: 0
            obj("liked" to true, "like_count" to count)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/annotations/{annotationId}/like") {
        val uid = call.userId()
        val annotationId = call.pathId("annotationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val a = annotationRow(c, annotationId) ?: fail(404, "not_found", "annotation not found")
            c.exec("delete from annotation_likes where annotation_id = ? and user_id = ?", annotationId, uid)
            val count = c.one("select count(*) from annotation_likes where annotation_id = ?", annotationId) { it.getInt(1) } ?: 0
            obj("liked" to false, "like_count" to count)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }
}
