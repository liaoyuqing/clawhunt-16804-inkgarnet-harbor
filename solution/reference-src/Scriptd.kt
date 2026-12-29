package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import java.security.SecureRandom
import java.sql.Connection

const val TS_SQL = "'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'"

fun rowWork(c: Connection, workId: Long): ObjectNode? = c.one(
    "select work_id, slug, title, author_id, visibility, status, takedown_state, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at from works where work_id = ?",
    workId
) { rs ->
    obj(
        "work_id" to rs.getLong("work_id"),
        "slug" to rs.getString("slug"),
        "title" to rs.getString("title"),
        "author_id" to rs.getLong("author_id"),
        "visibility" to rs.getString("visibility"),
        "status" to rs.getString("status"),
        "takedown_state" to rs.getString("takedown_state"),
        "created_at" to rs.getString("created_at")
    )
}

fun cRole(c: Connection, workId: Long, uid: Long): String? =
    c.one("select role from collaborators where work_id = ? and user_id = ?", workId, uid) { it.getString(1) }

fun userBrief(c: Connection, uid: Long): ObjectNode {
    val row = c.one("select handle, display_name, status from users where user_id = ?", uid) { rs ->
        Triple(rs.getString(1), rs.getString(2), rs.getString(3))
    }
    if (row == null || row.third == "deleted") return obj("id" to uid, "display_name" to "已注销读者", "deleted" to true)
    return obj("id" to uid, "handle" to row.first, "display_name" to row.second, "deleted" to false)
}

fun blockedEither(c: Connection, a: Long?, b: Long?): Boolean {
    if (a == null || b == null) return false
    return c.one(
        "select 1 from blocks where (blocker_id = ? and blocked_id = ?) or (blocker_id = ? and blocked_id = ?) limit 1",
        a, b, b, a
    ) { it.getInt(1) } != null
}

fun progressOf(c: Connection, uid: Long?, workId: Long): Int {
    if (uid == null) return 0
    return c.one("select furthest_number from read_progress where user_id = ? and work_id = ?", uid, workId) { it.getInt(1) } ?: 0
}

fun workReadableBy(c: Connection, workId: Long, uid: Long?): Boolean {
    val w = rowWork(c, workId) ?: return false
    if (w.get("takedown_state").asText() == "taken_down") return uid != null && c.isModerator(uid)
    if (w.get("visibility").asText() == "private") return uid != null && cRole(c, workId, uid) != null
    return true
}

fun requireWorkReadable(c: Connection, workId: Long, uid: Long?): ObjectNode {
    val w = rowWork(c, workId) ?: fail(404, "not_found", "work not found")
    if (w.get("takedown_state").asText() == "taken_down") {
        if (uid != null && c.isModerator(uid)) return w
        fail(404, "not_found", "work not found")
    }
    if (w.get("visibility").asText() == "private") {
        if (uid == null || cRole(c, workId, uid) == null) fail(404, "not_found", "work not found")
    }
    return w
}

fun chapterRow(c: Connection, chapterId: Long): ObjectNode? = c.one(
    "select chapter_id, work_id, number, title, state, current_revision_id, created_by, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at, to_char(published_at at time zone 'UTC',$TS_SQL) as published_at from chapters where chapter_id = ?",
    chapterId
) { rs ->
    val cur = rs.getLong("current_revision_id").let { if (rs.wasNull()) null else it }
    obj(
        "chapter_id" to rs.getLong("chapter_id"),
        "work_id" to rs.getLong("work_id"),
        "number" to rs.getInt("number"),
        "title" to rs.getString("title"),
        "state" to rs.getString("state"),
        "current_revision_id" to cur,
        "created_by" to rs.getLong("created_by"),
        "created_at" to rs.getString("created_at"),
        "published_at" to rs.getString("published_at")
    )
}

fun chapterReadable(c: Connection, ch: ObjectNode, uid: Long?): Boolean {
    val work = rowWork(c, ch.get("work_id").asLong()) ?: return false
    if (work.get("takedown_state").asText() == "taken_down") return uid != null && c.isModerator(uid)
    if (work.get("visibility").asText() == "private") {
        if (uid == null || cRole(c, work.get("work_id").asLong(), uid) == null) return false
    }
    if (ch.get("state").asText() == "published") return true
    if (uid == null) return false
    return cRole(c, work.get("work_id").asLong(), uid) != null || c.isModerator(uid)
}

