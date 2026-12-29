package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.Base64
import java.util.UUID

suspend fun ApplicationCall.respondJson(status: Int, node: JsonNode) {
    respondText(node.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(status))
}

suspend fun ApplicationCall.respondJson(node: JsonNode) {
    respondJson(200, node)
}

fun sqlUniqueViolation(e: Throwable): Boolean {
    var t: Throwable? = e
    while (t != null) {
        if (t is SQLException && t.sqlState == "23505") return true
        t = t.cause
    }
    return false
}

data class WorkRec(
    val workId: Long,
    val slug: String,
    val title: String,
    val authorId: Long,
    val visibility: String,
    val status: String,
    val takedownState: String,
    val createdAt: String?
)

data class ChapterRec(
    val chapterId: Long,
    val workId: Long,
    val number: Int,
    val title: String,
    val state: String,
    val currentRevisionId: Long?,
    val createdBy: Long?,
    val createdAt: String?,
    val publishedAt: String?
)

data class Paragraph(val id: String, val text: String)

data class RevisionRec(
    val revisionId: Long,
    val chapterId: Long,
    val number: Int,
    val paragraphs: List<Paragraph>,
    val bodySha256: String,
    val createdBy: Long?,
    val createdAt: String?
)

data class InviteRec(
    val inviteId: Long,
    val workId: Long,
    val inviteeHandle: String,
    val role: String,
    val tokenHash: String,
    val expiresAt: Instant,
    val revokedAt: Instant?,
    val acceptedAt: Instant?
)

private val TOKEN_RNG = SecureRandom()

