package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.sql.Connection

object Migration {
    fun run(cfg: Config, db: Db, command: String, args: JsonNode): Pair<Int, String> = try {
        when (command) {
            "backfill" -> backfill(cfg, db, args)
            "reconcile" -> reconcile(cfg, db)
            "cutover" -> cutover(cfg, db)
            "rollback" -> rollback(cfg, db)
            "status" -> status(db)
            else -> Pair(1, errorJson("unknown_command", "unknown migration command: " + command))
        }
    } catch (e: ApiException) {
        Pair(2, errorJson(e.code, e.message ?: "migration refused"))
    } catch (e: Exception) {
        Pair(1, errorJson("migration_failed", e.message ?: "migration failed"))
    }

    private fun errorJson(code: String, message: String): String =
        obj("error" to obj("code" to code, "message" to message)).toString()

    private fun cp(c: Connection, name: String): Long =
        c.one("select last_id from migration_checkpoint where name = ?", name) { it.getLong(1) } ?: 0L

    private fun setCp(c: Connection, name: String, lastId: Long) {
        c.exec("insert into migration_checkpoint(name, last_id, updated_at) values (?,?,now()) on conflict (name) do update set last_id = excluded.last_id, updated_at = now()", name, lastId)
    }

    private fun remaining(m: Connection, table: String, after: Long): Int =
        m.one("select count(*) from " + table + " where id > ?", after) { it.getInt(1) } ?: 0

