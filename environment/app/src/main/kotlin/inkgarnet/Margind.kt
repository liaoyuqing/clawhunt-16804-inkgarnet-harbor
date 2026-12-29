package inkgarnet

import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

fun Route.margindRoutes(cfg: Config, db: Db) {
    post("/api/chapters/{chapterId}/annotations") { notImplemented() }
    get("/api/chapters/{chapterId}/annotations") { notImplemented() }
    get("/api/annotations/{annotationId}") { notImplemented() }
    delete("/api/annotations/{annotationId}") { notImplemented() }
    post("/api/annotations/{annotationId}/replies") { notImplemented() }
    get("/api/annotations/{annotationId}/replies") { notImplemented() }
    get("/api/replies/{replyId}") { notImplemented() }
    delete("/api/replies/{replyId}") { notImplemented() }
    post("/api/annotations/{annotationId}/like") { notImplemented() }
    delete("/api/annotations/{annotationId}/like") { notImplemented() }
}
