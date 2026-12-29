package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import io.nats.client.JetStream
import io.nats.client.Message
import io.nats.client.MessageHandler
import io.nats.client.Nats
import io.nats.client.PublishOptions
import io.nats.client.PushSubscribeOptions
import io.nats.client.api.StorageType
import io.nats.client.api.StreamConfiguration
import io.nats.client.Connection as NatsConnection

data class OutboxRow(val outboxId: Long, val eventType: String, val dedupeKey: String, val payload: String)

class OutboxRelay(val cfg: Config, val db: Db) {
    fun start() {
        val t = Thread({ runLoop() }, "inkgarnet-outbox-relay")
        t.isDaemon = true
        t.start()
    }

    private fun runLoop() {
        while (true) {
            try {
                val nc = Nats.connect(cfg.natsUrl)
                try {
                    ensureStream(nc)
                    subscribeConsumer(nc)
                    while (nc.status != NatsConnection.Status.CLOSED) {
                        pollOnce(nc)
                        Thread.sleep(150)
                    }
                } finally {
                    try { nc.close() } catch (_: Throwable) {}
                }
            } catch (e: Throwable) {
                System.err.println("outbox relay: " + e)
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun ensureStream(nc: NatsConnection) {
        val jsm = nc.jetStreamManagement()
        try {
            jsm.getStreamInfo("INKGARNET")
        } catch (e: Exception) {
            try {
                jsm.addStream(
                    StreamConfiguration.builder()
                        .name("INKGARNET")
                        .subjects("inkgarnet.>")
                        .storageType(StorageType.File)
                        .build()
                )
            } catch (e2: Exception) {
                // another instance may have created it concurrently
            }
        }
    }

    private fun subscribeConsumer(nc: NatsConnection) {
        val js: JetStream = nc.jetStream()
        val pso = PushSubscribeOptions.builder().stream("INKGARNET").durable("hearthd").build()
        js.subscribe("inkgarnet.events", pso, MessageHandler { msg -> consume(msg) })
    }

    private fun pollOnce(nc: NatsConnection) {
        val js = nc.jetStream()
        val rows = db.withConn { c ->
            c.rows("select outbox_id, event_type, dedupe_key, payload::text from outbox where published_at is null order by outbox_id limit 100") { rs ->
                OutboxRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4))
            }
        }
        for (r in rows) {
            val event = obj(
                "event_type" to r.eventType,
                "dedupe_key" to r.dedupeKey,
                "payload" to J.readTree(r.payload)
            )
            js.publish(
                "inkgarnet.events",
                event.toString().toByteArray(Charsets.UTF_8),
                PublishOptions.builder().messageId(r.dedupeKey).build()
            )
            db.withConn { c ->
                c.exec("update outbox set published_at = now(), attempts = attempts + 1 where outbox_id = ? and published_at is null", r.outboxId)
            }
        }
    }

    private fun consume(msg: Message) {
        try {
            val node = J.readTree(msg.data)
            val eventType = node?.get("event_type")?.asText() ?: ""
            val dedupeKey = node?.get("dedupe_key")?.asText() ?: ""
            val payload = node?.get("payload") ?: J.createObjectNode()
            if (eventType.isEmpty() || dedupeKey.isEmpty()) {
                msg.ack()
                return
            }
            db.tx { c -> applyEvent(c, eventType, dedupeKey, payload) }
            msg.ack()
        } catch (e: Throwable) {
            System.err.println("outbox consume failed: " + e)
            try { msg.nak() } catch (_: Throwable) {}
        }
    }

    private fun applyEvent(c: java.sql.Connection, eventType: String, dedupeKey: String, payload: JsonNode) {
        when (eventType) {
            "chapter.published" -> {
                val authorId = payload.get("author_id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return
                val recipients = c.rows(
                    "select f.follower_id from follows f join users u on u.user_id = f.follower_id where f.followee_id = ? and u.status = 'active' and f.follower_id <> ? and not exists (select 1 from blocks b where (b.blocker_id = ? and b.blocked_id = f.follower_id) or (b.blocker_id = f.follower_id and b.blocked_id = ?)) order by f.follower_id",
                    authorId, authorId, authorId, authorId
                ) { it.getLong(1) }
                for (r in recipients) c.insertNotification(r, eventType, payload, dedupeKey + ":" + r)
            }
            "annotation.created" -> {
                val authorId = payload.get("author_id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return
                val recipient = payload.get("work_author_id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return
                if (c.shouldNotify(recipient, authorId)) c.insertNotification(recipient, eventType, payload, dedupeKey + ":" + recipient)
            }
            "reply.created" -> {
                val authorId = payload.get("author_id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return
                val recipient = payload.get("parent_author_id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return
                if (c.shouldNotify(recipient, authorId)) c.insertNotification(recipient, eventType, payload, dedupeKey + ":" + recipient)
            }
            else -> {}
        }
    }
}