    private fun backfill(cfg: Config, db: Db, args: JsonNode): Pair<Int, String> {
        val maxRows = ((args.optLong("max_rows") ?: 100000L).coerceAtLeast(1L)).toInt()
        db.maria().use { m ->
            return db.tx { c ->
                val state = c.one("select state from migration_control where id = 1") { it.getString(1) } ?: "legacy"
                if (state == "cutover" || state == "rolled_back") fail(409, "invalid_state", "backfill is not allowed in state " + state)
                val processed = J.createObjectNode()
                val timeFmt = "date_format(created_at, '%Y-%m-%dT%H:%i:%sZ')"

                val userRows = m.rows(
                    "select id, handle, display_name, email, bio, " + timeFmt + " as created_at from legacy_users where id > ? order by id asc limit ?",
                    cp(c, "users"), maxRows
                ) { rs ->
                    obj(
                        "id" to rs.getLong(1), "handle" to rs.getString(2), "display_name" to rs.getString(3),
                        "email" to rs.getString(4), "bio" to rs.getString(5), "created_at" to rs.getString(6)
                    )
                }
                for (r in userRows) {
                    c.exec(
                        "insert into users(user_id, handle, display_name, email, bio, role, status, created_at) values (?,?,?,?,?,'member','active',?::timestamptz) on conflict (user_id) do nothing",
                        r.get("id").asLong(), r.get("handle").asText(), r.get("display_name").asText(), r.get("email").asText(), r.get("bio").asText(), r.get("created_at").asText()
                    )
                }
                if (userRows.isNotEmpty()) setCp(c, "users", userRows.last().get("id").asLong())
                processed.put("users", userRows.size)
                val usersDone = remaining(m, "legacy_users", cp(c, "users")) == 0

                var workRows: List<ObjectNode> = emptyList()
                if (usersDone) {
                    workRows = m.rows(
                        "select id, slug, title, author_id, visibility, status, " + timeFmt + " as created_at from legacy_works where id > ? order by id asc limit ?",
                        cp(c, "works"), maxRows
                    ) { rs ->
                        obj(
                            "id" to rs.getLong(1), "slug" to rs.getString(2), "title" to rs.getString(3), "author_id" to rs.getLong(4),
                            "visibility" to rs.getString(5), "status" to rs.getString(6), "created_at" to rs.getString(7)
                        )
                    }
                    for (r in workRows) {
                        val workId = r.get("id").asLong()
                        val author = r.get("author_id").asLong()
                        c.exec(
                            "insert into works(work_id, slug, title, author_id, visibility, status, takedown_state, created_at) values (?,?,?,?,?,?,'active',?::timestamptz) on conflict (work_id) do nothing",
                            workId, r.get("slug").asText(), r.get("title").asText(), author, r.get("visibility").asText(), r.get("status").asText(), r.get("created_at").asText()
                        )
                        c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?,'owner',?,?::timestamptz) on conflict (work_id, user_id) do nothing", workId, author, author, r.get("created_at").asText())
                    }
                    if (workRows.isNotEmpty()) setCp(c, "works", workRows.last().get("id").asLong())
                }
                processed.put("works", workRows.size)
                val worksDone = remaining(m, "legacy_works", cp(c, "works")) == 0

                var chapterRows: List<ObjectNode> = emptyList()
                if (usersDone && worksDone) {
                    chapterRows = m.rows(
                        "select id, work_id, number, title, body, " + timeFmt + " as created_at from legacy_chapters where id > ? order by id asc limit ?",
                        cp(c, "chapters"), maxRows
                    ) { rs ->
                        obj(
                            "id" to rs.getLong(1), "work_id" to rs.getLong(2), "number" to rs.getInt(3), "title" to rs.getString(4),
                            "body" to rs.getString(5), "created_at" to rs.getString(6)
                        )
                    }
                    for (r in chapterRows) {
                        val chapterId = r.get("id").asLong()
                        val workId = r.get("work_id").asLong()
                        val author = c.one("select author_id from works where work_id = ?", workId) { it.getLong(1) }
                            ?: fail(409, "work_missing", "legacy chapter references an unmigrated work")
                        if (c.one("select 1 from chapters where chapter_id = ?", chapterId) { it.getInt(1) } == null) {
                            val paragraphs = J.createArrayNode().add(obj("id" to "p-1", "text" to r.get("body").asText()))
                            val sha = sha256Hex(canonical(paragraphs))
                            c.exec(
                                "insert into chapters(chapter_id, work_id, number, title, state, current_revision_id, created_by, created_at, published_at) values (?,?,?,?,'published',NULL,?,?::timestamptz,?::timestamptz)",
                                chapterId, workId, r.get("number").asInt(), r.get("title").asText(), author, r.get("created_at").asText(), r.get("created_at").asText()
                            )
                            val revId = c.one(
                                "insert into chapter_revisions(chapter_id, number, paragraphs, body_sha256, created_by, created_at) values (?,1,?::jsonb,?,?,?::timestamptz) returning revision_id",
                                chapterId, paragraphs.toString(), sha, author, r.get("created_at").asText()
                            ) { it.getLong(1) }!!
                            c.exec("update chapters set current_revision_id = ? where chapter_id = ?", revId, chapterId)
                        }
                    }
                    if (chapterRows.isNotEmpty()) setCp(c, "chapters", chapterRows.last().get("id").asLong())
                }
                processed.put("chapters", chapterRows.size)
                val chaptersDone = remaining(m, "legacy_chapters", cp(c, "chapters")) == 0

                var annotationRows: List<ObjectNode> = emptyList()
                if (usersDone && worksDone && chaptersDone) {
                    annotationRows = m.rows(
                        "select id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body, " + timeFmt + " as created_at from legacy_annotations where id > ? order by id asc limit ?",
                        cp(c, "annotations"), maxRows
                    ) { rs ->
                        obj(
                            "id" to rs.getLong(1), "chapter_id" to rs.getLong(2), "author_id" to rs.getLong(3), "paragraph_id" to rs.getString(4),
                            "start_grapheme" to rs.getInt(5), "end_grapheme" to rs.getInt(6), "body" to rs.getString(7), "created_at" to rs.getString(8)
                        )
                    }
                    for (r in annotationRows) {
                        val annotationId = r.get("id").asLong()
                        if (c.one("select 1 from annotations where annotation_id = ?", annotationId) { it.getInt(1) } != null) continue
                        val chapterId = r.get("chapter_id").asLong()
                        val paragraphId = r.get("paragraph_id").asText()
                        val rev = c.one(
                            "select ch.current_revision_id, cr.paragraphs::text from chapters ch join chapter_revisions cr on cr.revision_id = ch.current_revision_id where ch.chapter_id = ?",
                            chapterId
                        ) { rs -> Pair(rs.getLong(1), rs.getString(2)) } ?: fail(409, "chapter_missing", "legacy annotation references an unmigrated chapter")
                        val paragraphs = J.readTree(rev.second) as ArrayNode
                        val para = paragraphs.firstOrNull { it.get("id").asText() == paragraphId } ?: fail(409, "paragraph_missing", "legacy annotation anchor does not exist")
                        val text = para.get("text").asText()
                        val graphemes = Graphemes.list(text)
                        val start = r.get("start_grapheme").asInt()
                        val end = r.get("end_grapheme").asInt()
                        if (start < 0 || start >= end || end > graphemes.size) fail(409, "invalid_anchor", "legacy annotation anchor is invalid under grapheme rules")
                        val quote = graphemes.subList(start, end).joinToString("")
                        c.exec(
                            "insert into annotations(annotation_id, chapter_id, paragraph_id, author_id, revision_id, start_grapheme, end_grapheme, paragraph_sha256, quote, quote_sha256, body, status, created_at) values (?,?,?,?,?,?,?,?,?,?,?,'visible',?::timestamptz)",
                            annotationId, chapterId, paragraphId, r.get("author_id").asLong(), rev.first, start, end, sha256Hex(text), quote, sha256Hex(quote), r.get("body").asText(), r.get("created_at").asText()
                        )
                    }
                    if (annotationRows.isNotEmpty()) setCp(c, "annotations", annotationRows.last().get("id").asLong())
                }
                processed.put("annotations", annotationRows.size)
                val annotationsDone = remaining(m, "legacy_annotations", cp(c, "annotations")) == 0

                c.one("select setval(pg_get_serial_sequence('users','user_id'), greatest((select coalesce(max(user_id), 1) from users), 1), true)") { it.getLong(1) }
                c.one("select setval(pg_get_serial_sequence('works','work_id'), greatest((select coalesce(max(work_id), 1) from works), 1), true)") { it.getLong(1) }
                c.one("select setval(pg_get_serial_sequence('chapters','chapter_id'), greatest((select coalesce(max(chapter_id), 1) from chapters), 1), true)") { it.getLong(1) }
                c.one("select setval(pg_get_serial_sequence('chapter_revisions','revision_id'), greatest((select coalesce(max(revision_id), 1) from chapter_revisions), 1), true)") { it.getLong(1) }
                c.one("select setval(pg_get_serial_sequence('annotations','annotation_id'), greatest((select coalesce(max(annotation_id), 1) from annotations), 1), true)") { it.getLong(1) }

                val done = usersDone && worksDone && chaptersDone && annotationsDone
                obj(
                    "done" to done,
                    "processed" to processed,
                    "checkpoints" to obj("users" to cp(c, "users"), "works" to cp(c, "works"), "chapters" to cp(c, "chapters"), "annotations" to cp(c, "annotations"))
                ).toString().let { Pair(0, it) }
            }
        }
    }

    private fun compare(entity: String, legacy: Map<Long, String>, pg: Map<Long, String>, out: MutableList<ObjectNode>) {
        for ((k, v) in legacy) {
            val p = pg[k]
            if (p == null) out.add(obj("entity" to entity, "key" to k.toString(), "reason" to "missing_in_postgres"))
            else if (p != v) out.add(obj("entity" to entity, "key" to k.toString(), "reason" to "digest_mismatch"))
        }
    }

    private fun reconcile(cfg: Config, db: Db): Pair<Int, String> {
        val mismatches = ArrayList<ObjectNode>()
        db.maria().use { m ->
            return db.tx { c ->
                val state = c.one("select state from migration_control where id = 1") { it.getString(1) } ?: "legacy"
                if (state == "cutover" || state == "rolled_back") fail(409, "invalid_state", "reconcile is not allowed in state " + state)
                val counts = J.createObjectNode()

                val legacyUsers = m.rows("select id, handle, display_name, email, bio from legacy_users") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("handle" to rs.getString(2), "display_name" to rs.getString(3), "email" to rs.getString(4), "bio" to rs.getString(5))))
                }.toMap()
                val pgUsers = c.rows("select user_id, handle, display_name, email, bio from users") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("handle" to rs.getString(2), "display_name" to rs.getString(3), "email" to rs.getString(4), "bio" to rs.getString(5))))
                }.toMap()
                compare("user", legacyUsers, pgUsers, mismatches)
                counts.put("users", legacyUsers.size)

                val legacyWorks = m.rows("select id, slug, title, author_id, visibility, status from legacy_works") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("slug" to rs.getString(2), "title" to rs.getString(3), "author_id" to rs.getLong(4), "visibility" to rs.getString(5), "status" to rs.getString(6))))
                }.toMap()
                val pgWorks = c.rows("select work_id, slug, title, author_id, visibility, status from works") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("slug" to rs.getString(2), "title" to rs.getString(3), "author_id" to rs.getLong(4), "visibility" to rs.getString(5), "status" to rs.getString(6))))
                }.toMap()
                compare("work", legacyWorks, pgWorks, mismatches)
                counts.put("works", legacyWorks.size)

                val legacyChapters = m.rows("select id, work_id, number, title, body from legacy_chapters") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("work_id" to rs.getLong(2), "number" to rs.getInt(3), "title" to rs.getString(4), "body" to rs.getString(5))))
                }.toMap()
                val pgChapters = c.rows("select ch.chapter_id, ch.work_id, ch.number, ch.title, cr.paragraphs::text from chapters ch join chapter_revisions cr on cr.revision_id = ch.current_revision_id") { rs ->
                    val paragraphs = J.readTree(rs.getString(5)) as ArrayNode
                    val body = paragraphs.firstOrNull()?.get("text")?.asText() ?: ""
                    rs.getLong(1) to sha256Hex(canonical(obj("work_id" to rs.getLong(2), "number" to rs.getInt(3), "title" to rs.getString(4), "body" to body)))
                }.toMap()
                compare("chapter", legacyChapters, pgChapters, mismatches)
                counts.put("chapters", legacyChapters.size)

                val legacyAnnotations = m.rows("select id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body from legacy_annotations") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("chapter_id" to rs.getLong(2), "author_id" to rs.getLong(3), "paragraph_id" to rs.getString(4), "start_grapheme" to rs.getInt(5), "end_grapheme" to rs.getInt(6), "body" to rs.getString(7))))
                }.toMap()
                val pgAnnotations = c.rows("select annotation_id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body from annotations") { rs ->
                    rs.getLong(1) to sha256Hex(canonical(obj("chapter_id" to rs.getLong(2), "author_id" to rs.getLong(3), "paragraph_id" to rs.getString(4), "start_grapheme" to rs.getInt(5), "end_grapheme" to rs.getInt(6), "body" to rs.getString(7))))
                }.toMap()
                compare("annotation", legacyAnnotations, pgAnnotations, mismatches)
                counts.put("annotations", legacyAnnotations.size)

                val ok = mismatches.isEmpty()
                c.exec("update migration_control set state = ?, reconcile_ok = ?, updated_at = now() where id = 1", if (ok) "legacy" else "refused", ok)
                if (ok) Pair(0, obj("ok" to true, "state" to "legacy", "counts" to counts, "mismatches" to arr(mismatches)).toString())
                else Pair(2, obj("ok" to false, "state" to "refused", "counts" to counts, "mismatches" to arr(mismatches)).toString())
            }
        }
    }

    private fun cutover(cfg: Config, db: Db): Pair<Int, String> {
        db.maria().use { m ->
            return db.tx { c ->
                val row = c.one("select state, reconcile_ok from migration_control where id = 1") { rs -> Pair(rs.getString(1), rs.getBoolean(2)) }
                    ?: fail(409, "not_ready", "migration control row is missing")
                if (row.first != "legacy") fail(409, "invalid_state", "cutover requires state legacy, found " + row.first)
                if (!row.second) fail(409, "reconcile_required", "cutover requires a successful reconcile")
                m.exec("SET GLOBAL read_only = ON")
                c.exec("update migration_control set state = 'cutover', legacy_read_only = true, updated_at = now() where id = 1")
                Pair(0, obj("state" to "cutover", "legacy_read_only" to true).toString())
            }
        }
    }

    private fun rollback(cfg: Config, db: Db): Pair<Int, String> {
        db.maria().use { m ->
            return db.tx { c ->
                val state = c.one("select state from migration_control where id = 1") { it.getString(1) }
                if (state != "cutover") fail(409, "invalid_state", "rollback requires state cutover")
                m.exec("SET GLOBAL read_only = OFF")
                c.exec("update migration_control set state = 'rolled_back', legacy_read_only = false, updated_at = now() where id = 1")
                Pair(0, obj("state" to "rolled_back", "legacy_read_only" to false).toString())
            }
        }
    }

    private fun status(db: Db): Pair<Int, String> = db.withConn { c ->
        val control = c.one("select state, legacy_read_only, reconcile_ok from migration_control where id = 1") { rs ->
            obj("state" to rs.getString(1), "legacy_read_only" to rs.getBoolean(2), "reconcile_ok" to rs.getBoolean(3))
        } ?: obj("state" to "unknown")
        val checkpoints = c.rows("select name, last_id from migration_checkpoint order by name asc") { rs ->
            obj("name" to rs.getString(1), "last_id" to rs.getLong(2))
        }
        Pair(0, obj("control" to control, "checkpoints" to arr(checkpoints)).toString())
    }
}
