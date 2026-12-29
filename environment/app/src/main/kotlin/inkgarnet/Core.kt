package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.ibm.icu.text.BreakIterator
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Locale

fun env(name: String, default: String): String = System.getenv(name)?.takeIf { it.isNotEmpty() } ?: default

data class Config(
    val pgUrl: String = env("PG_URL", "jdbc:postgresql://postgres:5432/inkgarnet"),
    val pgUser: String = env("PG_USER", "inkgarnet"),
    val pgPassword: String = env("PG_PASSWORD", "inkgarnet"),
    val mariaUrl: String = env("MARIA_URL", "jdbc:mariadb://mariadb:3306/legacy"),
    val mariaUser: String = env("MARIA_USER", "root"),
    val mariaPassword: String = env("MARIA_PASSWORD", "root"),
    val natsUrl: String = env("NATS_URL", "nats://nats:4222"),
    val role: String = env("IG_ROLE", "scriptd"),
    val port: Int = env("PORT", "8081").toInt()
)

val J: ObjectMapper = ObjectMapper()

fun obj(vararg pairs: Pair<String, Any?>): ObjectNode {
    val o = JsonNodeFactory.instance.objectNode()
    for ((k, v) in pairs) {
        when (v) {
            null -> o.putNull(k)
            is JsonNode -> o.set<JsonNode>(k, v)
            is String -> o.put(k, v)
            is Int -> o.put(k, v)
            is Long -> o.put(k, v)
            is Boolean -> o.put(k, v)
            is Double -> o.put(k, v)
            is Float -> o.put(k, v.toDouble())
            else -> o.set<JsonNode>(k, J.valueToTree<JsonNode>(v))
        }
    }
    return o
}

fun arr(items: List<Any?>): ArrayNode {
    val a = JsonNodeFactory.instance.arrayNode()
    for (v in items) {
        when (v) {
            null -> a.addNull()
            is JsonNode -> a.add(v)
            is String -> a.add(v)
            is Int -> a.add(v)
            is Long -> a.add(v)
            is Boolean -> a.add(v)
            else -> a.add(J.valueToTree<JsonNode>(v))
        }
    }
    return a
}

fun canonical(node: JsonNode): String {
    val sb = StringBuilder()
    fun walk(n: JsonNode) {
        when {
            n.isObject -> {
                sb.append('{')
                val names = n.fieldNames().asSequence().toList().sorted()
                names.forEachIndexed { i, name ->
                    if (i > 0) sb.append(',')
                    sb.append(J.writeValueAsString(name)).append(':')
                    walk(n.get(name))
                }
                sb.append('}')
            }
            n.isArray -> {
                sb.append('[')
                n.forEachIndexed { i, c ->
                    if (i > 0) sb.append(',')
                    walk(c)
                }
                sb.append(']')
            }
            else -> sb.append(J.writeValueAsString(n))
        }
    }
    walk(node)
    return sb.toString()
}

fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

object Graphemes {
    fun list(text: String): List<String> {
        val bi = BreakIterator.getCharacterInstance(Locale.ROOT)
        bi.setText(text)
        val out = ArrayList<String>()
        var start = bi.first()
        var end = bi.next()
        while (end != BreakIterator.DONE) {
            out.add(text.substring(start, end))
            start = end
            end = bi.next()
        }
        return out
    }

    fun count(text: String): Int = list(text).size

    fun slice(text: String, start: Int, end: Int): String = list(text).subList(start, end).joinToString("")
}

class Db(val cfg: Config) {
    val ds: HikariDataSource

    init {
        val hc = HikariConfig()
        hc.jdbcUrl = cfg.pgUrl
        hc.username = cfg.pgUser
        hc.setPassword(cfg.pgPassword)
        hc.maximumPoolSize = 16
        hc.connectionTimeout = 8000
        hc.transactionIsolation = "TRANSACTION_READ_COMMITTED"
        ds = HikariDataSource(hc)
    }

    fun <T> tx(block: (Connection) -> T): T {
        ds.connection.use { c ->
            val old = c.autoCommit
            c.autoCommit = false
            try {
                val r = block(c)
                c.commit()
                return r
            } catch (e: Throwable) {
                try { c.rollback() } catch (_: Throwable) {}
                throw e
            } finally {
                try { c.autoCommit = old } catch (_: Throwable) {}
            }
        }
    }

    fun <T> withConn(block: (Connection) -> T): T = ds.connection.use { block(it) }

    fun maria(): Connection = DriverManager.getConnection(cfg.mariaUrl + "?useUnicode=true&characterEncoding=utf8", cfg.mariaUser, cfg.mariaPassword)

    fun writeBlocked(): Boolean = try {
        withConn { c -> c.one("select state from migration_control where id = 1") { it.getString(1) } == "rolled_back" }
    } catch (e: Exception) {
        false
    }
}

class ApiException(val status: Int, val code: String, msg: String) : RuntimeException(msg)

fun fail(status: Int, code: String, msg: String): Nothing = throw ApiException(status, code, msg)

