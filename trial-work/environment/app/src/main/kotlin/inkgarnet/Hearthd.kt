package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.sql.Connection
import java.time.Instant

data class NotifRow(val id: Long, val kind: String, val payload: String, val readAt: String?, val createdAt: String?)
data class AuditRow(val seq: Long, val actorId: Long?, val action: String, val targetType: String, val targetId: String, val payload: String, val prevHash: String, val hash: String)

fun Connection.insertNotification(userId: Long, kind: String, payload: JsonNode, dedupeKey: String) {
    exec("insert into notifications(user_id, kind, payload, dedupe_key, created_at) values (?,?,?::jsonb,?, now()) on conflict (dedupe_key) do nothing", userId, kind, payload.toString(), dedupeKey)
}

fun Connection.shouldNotify(recipient: Long, authorId: Long): Boolean {
    if (recipient == authorId) return false
    val status = one("select status from users where user_id = ?", recipient) { it.getString(1) } ?: return false
    if (status != "active") return false
    if (blockedBetween(recipient, authorId)) return false
    return true
}

fun Connection.notificationView(userId: Long, row: NotifRow): ObjectNode {
    val original = J.readTree(row.payload)
    var hidden = false
    var shown = original
    if (row.kind == "annotation.created" || row.kind == "reply.created") {
        val wid = original.get("work_id")?.takeIf { it.isIntegralNumber }?.asLong()
        val chNum = original.get("chapter_number")?.takeIf { it.isIntegralNumber }?.asInt()
        if (wid != null && chNum != null && progressOf(userId, wid) < chNum) {
            hidden = true
            shown = obj(
                "work_id" to wid,
                "work_title" to (original.get("work_title")?.asText() ?: ""),
                "chapter_id" to original.get("chapter_id")?.asLong(),
                "chapter_number" to chNum,
                "preview_hidden" to true
            )
        }
    }
    return obj(
        "id" to row.id, "kind" to row.kind, "payload" to shown, "preview_hidden" to hidden,
        "read_at" to row.readAt, "created_at" to row.createdAt
    )
}

fun Connection.loadNotification(nid: Long, uid: Long): NotifRow {
    val row = one("select user_id, notification_id, kind, payload::text, read_at, created_at from notifications where notification_id = ?", nid) { rs ->
        Pair(rs.getLong(1), NotifRow(rs.getLong(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5)?.toInstant()?.toString(), rs.getTimestamp(6)?.toInstant()?.toString()))
    } ?: fail(404, "not_found", "notification not found")
    if (row.first != uid) fail(404, "not_found", "notification not found")
    return row.second
}

fun Connection.workBookmarkViewList(uid: Long): List<ObjectNode> {
    val ids = rows("select work_id from bookmarks where user_id = ? order by work_id", uid) { it.getLong(1) }
    val out = ArrayList<ObjectNode>()
    for (id in ids) {
        val w = workOf(id) ?: continue
        if (workReadable(w, uid)) out.add(workView(w))
    }
    return out
}

suspend fun handleExport(call: ApplicationCall, db: Db, targetParam: String?) {
    val caller = call.userId()
    val out = db.withConn { c ->
        val me = c.one("select user_id, handle, display_name, email, bio, role, status, created_at from users where user_id = ?", caller) { rs ->
            Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) to arrayOf(rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getTimestamp(8)?.toInstant()?.toString())
        } ?: fail(401, "unauthenticated", "unknown user")
        if (me.first.third != "active") fail(410, "gone", "a deleted account cannot be exported")
        val targetId = if (targetParam == null || targetParam == "me") caller else (targetParam.toLongOrNull() ?: fail(400, "invalid", "user id must be an integer"))
        if (targetId != caller) fail(403, "forbidden", "export is self-only")
        val profile = obj(
            "user_id" to me.first.first, "handle" to me.first.second, "display_name" to me.first.third,
            "email" to me.second[0], "bio" to me.second[1], "role" to me.second[2],
            "status" to me.second[3], "created_at" to me.second[4]
        )
        val works = c.rows("select work_id from works where author_id = ? order by work_id", caller) { it.getLong(1) }.mapNotNull { id -> c.workOf(id)?.let { workView(it) } }
        val annotations = c.rows("select annotation_id from annotations where author_id = ? order by annotation_id", caller) { it.getLong(1) }.mapNotNull { id -> c.annotationOf(id)?.let { c.annotationView(it, caller) } }
        val replies = c.rows("select reply_id, annotation_id, parent_id, author_id, body, status, created_at from annotation_replies where author_id = ? order by reply_id", caller) { rs ->
            val pRaw = rs.getLong(3)
            val parent = if (rs.wasNull()) null else pRaw
            obj(
                "id" to rs.getLong(1), "annotation_id" to rs.getLong(2), "parent_id" to parent,
                "author_id" to rs.getLong(4), "body" to rs.getString(5), "status" to rs.getString(6),
                "created_at" to rs.getTimestamp(7)?.toInstant()?.toString()
            )
        }
        val bookmarks = c.rows("select work_id from bookmarks where user_id = ? order by work_id", caller) { it.getLong(1) }
        val follows = c.rows("select followee_id from follows where follower_id = ? order by followee_id", caller) { it.getLong(1) }
        val likes = c.rows("select annotation_id from annotation_likes where user_id = ? order by annotation_id", caller) { it.getLong(1) }
        obj(
            "exported_at" to Instant.now().toString(), "profile" to profile,
            "works" to arr(works), "annotations" to arr(annotations), "replies" to arr(replies),
            "bookmarks" to arr(bookmarks), "follows" to arr(follows), "likes" to arr(likes)
        )
    }
    call.respondJson(out)
}

