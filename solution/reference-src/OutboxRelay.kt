package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import io.nats.client.Connection
import io.nats.client.Dispatcher
import io.nats.client.Message
import io.nats.client.MessageHandler
import io.nats.client.Nats
import io.nats.client.Options
import io.nats.client.PublishOptions
import io.nats.client.PushSubscribeOptions
import io.nats.client.api.StorageType
import io.nats.client.api.StreamConfiguration
import java.sql.Connection as SqlConnection

class OutboxRelay(val cfg: Config, val db: Db) {
    @Volatile private var running = true
    private var nats: Connection? = null
    private var dispatcher: Dispatcher? = null

    fun start() {
        val t = Thread({ loop() }, "inkgarnet-outbox-relay")
        t.isDaemon = true
        t.start()
    }

    private fun loop() {
        while (running) {
            try {
                ensureConnected()
                drain()
            } catch (e: Throwable) {
                System.err.println("relay: " + (e.message ?: e.javaClass.simpleName))
            }
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private fun ensureConnected() {
        val cur = nats
        if (cur != null && cur.status == Connection.Status.CONNECTED) return
        try { cur?.close() } catch (_: Throwable) {}
        nats = null
        dispatcher = null
        val opts = Options.builder().server(cfg.natsUrl).connectionName("inkgarnet-hearthd").build()
        val c = Nats.connect(opts)
        val jsm = c.jetStreamManagement()
        try {
            jsm.getStreamInfo("INKGARNET")
        } catch (e: Exception) {
            jsm.addStream(
                StreamConfiguration.builder()
                    .name("INKGARNET")
                    .subjects(listOf("inkgarnet.>"))
                    .storageType(StorageType.File)
                    .build()
            )
        }
        val js = c.jetStream()
        val handler = MessageHandler { msg -> handleMessage(msg) }
        val d = c.createDispatcher(handler)
        val pso = PushSubscribeOptions.builder().durable("hearthd").build()
        js.subscribe("inkgarnet.events", d, handler, false, pso)
        nats = c
        dispatcher = d
    }

    private fun drain() {
        val c = nats ?: return
        val js = c.jetStream() ?: return
        db.tx { con ->
            val rows = con.rows(
                "select outbox_id, event_type, dedupe_key, payload::text as payload from outbox where published_at is null order by outbox_id asc limit 50 for update skip locked"
            ) { rs ->
                obj(
                    "id" to rs.getLong("outbox_id"),
                    "event_type" to rs.getString("event_type"),
                    "dedupe_key" to rs.getString("dedupe_key"),
                    "payload" to rs.getString("payload")
                )
            }
            for (r in rows) {
                val id = r.get("id").asLong()
                val dedupe = r.get("dedupe_key").asText()
                val event = obj(
                    "event_type" to r.get("event_type").asText(),
                    "dedupe_key" to dedupe,
                    "payload" to J.readTree(r.get("payload").asText())
                )
                try {
                    js.publish(
                        "inkgarnet.events",
                        event.toString().toByteArray(Charsets.UTF_8),
                        PublishOptions.builder().messageId(dedupe).build()
                    )
                } catch (e: Exception) {
                    throw RuntimeException("publish failed: " + e.message)
                }
                con.exec("update outbox set published_at = now(), attempts = attempts + 1 where outbox_id = ?", id)
            }
        }
    }

    private fun handleMessage(msg: Message) {
        try {
            val event = J.readTree(msg.data)
            db.tx { con -> insertNotifications(con, event) }
            msg.ack()
        } catch (e: Throwable) {
            System.err.println("consumer: " + (e.message ?: e.javaClass.simpleName))
            try { msg.nak() } catch (_: Throwable) {}
        }
    }

    private fun isActive(c: SqlConnection, uid: Long): Boolean =
        c.one("select status from users where user_id = ?", uid) { it.getString(1) } == "active"

    private fun insertNotifications(c: SqlConnection, event: JsonNode) {
        val type = event.get("event_type")?.asText() ?: return
        val key = event.get("dedupe_key")?.asText() ?: return
        val p = event.get("payload") ?: return
        when (type) {
            "chapter.published" -> {
                val authorId = p.get("author_id")?.asLong() ?: return
                val recipients = c.rows(
                    "select f.follower_id from follows f join users u on u.user_id = f.follower_id where f.followee_id = ? and u.status = 'active' order by f.follower_id asc",
                    authorId
                ) { it.getLong(1) }
                for (r in recipients) {
                    if (r == authorId) continue
                    if (blockedEither(c, r, authorId)) continue
                    c.exec(
                        "insert into notifications(user_id, kind, payload, dedupe_key, created_at) values (?, 'chapter.published', ?::jsonb, ?, now()) on conflict (dedupe_key) do nothing",
                        r, p.toString(), key + ":" + r
                    )
                }
            }
            "annotation.created" -> {
                val recipient = p.get("work_author_id")?.asLong() ?: return
                val author = p.get("author_id")?.asLong() ?: return
                if (recipient == author) return
                if (!isActive(c, recipient)) return
                if (blockedEither(c, recipient, author)) return
                c.exec(
                    "insert into notifications(user_id, kind, payload, dedupe_key, created_at) values (?, 'annotation.created', ?::jsonb, ?, now()) on conflict (dedupe_key) do nothing",
                    recipient, p.toString(), key + ":" + recipient
                )
            }
            "reply.created" -> {
                val recipient = p.get("parent_author_id")?.asLong() ?: return
                val author = p.get("author_id")?.asLong() ?: return
                if (recipient == author) return
                if (!isActive(c, recipient)) return
                if (blockedEither(c, recipient, author)) return
                c.exec(
                    "insert into notifications(user_id, kind, payload, dedupe_key, created_at) values (?, 'reply.created', ?::jsonb, ?, now()) on conflict (dedupe_key) do nothing",
                    recipient, p.toString(), key + ":" + recipient
                )
            }
            else -> {}
        }
    }
}