fun randomToken(): String {
    val bytes = ByteArray(32)
    TOKEN_RNG.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

fun parseParagraphs(json: String?): List<Paragraph> {
    if (json.isNullOrBlank()) return emptyList()
    val n = try { J.readTree(json) } catch (e: Exception) { return emptyList() }
    val out = ArrayList<Paragraph>()
    if (n != null && n.isArray) {
        for (p in n) out.add(Paragraph(p.get("id")?.asText() ?: "", p.get("text")?.asText() ?: ""))
    }
    return out
}

fun paragraphsJson(list: List<Paragraph>): ArrayNode = arr(list.map { p -> obj("id" to p.id, "text" to p.text) })

fun paragraphSha(text: String): String = sha256Hex(text)

fun paragraphsSha(list: List<Paragraph>): String = sha256Hex(canonical(paragraphsJson(list)))

fun Connection.workOf(id: Long): WorkRec? = one(
    "select work_id, slug, title, author_id, visibility, status, takedown_state, created_at from works where work_id = ?", id
) { rs ->
    WorkRec(
        rs.getLong("work_id"), rs.getString("slug"), rs.getString("title"), rs.getLong("author_id"),
        rs.getString("visibility"), rs.getString("status"), rs.getString("takedown_state"),
        rs.getTimestamp("created_at")?.toInstant()?.toString()
    )
}

fun chapterFromRow(rs: ResultSet): ChapterRec {
    val curRaw = rs.getLong("current_revision_id")
    val curId = if (rs.wasNull()) null else curRaw
    val cbRaw = rs.getLong("created_by")
    val cb = if (rs.wasNull()) null else cbRaw
    return ChapterRec(
        rs.getLong("chapter_id"), rs.getLong("work_id"), rs.getInt("number"), rs.getString("title"),
        rs.getString("state"), curId, cb, rs.getTimestamp("created_at")?.toInstant()?.toString(),
        rs.getTimestamp("published_at")?.toInstant()?.toString()
    )
}

fun Connection.chapterOf(id: Long): ChapterRec? = one(
    "select chapter_id, work_id, number, title, state, current_revision_id, created_by, created_at, published_at from chapters where chapter_id = ?", id
) { rs -> chapterFromRow(rs) }

fun revisionFromRow(rs: ResultSet): RevisionRec {
    val cbRaw = rs.getLong("created_by")
    val cb = if (rs.wasNull()) null else cbRaw
    return RevisionRec(
        rs.getLong("revision_id"), rs.getLong("chapter_id"), rs.getInt("number"),
        parseParagraphs(rs.getString("paragraphs")), rs.getString("body_sha256"), cb,
        rs.getTimestamp("created_at")?.toInstant()?.toString()
    )
}

fun Connection.revisionOf(id: Long): RevisionRec? = one(
    "select revision_id, chapter_id, number, paragraphs::text as paragraphs, body_sha256, created_by, created_at from chapter_revisions where revision_id = ?", id
) { rs -> revisionFromRow(rs) }

fun Connection.collabRole(workId: Long, uid: Long): String? = one(
    "select role from collaborators where work_id = ? and user_id = ?", workId, uid
) { it.getString(1) }

fun Connection.blockedBetween(a: Long, b: Long): Boolean = one(
    "select 1 from blocks where (blocker_id = ? and blocked_id = ?) or (blocker_id = ? and blocked_id = ?) limit 1", a, b, b, a
) { it.getInt(1) } != null

fun Connection.progressOf(uid: Long, workId: Long): Int = one(
    "select furthest_number from read_progress where user_id = ? and work_id = ?", uid, workId
) { it.getInt(1) } ?: 0

fun Connection.workReadable(w: WorkRec, uid: Long?): Boolean {
    if (w.takedownState == "taken_down") return uid != null && isModerator(uid)
    if (w.visibility == "private") return uid != null && collabRole(w.workId, uid) != null
    return true
}

fun Connection.chapterReadable(ch: ChapterRec, w: WorkRec, uid: Long?): Boolean {
    if (!workReadable(w, uid)) return false
    if (ch.state == "published") return true
    if (ch.state == "taken_down") return uid != null && isModerator(uid)
    return uid != null && (collabRole(w.workId, uid) != null || isModerator(uid))
}

fun Connection.canEditWork(w: WorkRec, uid: Long): Boolean {
    if (w.authorId == uid) return true
    val r = collabRole(w.workId, uid)
    return r == "owner" || r == "editor"
}

fun Connection.isWorkOwner(w: WorkRec, uid: Long): Boolean = w.authorId == uid || collabRole(w.workId, uid) == "owner"

fun Connection.checkOptionalUser(uid: Long?) {
    if (uid != null) activeUser(uid)
}

fun Connection.authorJson(userId: Long): ObjectNode {
    val row = one("select handle, display_name, status from users where user_id = ?", userId) { rs ->
        Triple(rs.getString(1), rs.getString(2), rs.getString(3))
    }
    if (row == null || row.third == "deleted") {
        return obj("id" to userId, "display_name" to "已注销读者", "deleted" to true)
    }
    return obj("id" to userId, "handle" to row.first, "display_name" to row.second, "deleted" to false)
}

fun workView(w: WorkRec): ObjectNode = obj(
    "work_id" to w.workId, "slug" to w.slug, "title" to w.title, "author_id" to w.authorId,
    "visibility" to w.visibility, "status" to w.status, "takedown_state" to w.takedownState,
    "created_at" to w.createdAt
)

fun chapterView(ch: ChapterRec): ObjectNode = obj(
    "chapter_id" to ch.chapterId, "work_id" to ch.workId, "number" to ch.number, "title" to ch.title,
    "state" to ch.state, "created_at" to ch.createdAt, "published_at" to ch.publishedAt
)

fun revisionView(r: RevisionRec): ObjectNode = obj(
    "revision_id" to r.revisionId, "chapter_id" to r.chapterId, "number" to r.number,
    "paragraphs" to paragraphsJson(r.paragraphs), "body_sha256" to r.bodySha256,
    "created_by" to r.createdBy, "created_at" to r.createdAt
)

fun Connection.chapterFullView(ch: ChapterRec): ObjectNode {
    val o = chapterView(ch)
    val rev = ch.currentRevisionId?.let { revisionOf(it) }
    o.set<JsonNode>("current_revision", rev?.let { revisionView(it) } ?: com.fasterxml.jackson.databind.node.NullNode.getInstance())
    return o
}

fun Route.scriptdRoutes(cfg: Config, db: Db) {
    post("/api/works") {
        val uid = call.userId()
        val body = call.bodyJson()
        val slug = body.reqText("slug")
        val title = body.reqText("title")
        val visibility = body.optText("visibility")?.takeIf { it.isNotBlank() } ?: "public"
        if (visibility != "public" && visibility != "private") fail(400, "invalid", "visibility must be public or private")
        val out = try {
            db.tx { c ->
                c.activeUser(uid)
                val id = c.one("insert into works(slug, title, author_id, visibility, status, takedown_state, created_at) values (?,?,?,?,'ongoing','active',now()) returning work_id", slug, title, uid, visibility) { it.getLong(1) }!!
                c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?, 'owner', ?, now()) on conflict (work_id, user_id) do nothing", id, uid, uid)
                workView(c.workOf(id)!!)
            }
        } catch (e: Throwable) {
            if (sqlUniqueViolation(e)) fail(409, "conflict", "slug already exists")
            throw e
        }
        call.respondJson(201, out)
    }

    get("/api/works/{workId}") {
        val uid = call.userIdOrNull()
        val wid = call.pathId("workId")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            val o = workView(w)
            val collabs = c.rows("select u.user_id, u.handle, c.role from collaborators c join users u on u.user_id = c.user_id where c.work_id = ? order by u.user_id", wid) { rs ->
                obj("id" to rs.getLong(1), "handle" to rs.getString(2), "role" to rs.getString(3))
            }
            o.set<JsonNode>("collaborators", arr(collabs))
            o
        }
        call.respondJson(out)
    }

    post("/api/works/{workId}/invites") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val body = call.bodyJson()
        val handle = body.reqText("handle")
        val role = body.reqText("role")
        if (role != "editor" && role != "annotator") fail(400, "invalid", "role must be editor or annotator")
        val ttlNode = body.get("ttl_seconds")
        val ttl = if (ttlNode == null || ttlNode.isNull) 3600L else (body.optLong("ttl_seconds") ?: fail(400, "invalid", "ttl_seconds must be an integer"))
        if (ttl <= 0) fail(400, "invalid", "ttl_seconds must be positive")
        val out = db.tx { c ->
            c.activeUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.isWorkOwner(w, uid)) fail(403, "forbidden", "only the owner may invite")
            c.one("select user_id from users where handle = ?", handle) { it.getLong(1) } ?: fail(404, "not_found", "invitee handle not found")
            val token = randomToken()
            val tokenHash = sha256Hex(token)
            val expiresAt = Instant.now().plusSeconds(ttl)
            val inv = c.one("insert into invites(work_id, inviter_id, invitee_handle, role, token_hash, expires_at, created_at) values (?,?,?,?,?,?::timestamptz, now()) returning invite_id, expires_at", wid, uid, handle, role, tokenHash, expiresAt.toString()) { rs ->
                Pair(rs.getLong(1), rs.getTimestamp(2).toInstant().toString())
            }!!
            obj("invite_id" to inv.first, "token" to token, "role" to role, "invitee_handle" to handle, "expires_at" to inv.second)
        }
        call.respondJson(201, out)
    }

    post("/api/invites/{inviteId}/accept") {
        val uid = call.userId()
        val iid = call.pathId("inviteId")
        val body = call.bodyJson()
        val token = body.get("token")?.takeIf { it.isTextual }?.asText() ?: ""
        val out = db.tx { c ->
            val me = c.activeUser(uid)
            val inv = c.one("select invite_id, work_id, invitee_handle, role, token_hash, expires_at, revoked_at, accepted_at from invites where invite_id = ?", iid) { rs ->
                InviteRec(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(), rs.getTimestamp(7)?.toInstant(), rs.getTimestamp(8)?.toInstant())
            } ?: fail(404, "not_found", "invite not found")
            if (inv.acceptedAt != null) fail(409, "conflict", "invite already accepted")
            if (inv.revokedAt != null) fail(410, "gone", "invite has been revoked")
            if (!inv.expiresAt.isAfter(Instant.now())) fail(410, "gone", "invite has expired")
            if (inv.inviteeHandle != me.get("handle").asText()) fail(403, "forbidden", "invite belongs to another user")
            if (sha256Hex(token) != inv.tokenHash) fail(403, "forbidden", "invalid token")
            val updated = c.exec("update invites set accepted_at = now() where invite_id = ? and accepted_at is null and revoked_at is null", iid)
            if (updated == 0) fail(409, "conflict", "invite already accepted")
            c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?,?,?, now()) on conflict (work_id, user_id) do nothing", inv.workId, uid, inv.role, uid)
            obj("accepted" to true, "work_id" to inv.workId, "role" to inv.role)
        }
        call.respondJson(out)
    }

    post("/api/invites/{inviteId}/revoke") {
        val uid = call.userId()
        val iid = call.pathId("inviteId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val inv = c.one("select work_id, accepted_at, revoked_at from invites where invite_id = ?", iid) { rs ->
                Triple(rs.getLong(1), rs.getTimestamp(2)?.toInstant(), rs.getTimestamp(3)?.toInstant())
            } ?: fail(404, "not_found", "invite not found")
            val w = c.workOf(inv.first) ?: fail(404, "not_found", "work not found")
            if (!c.isWorkOwner(w, uid)) fail(403, "forbidden", "only the owner may revoke")
            if (inv.second != null) fail(409, "conflict", "an accepted invite cannot be revoked")
            if (inv.third == null) c.exec("update invites set revoked_at = now() where invite_id = ?", iid)
            obj("revoked" to true, "invite_id" to iid)
        }
        call.respondJson(out)
    }

    post("/api/works/{workId}/chapters") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val body = call.bodyJson()
        val number = body.reqInt("number")
        val title = body.reqText("title")
        if (number <= 0) fail(400, "invalid", "number must be positive")
        val out = try {
            db.tx { c ->
                c.activeUser(uid)
                val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
                if (!c.canEditWork(w, uid)) fail(403, "forbidden", "owner or editor required")
                val id = c.one("insert into chapters(work_id, number, title, state, created_by, created_at) values (?,?,?,'draft',?, now()) returning chapter_id", wid, number, title, uid) { it.getLong(1) }!!
                chapterView(c.chapterOf(id)!!)
            }
        } catch (e: Throwable) {
            if (sqlUniqueViolation(e)) fail(409, "conflict", "chapter number already exists")
            throw e
        }
        call.respondJson(201, out)
    }

    get("/api/works/{workId}/chapters") {
        val uid = call.userIdOrNull()
        val wid = call.pathId("workId")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            val mod = uid != null && c.isModerator(uid)
            val collab = uid != null && c.collabRole(wid, uid) != null
            val list = c.rows("select chapter_id, work_id, number, title, state, current_revision_id, created_by, created_at, published_at from chapters where work_id = ? order by number", wid) { rs -> chapterFromRow(rs) }
                .filter { ch -> if (ch.state == "taken_down") mod else (ch.state == "published" || collab || mod) }
            obj("work_id" to wid, "chapters" to arr(list.map { chapterView(it) }))
        }
        call.respondJson(out)
    }

    get("/api/works/{workId}/chapters/{number}") {
        val uid = call.userIdOrNull()
        val wid = call.pathId("workId")
        val number = call.parameters["number"]?.toIntOrNull() ?: fail(400, "invalid", "number must be an integer")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            val ch = c.one("select chapter_id, work_id, number, title, state, current_revision_id, created_by, created_at, published_at from chapters where work_id = ? and number = ?", wid, number) { rs -> chapterFromRow(rs) } ?: fail(404, "not_found", "chapter not found")
            if (!c.chapterReadable(ch, w, uid)) fail(404, "not_found", "chapter not found")
            c.chapterFullView(ch)
        }
        call.respondJson(out)
    }

    get("/api/chapters/{chapterId}") {
        val uid = call.userIdOrNull()
        val cid = call.pathId("chapterId")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.chapterReadable(ch, w, uid)) fail(404, "not_found", "chapter not found")
            c.chapterFullView(ch)
        }
        call.respondJson(out)
    }

    put("/api/chapters/{chapterId}/revisions") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val body = call.bodyJson()
        val pnode = body.get("paragraphs")
        if (pnode == null || !pnode.isArray || pnode.size() == 0) fail(400, "invalid", "paragraphs must be a non-empty array")
        val supplied = ArrayList<Pair<String?, String>>()
        val explicitIds = HashSet<String>()
        for (n in pnode) {
            if (!n.isObject) fail(400, "invalid", "each paragraph must be an object")
            val t = n.get("text")
            if (t == null || !t.isTextual) fail(400, "invalid", "paragraph text is required")
            val idNode = n.get("id")
            val id: String? = when {
                idNode == null || idNode.isNull -> null
                idNode.isTextual -> idNode.asText().takeIf { it.isNotBlank() } ?: fail(400, "invalid", "paragraph id must be non-empty")
                else -> fail(400, "invalid", "paragraph id must be a string")
            }
            if (id != null && !explicitIds.add(id)) fail(400, "duplicate_paragraph_id", "duplicate paragraph id in revision")
            supplied.add(id to t.asText())
        }
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch0 = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch0.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.canEditWork(w, uid)) fail(403, "forbidden", "owner or editor required")
            c.one("select chapter_id from chapters where chapter_id = ? for update", cid) { it.getLong(1) } ?: fail(404, "not_found", "chapter not found")
            val prevId = c.one("select revision_id from chapter_revisions where chapter_id = ? order by number desc limit 1", cid) { it.getLong(1) }
            val prev = prevId?.let { c.revisionOf(it) }
            val used = HashSet<String>(explicitIds)
            val assigned = ArrayList<Paragraph>()
            supplied.forEachIndexed { i, pair ->
                val suppliedId = pair.first
                val text = pair.second
                if (suppliedId != null) {
                    assigned.add(Paragraph(suppliedId, text))
                } else {
                    var chosen: String? = null
                    if (prev != null) {
                        val sameIdx = prev.paragraphs.getOrNull(i)
                        if (sameIdx != null && sameIdx.text == text && sameIdx.id !in used) {
                            chosen = sameIdx.id
                        } else {
                            val match = prev.paragraphs.firstOrNull { it.text == text && it.id !in used && assigned.none { a -> a.id == it.id } }
                            if (match != null) chosen = match.id
                        }
                    }
                    if (chosen == null) {
                        var candidate = "p-" + UUID.randomUUID().toString()
                        while (candidate in used) candidate = "p-" + UUID.randomUUID().toString()
                        chosen = candidate
                    }
                    val finalId: String = chosen!!
                    used.add(finalId)
                    assigned.add(Paragraph(finalId, text))
                }
            }
            val revNumber = c.one("select coalesce(max(number), 0) + 1 from chapter_revisions where chapter_id = ?", cid) { it.getInt(1) }!!
            val bodySha = paragraphsSha(assigned)
            val revId = c.one("insert into chapter_revisions(chapter_id, number, paragraphs, body_sha256, created_by, created_at) values (?,?,?::jsonb,?,?, now()) returning revision_id", cid, revNumber, paragraphsJson(assigned).toString(), bodySha, uid) { it.getLong(1) }!!
            c.exec("update chapters set current_revision_id = ? where chapter_id = ?", revId, cid)
            val currentById = assigned.associateBy { it.id }
            val visibleAnns = c.rows("select annotation_id, paragraph_id, paragraph_sha256 from annotations where chapter_id = ? and status = 'visible'", cid) { rs -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) }
            for (ann in visibleAnns) {
                val para = currentById[ann.second]
                if (para == null || paragraphSha(para.text) != ann.third) {
                    c.exec("update annotations set status = 'stale' where annotation_id = ? and status = 'visible'", ann.first)
                }
            }
            revisionView(c.revisionOf(revId)!!)
        }
        call.respondJson(201, out)
    }

    get("/api/chapters/{chapterId}/revisions/{number}") {
        val uid = call.userIdOrNull()
        val cid = call.pathId("chapterId")
        val number = call.parameters["number"]?.toIntOrNull() ?: fail(400, "invalid", "number must be an integer")
        val out = db.withConn { c ->
            c.checkOptionalUser(uid)
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.chapterReadable(ch, w, uid)) fail(404, "not_found", "chapter not found")
            val isPrivileged = uid != null && (c.collabRole(ch.workId, uid) != null || c.isModerator(uid))
            if (ch.state != "published" && !isPrivileged) fail(404, "not_found", "revision not found")
            val rev = c.one("select revision_id, chapter_id, number, paragraphs::text as paragraphs, body_sha256, created_by, created_at from chapter_revisions where chapter_id = ? and number = ?", cid, number) { rs -> revisionFromRow(rs) } ?: fail(404, "not_found", "revision not found")
            revisionView(rev)
        }
        call.respondJson(out)
    }

    post("/api/chapters/{chapterId}/publish") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch0 = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch0.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.canEditWork(w, uid)) fail(403, "forbidden", "owner or editor required")
            c.one("select chapter_id from chapters where chapter_id = ? for update", cid) { it.getLong(1) } ?: fail(404, "not_found", "chapter not found")
            val ch = c.chapterOf(cid)!!
            if (ch.state == "published") fail(409, "conflict", "chapter is already published")
            if (ch.state == "taken_down") fail(409, "conflict", "chapter is taken down")
            val revId = ch.currentRevisionId ?: fail(409, "conflict", "chapter has no revision")
            c.exec("update chapters set state = 'published', published_at = now() where chapter_id = ?", cid)
            val payload = obj(
                "work_id" to w.workId, "work_title" to w.title, "chapter_id" to cid,
                "chapter_number" to ch.number, "chapter_title" to ch.title,
                "author_id" to w.authorId, "revision_id" to revId
            )
            c.exec("insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('chapter', ?, 'chapter.published', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing", "chapter:" + cid, "chapter.published:" + cid + ":" + revId, payload.toString())
            c.chapterFullView(c.chapterOf(cid)!!)
        }
        call.respondJson(out)
    }

    post("/api/chapters/{chapterId}/unpublish") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch0 = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch0.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.canEditWork(w, uid)) fail(403, "forbidden", "owner or editor required")
            c.one("select chapter_id from chapters where chapter_id = ? for update", cid) { it.getLong(1) } ?: fail(404, "not_found", "chapter not found")
            val ch = c.chapterOf(cid)!!
            if (ch.state != "published") fail(409, "conflict", "only a published chapter can be unpublished")
            c.exec("update chapters set state = 'unpublished' where chapter_id = ?", cid)
            c.chapterFullView(c.chapterOf(cid)!!)
        }
        call.respondJson(out)
    }

    put("/api/works/{workId}/progress") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val body = call.bodyJson()
        val furthest = body.reqInt("furthest_number")
        val out = db.tx { c ->
            c.activeUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            if (furthest <= 0) fail(400, "invalid", "furthest_number must be positive")
            val maxPublished = c.one("select coalesce(max(number), 0) from chapters where work_id = ? and state = 'published'", wid) { it.getInt(1) }!!
            if (furthest > maxPublished) fail(409, "conflict", "furthest_number exceeds the latest published chapter")
            val stored = c.one("insert into read_progress(user_id, work_id, furthest_number, updated_at) values (?,?,?, now()) on conflict (user_id, work_id) do update set furthest_number = excluded.furthest_number, updated_at = now() where excluded.furthest_number >= read_progress.furthest_number returning furthest_number", uid, wid, furthest) { it.getInt(1) } ?: fail(409, "conflict", "progress cannot decrease")
            obj("work_id" to wid, "furthest_number" to stored)
        }
        call.respondJson(out)
    }

    get("/api/works/{workId}/progress") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            obj("work_id" to wid, "furthest_number" to c.progressOf(uid, wid))
        }
        call.respondJson(out)
    }

    delete("/api/chapters/{chapterId}") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            val w = c.workOf(ch.workId) ?: fail(404, "not_found", "chapter not found")
            if (!c.canEditWork(w, uid)) fail(403, "forbidden", "owner or editor required")
            if (ch.state == "published") fail(409, "conflict", "published chapters cannot be deleted")
            c.exec("delete from chapters where chapter_id = ?", cid)
            obj("deleted" to true, "chapter_id" to cid)
        }
        call.respondJson(out)
    }
}
