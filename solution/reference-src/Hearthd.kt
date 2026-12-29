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
import java.sql.Connection

fun notificationRow(c: Connection, id: Long): ObjectNode? = c.one(
    "select notification_id, user_id, kind, payload::text as payload, dedupe_key, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at, to_char(read_at at time zone 'UTC',$TS_SQL) as read_at from notifications where notification_id = ?",
    id
) { rs ->
    obj(
        "notification_id" to rs.getLong("notification_id"),
        "user_id" to rs.getLong("user_id"),
        "kind" to rs.getString("kind"),
        "payload" to rs.getString("payload"),
        "dedupe_key" to rs.getString("dedupe_key"),
        "created_at" to rs.getString("created_at"),
        "read_at" to rs.getString("read_at")
    )
}

fun notificationView(c: Connection, row: ObjectNode, uid: Long): ObjectNode {
    val kind = row.get("kind").asText()
    val payload = J.readTree(row.get("payload").asText())
    var hidden = false
    if (kind == "annotation.created" || kind == "reply.created") {
        val workId = payload.get("work_id")?.asLong() ?: 0L
        val chapterNumber = payload.get("chapter_number")?.asInt() ?: 0
        if (progressOf(c, uid, workId) < chapterNumber) {
            hidden = true
            val redacted = obj(
                "work_id" to workId,
                "work_title" to payload.get("work_title")?.asText(),
                "chapter_id" to payload.get("chapter_id"),
                "chapter_number" to chapterNumber,
                "preview_hidden" to true
            )
            return obj(
                "id" to row.get("notification_id"),
                "kind" to kind,
                "payload" to redacted,
                "preview_hidden" to true,
                "read_at" to row.get("read_at"),
                "created_at" to row.get("created_at")
            )
        }
    }
    return obj(
        "id" to row.get("notification_id"),
        "kind" to kind,
        "payload" to payload,
        "preview_hidden" to hidden,
        "read_at" to row.get("read_at"),
        "created_at" to row.get("created_at")
    )
}

fun requireModerator(c: Connection, uid: Long) {
    c.activeUser(uid)
    if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
}