fun revisionRow(c: Connection, revisionId: Long): ObjectNode? = c.one(
    "select revision_id, chapter_id, number, paragraphs::text as paragraphs, body_sha256, created_by, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at from chapter_revisions where revision_id = ?",
    revisionId
) { rs ->
    obj(
        "revision_id" to rs.getLong("revision_id"),
        "chapter_id" to rs.getLong("chapter_id"),
        "number" to rs.getInt("number"),
        "paragraphs" to J.readTree(rs.getString("paragraphs")),
        "body_sha256" to rs.getString("body_sha256"),
        "created_by" to rs.getLong("created_by"),
        "created_at" to rs.getString("created_at")
    )
}

fun chapterView(c: Connection, ch: ObjectNode): ObjectNode {
    val out = ch.deepCopy()
    val cur = ch.get("current_revision_id")
    if (cur != null && !cur.isNull) {
        val rev = revisionRow(c, cur.asLong())
        if (rev != null) out.set<JsonNode>("current_revision", rev)
    }
    return out
}

fun chapterRetrievable(c: Connection, workId: Long, number: Int): Boolean =
    c.one("select 1 from chapters where work_id = ? and number = ? and state = 'published'", workId, number) { it.getInt(1) } != null

fun generateToken(): String {
    val bytes = ByteArray(24)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

fun Route.scriptdRoutes(cfg: Config, db: Db) {
    post("/api/works") {
        val uid = call.userId()
        val body = call.bodyJson()
        val out = db.tx { c -> c.activeUser(uid); createWork(c, uid, body) }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    get("/api/works/{workId}") {
        val uid = call.userIdOrNull()
        val workId = call.pathId("workId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val w = requireWorkReadable(c, workId, uid)
            val view = w.deepCopy()
            val collabs = c.rows(
                "select u.user_id, u.handle, co.role from collaborators co join users u on u.user_id = co.user_id where co.work_id = ? order by u.user_id",
                workId
            ) { rs -> obj("id" to rs.getLong(1), "handle" to rs.getString(2), "role" to rs.getString(3)) }
            view.set<JsonNode>("collaborators", arr(collabs))
            view
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/works/{workId}/invites") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            if (rowWork(c, workId) == null) fail(404, "not_found", "work not found")
            if (cRole(c, workId, uid) != "owner") fail(403, "forbidden", "owner only")
            val role = body.reqText("role")
            if (role != "editor" && role != "annotator") fail(400, "invalid_role", "role must be editor or annotator")
            val handle = body.reqText("handle").lowercase()
            val ttl = body.optLong("ttl_seconds") ?: 3600L
            if (ttl <= 0) fail(400, "invalid", "ttl_seconds must be positive")
            c.one("select user_id from users where lower(handle) = ? and status = 'active'", handle) { it.getLong(1) }
                ?: fail(404, "invitee_not_found", "invitee handle does not exist")
            val token = generateToken()
            val hash = sha256Hex(token)
            val inviteId = c.one(
                "insert into invites(work_id, inviter_id, invitee_handle, role, token_hash, expires_at, created_at) values (?,?,?,?,?, now() + (? * interval '1 second'), now()) returning invite_id",
                workId, uid, handle, role, hash, ttl
            ) { it.getLong(1) }!!
            val expires = c.one("select to_char(expires_at at time zone 'UTC',$TS_SQL) from invites where invite_id = ?", inviteId) { it.getString(1) }
            obj("invite_id" to inviteId, "token" to token, "role" to role, "invitee_handle" to handle, "expires_at" to expires)
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    post("/api/invites/{inviteId}/accept") {
        val uid = call.userId()
        val inviteId = call.pathId("inviteId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            val user = c.activeUser(uid)
            val inv = c.one(
                "select invite_id, work_id, invitee_handle, role, token_hash, revoked_at is not null as revoked, accepted_at is not null as accepted, (expires_at <= now()) as expired from invites where invite_id = ?",
                inviteId
            ) { rs ->
                obj(
                    "work_id" to rs.getLong("work_id"),
                    "invitee_handle" to rs.getString("invitee_handle"),
                    "role" to rs.getString("role"),
                    "token_hash" to rs.getString("token_hash"),
                    "revoked" to rs.getBoolean("revoked"),
                    "accepted" to rs.getBoolean("accepted"),
                    "expired" to rs.getBoolean("expired")
                )
            } ?: fail(404, "not_found", "invite not found")
            if (inv.get("revoked").asBoolean()) fail(410, "invite_revoked", "invite was revoked")
            if (inv.get("accepted").asBoolean()) fail(409, "invite_used", "invite was already accepted")
            if (inv.get("expired").asBoolean()) fail(410, "invite_expired", "invite has expired")
            if (inv.get("token_hash").asText() != sha256Hex(body.reqText("token"))) fail(403, "invalid_token", "token does not match")
            if (inv.get("invitee_handle").asText() != user.get("handle").asText().lowercase()) fail(403, "wrong_invitee", "invite belongs to another account")
            c.exec("update invites set accepted_at = now() where invite_id = ? and accepted_at is null", inviteId)
            c.exec(
                "insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?,?,?,now()) on conflict (work_id, user_id) do nothing",
                inv.get("work_id").asLong(), uid, inv.get("role").asText(), uid
            )
            obj("accepted" to true, "work_id" to inv.get("work_id"), "role" to inv.get("role"))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/invites/{inviteId}/revoke") {
        val uid = call.userId()
        val inviteId = call.pathId("inviteId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val inv = c.one("select work_id, accepted_at is not null as accepted from invites where invite_id = ?", inviteId) { rs ->
                Pair(rs.getLong("work_id"), rs.getBoolean("accepted"))
            } ?: fail(404, "not_found", "invite not found")
            if (cRole(c, inv.first, uid) != "owner") fail(403, "forbidden", "owner only")
            if (inv.second) fail(409, "invite_used", "invite was already accepted")
            c.exec("update invites set revoked_at = now() where invite_id = ? and revoked_at is null", inviteId)
            obj("revoked" to true, "invite_id" to inviteId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/works/{workId}/chapters") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            if (rowWork(c, workId) == null) fail(404, "not_found", "work not found")
            val role = cRole(c, workId, uid)
            if (role != "owner" && role != "editor") fail(403, "forbidden", "editor or owner required")
            val number = body.reqInt("number")
            if (number <= 0) fail(400, "invalid", "chapter number must be positive")
            val title = body.reqText("title")
            val existing = c.one("select chapter_id from chapters where work_id = ? and number = ?", workId, number) { it.getLong(1) }
            if (existing != null) fail(409, "chapter_number_taken", "chapter number already exists in this work")
            val id = c.one(
                "insert into chapters(work_id, number, title, state, created_by, created_at) values (?,?,?,'draft',?,now()) returning chapter_id",
                workId, number, title, uid
            ) { it.getLong(1) }!!
            chapterView(c, chapterRow(c, id)!!)
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    get("/api/works/{workId}/chapters") {
        val uid = call.userIdOrNull()
        val workId = call.pathId("workId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            requireWorkReadable(c, workId, uid)
            val privileged = uid != null && (cRole(c, workId, uid) != null || c.isModerator(uid))
            val list = c.rows(
                "select chapter_id, number, title, state, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at, to_char(published_at at time zone 'UTC',$TS_SQL) as published_at from chapters where work_id = ? order by number asc",
                workId
            ) { rs ->
                obj(
                    "chapter_id" to rs.getLong("chapter_id"),
                    "number" to rs.getInt("number"),
                    "title" to rs.getString("title"),
                    "state" to rs.getString("state"),
                    "created_at" to rs.getString("created_at"),
                    "published_at" to rs.getString("published_at")
                )
            }.filter { privileged || it.get("state").asText() == "published" }
            obj("work_id" to workId, "chapters" to arr(list))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/works/{workId}/chapters/{number}") {
        val uid = call.userIdOrNull()
        val workId = call.pathId("workId")
        val number = call.parameters["number"]?.toIntOrNull() ?: fail(400, "invalid", "number must be an integer")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val ch = c.one("select chapter_id from chapters where work_id = ? and number = ?", workId, number) { it.getLong(1) }
                ?: fail(404, "not_found", "chapter not found")
            chapterById(c, ch, uid)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/chapters/{chapterId}") {
        val uid = call.userIdOrNull()
        val chapterId = call.pathId("chapterId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            chapterById(c, chapterId, uid)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    put("/api/chapters/{chapterId}/revisions") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            appendRevision(c, uid, chapterId, body)
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    get("/api/chapters/{chapterId}/revisions/{number}") {
        val uid = call.userIdOrNull()
        val chapterId = call.pathId("chapterId")
        val number = call.parameters["number"]?.toIntOrNull() ?: fail(400, "invalid", "number must be an integer")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            if (!chapterReadable(c, ch, uid)) fail(404, "not_found", "chapter not found")
            val rev = c.one("select revision_id from chapter_revisions where chapter_id = ? and number = ?", chapterId, number) { it.getLong(1) }
                ?: fail(404, "not_found", "revision not found")
            revisionRow(c, rev)!!
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/chapters/{chapterId}/publish") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            val role = cRole(c, ch.get("work_id").asLong(), uid)
            if (role != "owner" && role != "editor") fail(403, "forbidden", "editor or owner required")
            val revId = ch.get("current_revision_id")
            if (revId == null || revId.isNull) fail(409, "no_revision", "chapter has no revision")
            if (ch.get("state").asText() == "published") fail(409, "already_published", "chapter is already published")
            c.exec("update chapters set state = 'published', published_at = now() where chapter_id = ?", chapterId)
            val revNo = c.one("select number from chapter_revisions where revision_id = ?", revId.asLong()) { it.getInt(1) } ?: 0
            val work = rowWork(c, ch.get("work_id").asLong())!!
            val payload = obj(
                "work_id" to work.get("work_id"),
                "work_title" to work.get("title"),
                "chapter_id" to chapterId,
                "chapter_number" to ch.get("number"),
                "chapter_title" to ch.get("title"),
                "author_id" to work.get("author_id"),
                "revision_id" to revId.asLong()
            )
            val dedupe = "chapter.published:" + chapterId + ":" + revId.asLong()
            c.exec(
                "insert into outbox(aggregate_type, aggregate_key, event_type, dedupe_key, payload, created_at) values ('chapter', ?, 'chapter.published', ?, ?::jsonb, now()) on conflict (dedupe_key) do nothing",
                "chapter:" + chapterId, dedupe, payload.toString()
            )
            chapterView(c, chapterRow(c, chapterId)!!)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/chapters/{chapterId}/unpublish") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            val role = cRole(c, ch.get("work_id").asLong(), uid)
            if (role != "owner" && role != "editor") fail(403, "forbidden", "editor or owner required")
            if (ch.get("state").asText() != "published") fail(409, "not_published", "chapter is not published")
            c.exec("update chapters set state = 'unpublished' where chapter_id = ?", chapterId)
            chapterView(c, chapterRow(c, chapterId)!!)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    put("/api/works/{workId}/progress") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            requireWorkReadable(c, workId, uid)
            val n = body.reqInt("furthest_number")
            if (n <= 0) fail(400, "invalid", "furthest_number must be positive")
            val maxPublished = c.one("select coalesce(max(number), 0) from chapters where work_id = ? and state = 'published'", workId) { it.getInt(1) } ?: 0
            if (n > maxPublished) fail(409, "chapter_not_published", "furthest_number exceeds the latest published chapter")
            val cur = progressOf(c, uid, workId)
            if (n < cur) fail(409, "progress_regression", "reading progress cannot go backwards")
            c.exec(
                "insert into read_progress(user_id, work_id, furthest_number, updated_at) values (?,?,?,now()) on conflict (user_id, work_id) do update set furthest_number = greatest(read_progress.furthest_number, excluded.furthest_number), updated_at = now()",
                uid, workId, n
            )
            obj("work_id" to workId, "furthest_number" to maxOf(cur, n))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/works/{workId}/progress") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            requireWorkReadable(c, workId, uid)
            obj("work_id" to workId, "furthest_number" to progressOf(c, uid, workId))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/chapters/{chapterId}") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            val role = cRole(c, ch.get("work_id").asLong(), uid)
            if (role != "owner" && role != "editor") fail(403, "forbidden", "editor or owner required")
            if (ch.get("state").asText() == "published") fail(409, "published_chapter", "unpublish the chapter before deleting it")
            c.exec("delete from chapter_revisions where chapter_id = ?", chapterId)
            c.exec("delete from chapters where chapter_id = ?", chapterId)
            obj("deleted" to true, "chapter_id" to chapterId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }
}

fun createWork(c: Connection, uid: Long, body: JsonNode): ObjectNode {
    val slug = body.reqText("slug")
    val title = body.reqText("title")
    val visibility = body.optText("visibility") ?: "public"
    if (visibility != "public" && visibility != "private") fail(400, "invalid", "visibility must be public or private")
    if (c.one("select 1 from works where slug = ?", slug) { it.getInt(1) } != null) fail(409, "slug_taken", "slug already exists")
    val status = body.optText("status") ?: "ongoing"
    val id = c.one(
        "insert into works(slug, title, author_id, visibility, status, takedown_state, created_at) values (?,?,?,?,?,'active',now()) returning work_id",
        slug, title, uid, visibility, status
    ) { it.getLong(1) }!!
    c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?,'owner',?,now())", id, uid, uid)
    return rowWork(c, id)!!
}

fun chapterById(c: Connection, chapterId: Long, uid: Long?): ObjectNode {
    val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
    if (!chapterReadable(c, ch, uid)) fail(404, "not_found", "chapter not found")
    return chapterView(c, ch)
}

fun appendRevision(c: Connection, uid: Long, chapterId: Long, body: JsonNode): ObjectNode {
    val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
    val workId = ch.get("work_id").asLong()
    val role = cRole(c, workId, uid)
    if (role != "owner" && role != "editor") fail(403, "forbidden", "editor or owner required")
    val input = body.get("paragraphs")
    if (input == null || !input.isArray || input.size() == 0) fail(400, "invalid", "paragraphs must be a non-empty array")
    val prevRev = ch.get("current_revision_id")
    val prev: ArrayNode? = if (prevRev != null && !prevRev.isNull) {
        val p = c.one("select paragraphs::text from chapter_revisions where revision_id = ?", prevRev.asLong()) { it.getString(1) }
        if (p == null) null else J.readTree(p) as ArrayNode
    } else null
    val prevSha = HashMap<String, String>()
    prev?.forEach { node -> prevSha[node.get("id").asText()] = sha256Hex(node.get("text").asText()) }
    val used = HashSet<String>()
    val outParas = J.createArrayNode()
    for (node in input) {
        val text = node.reqText("text")
        var id = node.optText("id")
        if (id == null) {
            id = "p-" + generateToken().substring(0, 12)
        }
        if (id in used) fail(400, "duplicate_paragraph_id", "paragraph ids must be unique within a revision")
        used.add(id)
        outParas.add(obj("id" to id, "text" to text))
    }
    c.one("select pg_advisory_xact_lock(7701, ?)", chapterId.toInt()) { it.getObject(1) }
    val next = c.one("select coalesce(max(number), 0) + 1 from chapter_revisions where chapter_id = ?", chapterId) { it.getInt(1) }!!
    val sha = sha256Hex(canonical(outParas))
    val revId = c.one(
        "insert into chapter_revisions(chapter_id, number, paragraphs, body_sha256, created_by, created_at) values (?,?,?::jsonb,?,?,now()) returning revision_id",
        chapterId, next, outParas.toString(), sha, uid
    ) { it.getLong(1) }!!
    c.exec("update chapters set current_revision_id = ? where chapter_id = ?", revId, chapterId)
    val newSha = HashMap<String, String>()
    outParas.forEach { node -> newSha[node.get("id").asText()] = sha256Hex(node.get("text").asText()) }
    val annotations = c.rows("select annotation_id, paragraph_id, paragraph_sha256 from annotations where chapter_id = ? and status = 'visible'", chapterId) { Triple(it.getLong(1), it.getString(2), it.getString(3)) }
    for (a in annotations) {
        val current = newSha[a.second]
        if (current == null || current != a.third) {
            c.exec("update annotations set status = 'stale' where annotation_id = ?", a.first)
        }
    }
    return revisionRow(c, revId)!!
}
