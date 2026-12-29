package inkgarnet

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.exception
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val cfg = Config()
    val role = args.getOrNull(0) ?: cfg.role
    val db = Db(cfg)
    if (role == "migrate") {
        val command = args.getOrNull(1) ?: "help"
        val body = J.createObjectNode()
        var i = 2
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--") && i + 1 < args.size) {
                val v = args[i + 1]
                if (v.toLongOrNull() != null) body.put(a.removePrefix("--"), v.toLong()) else body.put(a.removePrefix("--"), v)
                i += 2
            } else {
                i += 1
            }
        }
        val (code, out) = Migration.run(cfg, db, command, body)
        println(out)
        exitProcess(code)
    }
    if (role == "hearthd") OutboxRelay(cfg, db).start()
    embeddedServer(Netty, port = cfg.port, host = "0.0.0.0") {
        install(StatusPages) {
            exception<ApiException> { call, e ->
                call.respondText(
                    obj("error" to obj("code" to e.code, "message" to e.message)).toString(),
                    ContentType.Application.Json,
                    HttpStatusCode.fromValue(e.status)
                )
            }
            exception<Throwable> { call, e ->
                System.err.println("unhandled: " + e)
                call.respondText(
                    obj("error" to obj("code" to "internal", "message" to "internal error")).toString(),
                    ContentType.Application.Json,
                    HttpStatusCode.InternalServerError
                )
            }
        }
        intercept(ApplicationCallPipeline.Plugins) {
            val method = call.request.httpMethod.value
            if (method != "GET" && method != "HEAD" && call.request.path().startsWith("/api/") && !call.request.path().startsWith("/api/admin/") && db.writeBlocked()) {
                call.respondText(
                    obj("error" to obj("code" to "rolled_back", "message" to "the platform is serving from the legacy store")).toString(),
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable
                )
                finish()
            }
        }
        routing {
            get("/health") {
                val ok = try {
                    db.withConn { c -> c.one("select 1") { it.getInt(1) } == 1 }
                } catch (e: Exception) {
                    false
                }
                if (ok) call.respondText(obj("status" to "ok", "service" to role).toString(), ContentType.Application.Json)
                else call.respondText(obj("status" to "down").toString(), ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            }
            when (role) {
                "scriptd" -> scriptdRoutes(cfg, db)
                "margind" -> margindRoutes(cfg, db)
                "hearthd" -> {
                    hearthdRoutes(cfg, db)
                    adminRoutes(cfg, db)
                }
                else -> get("/api/unreachable") { notImplemented() }
            }
        }
    }.start(wait = true)
}