fun Route.hearthdRoutes(cfg: Config, db: Db) {
    post("/api/users/{targetId}/follow") {
        val uid = call.userId()
        val targetId = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (uid == targetId) fail(400, "self_follow", "cannot follow yourself")
            val status = c.one("select status from users where user_id = ?", targetId) { it.getString(1) } ?: fail(404, "not_found", "user not found")
            if (status != "active") fail(404, "not_found", "user not found")
            if (blockedEither(c, uid, targetId)) fail(403, "blocked", "follow is blocked")
            c.exec("insert into follows(follower_id, followee_id, created_at) values (?,?,now()) on conflict (follower_id, followee_id) do nothing", uid, targetId)
            obj("following" to true, "followee_id" to targetId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/users/{targetId}/follow") {
        val uid = call.userId()
        val targetId = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.exec("delete from follows where follower_id = ? and followee_id = ?", uid, targetId)
            obj("following" to false, "followee_id" to targetId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/users/{userId}/stats") {
        val uid = call.userIdOrNull()
        val userId = call.pathId("userId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            c.one("select status from users where user_id = ?", userId) { it.getString(1) } ?: fail(404, "not_found", "user not found")
            val followers = c.one("select count(*) from follows where followee_id = ?", userId) { it.getInt(1) } ?: 0
            val following = c.one("select count(*) from follows where follower_id = ?", userId) { it.getInt(1) } ?: 0
            obj("user_id" to userId, "followers" to followers, "following" to following)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/users/{userId}") {
        val uid = call.userIdOrNull()
        val userId = call.pathId("userId")
        val out = db.withConn { c ->
            if (uid != null) c.activeUser(uid)
            val row = c.one(
                "select user_id, handle, display_name, bio, status, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at from users where user_id = ?",
                userId
            ) { rs ->
                obj(
                    "user_id" to rs.getLong("user_id"),
                    "handle" to rs.getString("handle"),
                    "display_name" to rs.getString("display_name"),
                    "bio" to rs.getString("bio"),
                    "status" to rs.getString("status"),
                    "created_at" to rs.getString("created_at")
                )
            } ?: fail(404, "not_found", "user not found")
            if (row.get("status").asText() == "deleted") {
                return@withConn obj("user_id" to userId, "handle" to null, "display_name" to "已注销读者", "bio" to null, "deleted" to true, "created_at" to row.get("created_at"))
            }
            obj("user_id" to userId, "handle" to row.get("handle"), "display_name" to row.get("display_name"), "bio" to row.get("bio"), "deleted" to false, "created_at" to row.get("created_at"))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/works/{workId}/bookmark") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val out = db.tx { c ->
            c.activeUser(uid)
            requireWorkReadable(c, workId, uid)
            c.exec("insert into bookmarks(user_id, work_id, created_at) values (?,?,now()) on conflict (user_id, work_id) do nothing", uid, workId)
            obj("bookmarked" to true, "work_id" to workId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/works/{workId}/bookmark") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.exec("delete from bookmarks where user_id = ? and work_id = ?", uid, workId)
            obj("bookmarked" to false, "work_id" to workId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/users/me/bookmarks") {
        val uid = call.userId()
        val out = db.withConn { c ->
            c.activeUser(uid)
            val works = c.rows("select work_id from bookmarks where user_id = ? order by work_id asc", uid) { it.getLong(1) }
                .filter { workReadableBy(c, it, uid) }
                .mapNotNull { rowWork(c, it) }
            obj("bookmarks" to arr(works))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/users/{targetId}/block") {
        val uid = call.userId()
        val targetId = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (uid == targetId) fail(400, "invalid", "cannot block yourself")
            c.one("select status from users where user_id = ?", targetId) { it.getString(1) } ?: fail(404, "not_found", "user not found")
            c.exec("insert into blocks(blocker_id, blocked_id, created_at) values (?,?,now()) on conflict (blocker_id, blocked_id) do nothing", uid, targetId)
            c.exec("delete from follows where (follower_id = ? and followee_id = ?) or (follower_id = ? and followee_id = ?)", uid, targetId, targetId, uid)
            obj("blocked" to true, "user_id" to targetId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/users/{targetId}/block") {
        val uid = call.userId()
        val targetId = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.exec("delete from blocks where blocker_id = ? and blocked_id = ?", uid, targetId)
            obj("blocked" to false, "user_id" to targetId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/notifications") {
        val uid = call.userId()
        val out = db.withConn { c ->
            c.activeUser(uid)
            val rows = c.rows(
                "select notification_id, user_id, kind, payload::text as payload, dedupe_key, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at, to_char(read_at at time zone 'UTC',$TS_SQL) as read_at from notifications where user_id = ? order by notification_id desc limit 100",
                uid
            ) { rs ->
                obj(
                    "notification_id" to rs.getLong("notification_id"),
                    "user_id" to rs.getLong("user_id"),
                    "kind" to rs.getString("kind"),
                    "payload" to rs.getString("payload"),
                    "dedupe_key" to rs.getString("dedupe_key"),
                    "created_at" to rs.getString("created_at"),
                    "read_at" to rs.getString("read_at")
                )
            }
            obj("notifications" to arr(rows.map { notificationView(c, it, uid) }))
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/notifications/{notificationId}") {
        val uid = call.userId()
        val notificationId = call.pathId("notificationId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            val row = notificationRow(c, notificationId) ?: fail(404, "not_found", "notification not found")
            if (row.get("user_id").asLong() != uid) fail(404, "not_found", "notification not found")
            notificationView(c, row, uid)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/notifications/{notificationId}/read") {
        val uid = call.userId()
        val notificationId = call.pathId("notificationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val n = c.exec("update notifications set read_at = coalesce(read_at, now()) where notification_id = ? and user_id = ?", notificationId, uid)
            if (n == 0) fail(404, "not_found", "notification not found")
            obj("read" to true, "notification_id" to notificationId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/moderation/works/{workId}/takedown") {
        val uid = call.userId()
        val workId = call.pathId("workId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            requireModerator(c, uid)
            val w = rowWork(c, workId) ?: fail(404, "not_found", "work not found")
            if (w.get("takedown_state").asText() == "taken_down") fail(409, "already_taken_down", "work is already taken down")
            c.exec("update works set takedown_state = 'taken_down' where work_id = ?", workId)
            val seq = c.appendAudit(uid, "work.takedown", "work", workId.toString(), obj("reason" to (body.optText("reason") ?: "")))
            obj("state" to "taken_down", "audit_seq" to seq)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/moderation/chapters/{chapterId}/takedown") {
        val uid = call.userId()
        val chapterId = call.pathId("chapterId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            requireModerator(c, uid)
            val ch = chapterRow(c, chapterId) ?: fail(404, "not_found", "chapter not found")
            if (ch.get("state").asText() == "taken_down") fail(409, "already_taken_down", "chapter is already taken down")
            c.exec("update chapters set state = 'taken_down' where chapter_id = ?", chapterId)
            val seq = c.appendAudit(uid, "chapter.takedown", "chapter", chapterId.toString(), obj("reason" to (body.optText("reason") ?: "")))
            obj("state" to "taken_down", "audit_seq" to seq)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    post("/api/appeals") {
        val uid = call.userId()
        val body = call.bodyJson()
        val out = db.tx { c ->
            c.activeUser(uid)
            val targetType = body.reqText("target_type")
            if (targetType != "work" && targetType != "chapter") fail(400, "invalid", "target_type must be work or chapter")
            val targetId = body.optLong("target_id") ?: fail(400, "invalid", "target_id is required")
            val reason = body.reqText("reason")
            val workId = if (targetType == "work") targetId else {
                val ch = chapterRow(c, targetId) ?: fail(404, "not_found", "chapter not found")
                ch.get("work_id").asLong()
            }
            val work = rowWork(c, workId) ?: fail(404, "not_found", "work not found")
            if (work.get("author_id").asLong() != uid && cRole(c, workId, uid) != "owner") fail(403, "forbidden", "only the work owner can appeal")
            val appealId = c.one(
                "insert into appeals(target_type, target_id, appellant_id, reason, status, created_at) values (?,?,?,?,'open',now()) returning appeal_id",
                targetType, targetId, uid, reason
            ) { it.getLong(1) }!!
            val seq = c.appendAudit(uid, "appeal.created", targetType, targetId.toString(), obj("appeal_id" to appealId, "reason" to reason))
            obj("appeal_id" to appealId, "status" to "open", "audit_seq" to seq)
        }
        call.respondText(out.toString(), ContentType.Application.Json, HttpStatusCode.Created)
    }

    post("/api/appeals/{appealId}/decide") {
        val uid = call.userId()
        val appealId = call.pathId("appealId")
        val body = call.bodyJson()
        val out = db.tx { c ->
            requireModerator(c, uid)
            val outcome = body.reqText("outcome")
            if (outcome != "upheld" && outcome != "reversed") fail(400, "invalid", "outcome must be upheld or reversed")
            val a = c.one("select target_type, target_id, status from appeals where appeal_id = ?", appealId) { rs ->
                Triple(rs.getString("target_type"), rs.getLong("target_id"), rs.getString("status"))
            } ?: fail(404, "not_found", "appeal not found")
            if (a.third != "open") fail(409, "already_decided", "appeal was already decided")
            if (outcome == "reversed") {
                if (a.first == "work") c.exec("update works set takedown_state = 'active' where work_id = ?", a.second)
                else c.exec("update chapters set state = 'published' where chapter_id = ?", a.second)
            }
            c.exec("update appeals set status = ?, decided_by = ?, decided_at = now() where appeal_id = ?", outcome, uid, appealId)
            val seq = c.appendAudit(uid, "appeal." + outcome, a.first, a.second.toString(), obj("appeal_id" to appealId, "outcome" to outcome))
            obj("appeal_id" to appealId, "status" to outcome, "audit_seq" to seq)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/audit/verify") {
        val uid = call.userId()
        val out = db.withConn { c ->
            requireModerator(c, uid)
            val rows = c.rows(
                "select seq, actor_id, action, target_type, target_id, payload::text as payload, prev_hash, hash from audit_log order by seq asc"
            ) { rs ->
                val actor = rs.getLong("actor_id").let { if (rs.wasNull()) null else it }
                obj(
                    "seq" to rs.getLong("seq"),
                    "actor_id" to actor,
                    "action" to rs.getString("action"),
                    "target_type" to rs.getString("target_type"),
                    "target_id" to rs.getString("target_id"),
                    "payload" to rs.getString("payload"),
                    "prev_hash" to rs.getString("prev_hash"),
                    "hash" to rs.getString("hash")
                )
            }
            var prev = "0".repeat(64)
            var ok = true
            var brokenAt: Long? = null
            for (r in rows) {
                val seq = r.get("seq").asLong()
                val actor = if (r.get("actor_id").isNull) "0" else r.get("actor_id").asLong().toString()
                val compact = canonical(J.readTree(r.get("payload").asText()))
                val material = prev + "|" + seq + "|" + actor + "|" + r.get("action").asText() + "|" + r.get("target_type").asText() + "|" + r.get("target_id").asText() + "|" + compact
                val expected = sha256Hex(material)
                if (r.get("prev_hash").asText() != prev || r.get("hash").asText() != expected) {
                    ok = false
                    brokenAt = seq
                    break
                }
                prev = r.get("hash").asText()
            }
            obj("ok" to ok, "length" to rows.size, "broken_at" to brokenAt)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/users/me/export") {
        val uid = call.userId()
        val out = db.withConn { c -> exportUser(c, uid, uid) }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    get("/api/users/{userId}/export") {
        val uid = call.userId()
        val targetId = call.pathId("userId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            if (targetId != uid) fail(403, "forbidden", "only the account owner can export this profile")
            exportUser(c, uid, targetId)
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }

    delete("/api/users/me") {
        val uid = call.userId()
        val out = db.tx { c ->
            c.activeUser(uid)
            val newHandle = "deleted-" + uid
            c.exec("update users set handle = ?, display_name = '已注销读者', email = null, bio = null, status = 'deleted' where user_id = ?", newHandle, uid)
            c.exec("delete from notifications where user_id = ?", uid)
            c.exec("delete from bookmarks where user_id = ?", uid)
            c.exec("delete from follows where follower_id = ? or followee_id = ?", uid, uid)
            c.exec("delete from annotation_likes where user_id = ?", uid)
            c.exec("delete from read_progress where user_id = ?", uid)
            c.appendAudit(uid, "account.deleted", "user", uid.toString(), obj())
            obj("status" to "deleted")
        }
        call.respondText(out.toString(), ContentType.Application.Json)
    }
}

fun exportUser(c: Connection, uid: Long, targetId: Long): ObjectNode {
    val u = c.one(
        "select user_id, handle, display_name, email, bio, role, status, to_char(created_at at time zone 'UTC',$TS_SQL) as created_at from users where user_id = ?",
        targetId
    ) { rs ->
        obj(
            "user_id" to rs.getLong("user_id"),
            "handle" to rs.getString("handle"),
            "display_name" to rs.getString("display_name"),
            "email" to rs.getString("email"),
            "bio" to rs.getString("bio"),
            "role" to rs.getString("role"),
            "status" to rs.getString("status"),
            "created_at" to rs.getString("created_at")
        )
    } ?: fail(404, "not_found", "user not found")
    if (u.get("status").asText() == "deleted") fail(410, "account_deleted", "account was deleted")
    val works = c.rows("select work_id, slug, title, visibility from works where author_id = ? order by work_id asc", targetId) { rs ->
        obj("work_id" to rs.getLong(1), "slug" to rs.getString(2), "title" to rs.getString(3), "visibility" to rs.getString(4))
    }
    val annotations = c.rows("select annotation_id, chapter_id, paragraph_id, start_grapheme, end_grapheme, quote, body, status from annotations where author_id = ? order by annotation_id asc", targetId) { rs ->
        obj(
            "annotation_id" to rs.getLong(1), "chapter_id" to rs.getLong(2), "paragraph_id" to rs.getString(3),
            "start_grapheme" to rs.getInt(4), "end_grapheme" to rs.getInt(5), "quote" to rs.getString(6),
            "body" to rs.getString(7), "status" to rs.getString(8)
        )
    }
    val replies = c.rows("select reply_id, annotation_id, parent_id, body, status from annotation_replies where author_id = ? order by reply_id asc", targetId) { rs ->
        val parent = rs.getLong(3).let { if (rs.wasNull()) null else it }
        obj("reply_id" to rs.getLong(1), "annotation_id" to rs.getLong(2), "parent_id" to parent, "body" to rs.getString(4), "status" to rs.getString(5))
    }
    val bookmarks = c.rows("select work_id from bookmarks where user_id = ? order by work_id asc", targetId) { it.getLong(1) }
    val follows = c.rows("select followee_id from follows where follower_id = ? order by followee_id asc", targetId) { it.getLong(1) }
    val likes = c.rows("select annotation_id from annotation_likes where user_id = ? order by annotation_id asc", targetId) { it.getLong(1) }
    val exportedAt = c.one("select to_char(now() at time zone 'UTC',$TS_SQL)") { it.getString(1) }
    return obj(
        "exported_at" to exportedAt,
        "profile" to u,
        "works" to arr(works),
        "annotations" to arr(annotations),
        "replies" to arr(replies),
        "bookmarks" to arr(bookmarks),
        "follows" to arr(follows),
        "likes" to arr(likes)
    )
}
