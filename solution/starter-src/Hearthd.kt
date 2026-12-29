package inkgarnet

import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

fun Route.hearthdRoutes(cfg: Config, db: Db) {
    post("/api/users/{targetId}/follow") { notImplemented() }
    delete("/api/users/{targetId}/follow") { notImplemented() }
    get("/api/users/{userId}/stats") { notImplemented() }
    get("/api/users/{userId}") { notImplemented() }
    post("/api/works/{workId}/bookmark") { notImplemented() }
    delete("/api/works/{workId}/bookmark") { notImplemented() }
    get("/api/users/me/bookmarks") { notImplemented() }
    post("/api/users/{targetId}/block") { notImplemented() }
    delete("/api/users/{targetId}/block") { notImplemented() }
    get("/api/notifications") { notImplemented() }
    get("/api/notifications/{notificationId}") { notImplemented() }
    post("/api/notifications/{notificationId}/read") { notImplemented() }
    post("/api/moderation/works/{workId}/takedown") { notImplemented() }
    post("/api/moderation/chapters/{chapterId}/takedown") { notImplemented() }
    post("/api/appeals") { notImplemented() }
    post("/api/appeals/{appealId}/decide") { notImplemented() }
    get("/api/audit/verify") { notImplemented() }
    get("/api/users/me/export") { notImplemented() }
    get("/api/users/{userId}/export") { notImplemented() }
    delete("/api/users/me") { notImplemented() }
}