fun Route.hearthdRoutes(cfg: Config, db: Db) {
    post("/api/users/{targetId}/follow") {
        val uid = call.userId()
        val tid = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (tid == uid) fail(400, "invalid", "cannot follow yourself")
            c.one("select user_id from users where user_id = ?", tid) { it.getLong(1) } ?: fail(404, "not_found", "user not found")
            if (c.blockedBetween(uid, tid)) fail(403, "blocked", "a block forbids following")
            c.exec("insert into follows(follower_id, followee_id, created_at) values (?,?, now()) on conflict (follower_id, followee_id) do nothing", uid, tid)
            obj("following" to true, "followee_id" to tid)
        }
        call.respondJson(out)
    }

    delete("/api/users/{targetId}/follow") {
        val uid = call.userId()
        val tid = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (tid == uid) fail(400, "invalid", "cannot unfollow yourself")
            c.exec("delete from follows where follower_id = ? and followee_id = ?", uid, tid)
            obj("following" to false, "followee_id" to tid)
        }
        call.respondJson(out)
    }

    get("/api/users/{userId}/stats") {
        val tid = call.pathId("userId")
        val out = db.withConn { c ->
            c.one("select user_id from users where user_id = ?", tid) { it.getLong(1) } ?: fail(404, "not_found", "user not found")
            val followers = c.one("select count(*) from follows where followee_id = ?", tid) { it.getInt(1) } ?: 0
            val following = c.one("select count(*) from follows where follower_id = ?", tid) { it.getInt(1) } ?: 0
            obj("user_id" to tid, "followers" to followers, "following" to following)
        }
        call.respondJson(out)
    }

    post("/api/users/{targetId}/block") {
        val uid = call.userId()
        val tid = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (tid == uid) fail(400, "invalid", "cannot block yourself")
            c.one("select user_id from users where user_id = ?", tid) { it.getLong(1) } ?: fail(404, "not_found", "user not found")
            c.exec("insert into blocks(blocker_id, blocked_id, created_at) values (?,?, now()) on conflict (blocker_id, blocked_id) do nothing", uid, tid)
            c.exec("delete from follows where (follower_id = ? and followee_id = ?) or (follower_id = ? and followee_id = ?)", uid, tid, tid, uid)
            obj("blocked" to true, "user_id" to tid)
        }
        call.respondJson(out)
    }

    delete("/api/users/{targetId}/block") {
        val uid = call.userId()
        val tid = call.pathId("targetId")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (tid == uid) fail(400, "invalid", "cannot unblock yourself")
            c.exec("delete from blocks where blocker_id = ? and blocked_id = ?", uid, tid)
            obj("blocked" to false, "user_id" to tid)
        }
        call.respondJson(out)
    }

    get("/api/users/{userId}") {
        val tid = call.pathId("userId")
        val out = db.withConn { c ->
            val row = c.one("select user_id, handle, display_name, bio, status, created_at from users where user_id = ?", tid) { rs ->
                arrayOf<Any?>(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getTimestamp(6)?.toInstant()?.toString())
            } ?: fail(404, "not_found", "user not found")
            if (row[4] == "deleted") {
                obj("user_id" to tid, "handle" to null, "display_name" to "已注销读者", "bio" to null, "deleted" to true, "created_at" to row[5])
            } else {
                obj("user_id" to tid, "handle" to row[1], "display_name" to row[2], "bio" to row[3], "deleted" to false, "created_at" to row[5])
            }
        }
        call.respondJson(out)
    }

    post("/api/works/{workId}/bookmark") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            c.exec("insert into bookmarks(user_id, work_id, created_at) values (?,?, now()) on conflict (user_id, work_id) do nothing", uid, wid)
            obj("bookmarked" to true, "work_id" to wid)
        }
        call.respondJson(out)
    }

    delete("/api/works/{workId}/bookmark") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val out = db.tx { c ->
            c.activeUser(uid)
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (!c.workReadable(w, uid)) fail(404, "not_found", "work not found")
            c.exec("delete from bookmarks where user_id = ? and work_id = ?", uid, wid)
            obj("bookmarked" to false, "work_id" to wid)
        }
        call.respondJson(out)
    }

    get("/api/users/me/bookmarks") {
        val uid = call.userId()
        val out = db.withConn { c ->
            c.activeUser(uid)
            obj("bookmarks" to arr(c.workBookmarkViewList(uid)))
        }
        call.respondJson(out)
    }

    get("/api/notifications") {
        val uid = call.userId()
        val out = db.withConn { c ->
            c.activeUser(uid)
            val rows = c.rows("select notification_id, kind, payload::text, read_at, created_at from notifications where user_id = ? order by created_at desc, notification_id desc", uid) { rs ->
                NotifRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4)?.toInstant()?.toString(), rs.getTimestamp(5)?.toInstant()?.toString())
            }
            obj("notifications" to arr(rows.map { c.notificationView(uid, it) }))
        }
        call.respondJson(out)
    }

    get("/api/notifications/{notificationId}") {
        val uid = call.userId()
        val nid = call.pathId("notificationId")
        val out = db.withConn { c ->
            c.activeUser(uid)
            val row = c.loadNotification(nid, uid)
            c.notificationView(uid, row)
        }
        call.respondJson(out)
    }

    post("/api/notifications/{notificationId}/read") {
        val uid = call.userId()
        val nid = call.pathId("notificationId")
        val out = db.tx { c ->
            c.activeUser(uid)
            c.loadNotification(nid, uid)
            c.exec("update notifications set read_at = coalesce(read_at, now()) where notification_id = ?", nid)
            c.notificationView(uid, c.loadNotification(nid, uid))
        }
        call.respondJson(out)
    }

    post("/api/moderation/works/{workId}/takedown") {
        val uid = call.userId()
        val wid = call.pathId("workId")
        val body = call.bodyJson()
        val reason = body.optText("reason")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
            val w = c.workOf(wid) ?: fail(404, "not_found", "work not found")
            if (w.takedownState == "taken_down") fail(409, "conflict", "work is already taken down")
            c.exec("update works set takedown_state = 'taken_down' where work_id = ?", wid)
            val seq = c.appendAudit(uid, "work.takedown", "work", wid.toString(), obj("reason" to reason, "work_id" to wid))
            obj("state" to "taken_down", "audit_seq" to seq)
        }
        call.respondJson(out)
    }

    post("/api/moderation/chapters/{chapterId}/takedown") {
        val uid = call.userId()
        val cid = call.pathId("chapterId")
        val body = call.bodyJson()
        val reason = body.optText("reason")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
            val ch = c.chapterOf(cid) ?: fail(404, "not_found", "chapter not found")
            if (ch.state == "taken_down") fail(409, "conflict", "chapter is already taken down")
            c.exec("update chapters set state = 'taken_down' where chapter_id = ?", cid)
            val seq = c.appendAudit(uid, "chapter.takedown", "chapter", cid.toString(), obj("reason" to reason, "chapter_id" to cid, "work_id" to ch.workId))
            obj("state" to "taken_down", "audit_seq" to seq)
        }
        call.respondJson(out)
    }

    post("/api/appeals") {
        val uid = call.userId()
        val body = call.bodyJson()
        val targetType = body.reqText("target_type")
        if (targetType != "work" && targetType != "chapter") fail(400, "invalid", "target_type must be work or chapter")
        val targetId = body.optLong("target_id") ?: fail(400, "invalid", "target_id is required")
        val reason = body.reqText("reason")
        val out = db.tx { c ->
            c.activeUser(uid)
            val ownerId: Long = if (targetType == "work") {
                (c.workOf(targetId) ?: fail(404, "not_found", "target not found")).authorId
            } else {
                val ch = c.chapterOf(targetId) ?: fail(404, "not_found", "target not found")
                (c.workOf(ch.workId) ?: fail(404, "not_found", "target not found")).authorId
            }
            if (ownerId != uid) fail(403, "forbidden", "only the work owner may appeal")
            val appealId = c.one("insert into appeals(target_type, target_id, appellant_id, reason, status, created_at) values (?,?,?,?, 'open', now()) returning appeal_id", targetType, targetId, uid, reason) { it.getLong(1) }!!
            val seq = c.appendAudit(uid, "appeal.created", "appeal", appealId.toString(), obj("target_type" to targetType, "target_id" to targetId, "reason" to reason))
            obj("appeal_id" to appealId, "status" to "open", "audit_seq" to seq)
        }
        call.respondJson(201, out)
    }

    post("/api/appeals/{appealId}/decide") {
        val uid = call.userId()
        val aid = call.pathId("appealId")
        val body = call.bodyJson()
        val outcome = body.reqText("outcome")
        if (outcome != "upheld" && outcome != "reversed") fail(400, "invalid", "outcome must be upheld or reversed")
        val out = db.tx { c ->
            c.activeUser(uid)
            if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
            val ap = c.one("select target_type, target_id, status from appeals where appeal_id = ?", aid) { rs ->
                Triple(rs.getString(1), rs.getLong(2), rs.getString(3))
            } ?: fail(404, "not_found", "appeal not found")
            if (ap.third != "open") fail(409, "conflict", "appeal has already been decided")
            val updated = c.exec("update appeals set status = ?, decided_by = ?, decided_at = now() where appeal_id = ? and status = 'open'", outcome, uid, aid)
            if (updated == 0) fail(409, "conflict", "appeal has already been decided")
            if (outcome == "reversed") {
                if (ap.first == "work") c.exec("update works set takedown_state = 'active' where work_id = ?", ap.second)
                else if (ap.first == "chapter") c.exec("update chapters set state = 'published' where chapter_id = ?", ap.second)
            }
            val action = if (outcome == "reversed") "appeal.reversed" else "appeal.upheld"
            val seq = c.appendAudit(uid, action, "appeal", aid.toString(), obj("outcome" to outcome, "target_type" to ap.first, "target_id" to ap.second))
            obj("appeal_id" to aid, "status" to outcome, "audit_seq" to seq)
        }
        call.respondJson(out)
    }

    get("/api/audit/verify") {
        val uid = call.userId()
        val out = db.withConn { c ->
            c.activeUser(uid)
            if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
            val rows = c.rows("select seq, actor_id, action, target_type, target_id, payload::text, prev_hash, hash from audit_log order by seq asc") { rs ->
                val actorRaw = rs.getLong(2)
                val actor = if (rs.wasNull()) null else actorRaw
                AuditRow(rs.getLong(1), actor, rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8))
            }
            var prev = "0".repeat(64)
            var broken: Long? = null
            var count = 0
            for (r in rows) {
                count++
                val canonicalPayload = canonical(J.readTree(r.payload))
                val material = prev + "|" + r.seq + "|" + (r.actorId?.toString() ?: "0") + "|" + r.action + "|" + r.targetType + "|" + r.targetId + "|" + canonicalPayload
                val expected = sha256Hex(material)
                if (broken == null && (r.prevHash != prev || r.hash != expected)) broken = r.seq
                prev = r.hash
            }
            obj("ok" to (broken == null), "length" to count, "broken_at" to broken)
        }
        call.respondJson(out)
    }

    get("/api/users/me/export") { handleExport(call, db, null) }
    get("/api/users/{userId}/export") { handleExport(call, db, call.parameters["userId"]) }

    delete("/api/users/me") {
        val uid = call.userId()
        val out = db.tx { c ->
            c.activeUser(uid)
            c.exec("update users set handle = ?, display_name = ?, email = null, bio = null, status = 'deleted' where user_id = ?", "deleted-" + uid, "已注销读者", uid)
            c.exec("delete from notifications where user_id = ?", uid)
            c.exec("delete from bookmarks where user_id = ?", uid)
            c.exec("delete from follows where follower_id = ? or followee_id = ?", uid, uid)
            c.exec("delete from annotation_likes where user_id = ?", uid)
            c.exec("delete from read_progress where user_id = ?", uid)
            c.appendAudit(uid, "account.deleted", "user", uid.toString(), obj("user_id" to uid))
            obj("status" to "deleted")
        }
        call.respondJson(out)
    }
}