fun notImplemented(): Nothing = fail(501, "not_implemented", "not implemented in the starter skeleton")

suspend fun ApplicationCall.bodyJson(): JsonNode {
    val text = receiveText()
    if (text.isBlank()) return J.createObjectNode()
    return try { J.readTree(text) } catch (e: Exception) { fail(400, "invalid_json", "body is not valid JSON") }
}

fun ApplicationCall.userIdOrNull(): Long? = request.headers["X-User-Id"]?.trim()?.toLongOrNull()

fun ApplicationCall.userId(): Long = userIdOrNull() ?: fail(401, "unauthenticated", "X-User-Id header is required")

fun ApplicationCall.pathId(name: String): Long = parameters[name]?.toLongOrNull() ?: fail(400, "invalid", "path parameter $name must be an integer")

fun JsonNode.reqText(field: String): String = get(field)?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } ?: fail(400, "invalid", "field '$field' is required")

fun JsonNode.optText(field: String): String? = get(field)?.takeIf { it.isTextual }?.asText()

fun JsonNode.reqInt(field: String): Int {
    val n = get(field) ?: fail(400, "invalid", "field '$field' is required")
    if (n.isIntegralNumber) return n.asInt()
    if (n.isTextual) n.asText().toIntOrNull()?.let { return it }
    fail(400, "invalid", "field '$field' must be an integer")
}

fun JsonNode.optLong(field: String): Long? {
    val n = get(field) ?: return null
    if (n.isIntegralNumber) return n.asLong()
    if (n.isTextual) return n.asText().toLongOrNull()
    return null
}

private fun bind(ps: PreparedStatement, args: Array<out Any?>) {
    args.forEachIndexed { i, a ->
        when (a) {
            null -> ps.setObject(i + 1, null)
            is Long -> ps.setLong(i + 1, a)
            is Int -> ps.setInt(i + 1, a)
            is Boolean -> ps.setBoolean(i + 1, a)
            else -> ps.setString(i + 1, a.toString())
        }
    }
}

fun Connection.exec(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { ps -> bind(ps, args); ps.executeUpdate() }

fun <T> Connection.rows(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { ps ->
        bind(ps, args)
        ps.executeQuery().use { rs ->
            val out = ArrayList<T>()
            while (rs.next()) out.add(map(rs))
            out
        }
    }

fun <T> Connection.one(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? =
    prepareStatement(sql).use { ps ->
        bind(ps, args)
        ps.executeQuery().use { rs -> if (rs.next()) map(rs) else null }
    }

fun Connection.activeUser(uid: Long): ObjectNode {
    val row = one("select user_id, handle, display_name, role, status from users where user_id = ?", uid) { rs ->
        obj(
            "id" to rs.getLong("user_id"),
            "handle" to rs.getString("handle"),
            "display_name" to rs.getString("display_name"),
            "role" to rs.getString("role"),
            "status" to rs.getString("status")
        )
    } ?: fail(401, "unauthenticated", "unknown user")
    if (row.get("status").asText() != "active") fail(401, "account_deleted", "account is not active")
    return row
}

fun Connection.isModerator(uid: Long): Boolean {
    val role = one("select role from users where user_id = ?", uid) { it.getString(1) } ?: return false
    return role == "moderator" || role == "admin"
}

fun Connection.appendAudit(actorId: Long?, action: String, targetType: String, targetId: String, payload: JsonNode): Long {
    one("select pg_advisory_xact_lock(7411)") { it.getObject(1) }
    val prev = one("select hash from audit_log order by seq desc limit 1") { it.getString(1) } ?: "0".repeat(64)
    val seq = one("select nextval('audit_log_seq_seq')") { it.getLong(1) }!!
    val compact = canonical(payload)
    val material = prev + "|" + seq + "|" + (actorId?.toString() ?: "0") + "|" + action + "|" + targetType + "|" + targetId + "|" + compact
    val hash = sha256Hex(material)
    exec(
        "insert into audit_log(seq, actor_id, action, target_type, target_id, payload, prev_hash, hash, created_at) values (?,?,?,?,?,?::jsonb,?,?, now())",
        seq, actorId, action, targetType, targetId, compact, prev, hash
    )
    return seq
}

fun Route.adminRoutes(cfg: Config, db: Db) {
    post("/api/admin/migration/{command}") {
        val uid = call.userId()
        val body = call.bodyJson()
        val command = call.parameters["command"] ?: fail(400, "invalid", "command is required")
        db.withConn { c ->
            c.activeUser(uid)
            if (!c.isModerator(uid)) fail(403, "forbidden", "moderator only")
        }
        val (code, json) = Migration.run(cfg, db, command, body)
        val status = when (code) {
            0 -> HttpStatusCode.OK
            2 -> HttpStatusCode.Conflict
            501 -> HttpStatusCode.NotImplemented
            else -> HttpStatusCode.BadRequest
        }
        call.respondText(json, ContentType.Application.Json, status)
    }
}