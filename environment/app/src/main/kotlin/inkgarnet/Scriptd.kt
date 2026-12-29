package inkgarnet

import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

fun Route.scriptdRoutes(cfg: Config, db: Db) {
    post("/api/works") { notImplemented() }
    get("/api/works/{workId}") { notImplemented() }
    post("/api/works/{workId}/invites") { notImplemented() }
    post("/api/invites/{inviteId}/accept") { notImplemented() }
    post("/api/invites/{inviteId}/revoke") { notImplemented() }
    post("/api/works/{workId}/chapters") { notImplemented() }
    get("/api/works/{workId}/chapters") { notImplemented() }
    get("/api/works/{workId}/chapters/{number}") { notImplemented() }
    get("/api/chapters/{chapterId}") { notImplemented() }
    put("/api/chapters/{chapterId}/revisions") { notImplemented() }
    get("/api/chapters/{chapterId}/revisions/{number}") { notImplemented() }
    post("/api/chapters/{chapterId}/publish") { notImplemented() }
    post("/api/chapters/{chapterId}/unpublish") { notImplemented() }
    put("/api/works/{workId}/progress") { notImplemented() }
    get("/api/works/{workId}/progress") { notImplemented() }
    delete("/api/chapters/{chapterId}") { notImplemented() }
}
