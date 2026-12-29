package inkgarnet

import com.fasterxml.jackson.databind.JsonNode
import java.sql.Connection
import java.sql.ResultSet
import java.time.LocalDateTime
import java.time.ZoneOffset

object Migration {
    private val STAGES = listOf("users", "works", "chapters", "annotations")

    private data class Control(val state: String, val legacyReadOnly: Boolean, val reconcileOk: Boolean)
    private data class LegacyUser(val id: Long, val handle: String, val displayName: String, val email: String?, val bio: String?, val createdAt: String)
    private data class LegacyWork(val id: Long, val slug: String, val title: String, val authorId: Long, val visibility: String, val status: String, val createdAt: String)
    private data class LegacyChapter(val id: Long, val workId: Long, val number: Int, val title: String, val body: String, val createdAt: String)
    private data class LegacyAnnotation(val id: Long, val chapterId: Long, val authorId: Long, val paragraphId: String, val start: Int, val end: Int, val body: String, val createdAt: String)

    private fun control(c: Connection): Control = c.one("select state, legacy_read_only, reconcile_ok from migration_control where id = 1") { rs ->
        Control(rs.getString(1), rs.getBoolean(2), rs.getBoolean(3))
    } ?: Control("legacy", false, false)

    private fun checkpoint(c: Connection, name: String): Long = c.one("select last_id from migration_checkpoint where name = ?", name) { it.getLong(1) } ?: 0L

    private fun setCheckpoint(c: Connection, name: String, lastId: Long) {
        c.exec("insert into migration_checkpoint(name, last_id, updated_at) values (?, ?, now()) on conflict (name) do update set last_id = excluded.last_id, updated_at = now()", name, lastId)
    }

    private fun refused(code: String, message: String): Pair<Int, String> =
        Pair(2, obj("error" to obj("code" to code, "message" to message)).toString())

    private fun legacyTable(stage: String): String = when (stage) {
        "users" -> "legacy_users"
        "works" -> "legacy_works"
        "chapters" -> "legacy_chapters"
        else -> "legacy_annotations"
    }

    private fun legacyTs(rs: ResultSet, col: String): String {
        val raw = rs.getString(col)?.trim() ?: return "1970-01-01T00:00:00Z"
        val norm = raw.replace(' ', 'T')
        return try {
            LocalDateTime.parse(norm).toInstant(ZoneOffset.UTC).toString()
        } catch (e: Exception) {
            try { java.sql.Timestamp.valueOf(raw).toInstant().toString() } catch (e2: Exception) { "1970-01-01T00:00:00Z" }
        }
    }

    private fun <T> Connection.legacyOne(sql: String, lastId: Long, map: (ResultSet) -> T): T? =
        prepareStatement(sql).use { ps ->
            ps.setLong(1, lastId)
            ps.executeQuery().use { rs -> if (rs.next()) map(rs) else null }
        }

    private fun legacyExists(c: Connection, table: String, lastId: Long): Boolean {
        c.prepareStatement("select 1 from $table where id > ? order by id limit 1").use { ps ->
            ps.setLong(1, lastId)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }

    private fun processUsers(db: Db, legacy: Connection, maxRows: Int): Int {
        var count = 0
        while (count < maxRows) {
            val cp = db.withConn { checkpoint(it, "users") }
            val row = legacy.legacyOne("select id, handle, display_name, email, bio, created_at from legacy_users where id > ? order by id limit 1", cp) { rs ->
                LegacyUser(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), legacyTs(rs, "created_at"))
            } ?: break
            db.tx { c ->
                c.exec("insert into users(user_id, handle, display_name, email, bio, role, status, created_at) values (?,?,?,?,?, 'member', 'active', ?::timestamptz) on conflict do nothing", row.id, row.handle, row.displayName, row.email, row.bio, row.createdAt)
                setCheckpoint(c, "users", row.id)
            }
            count++
        }
        return count
    }

    private fun processWorks(db: Db, legacy: Connection, maxRows: Int): Int {
        var count = 0
        while (count < maxRows) {
            val cp = db.withConn { checkpoint(it, "works") }
            val row = legacy.legacyOne("select id, slug, title, author_id, visibility, status, created_at from legacy_works where id > ? order by id limit 1", cp) { rs ->
                LegacyWork(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6), legacyTs(rs, "created_at"))
            } ?: break
            db.tx { c ->
                c.exec("insert into works(work_id, slug, title, author_id, visibility, status, takedown_state, created_at) values (?,?,?,?,?,?, 'active', ?::timestamptz) on conflict do nothing", row.id, row.slug, row.title, row.authorId, row.visibility, row.status, row.createdAt)
                c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?, 'owner', ?, now()) on conflict (work_id, user_id) do nothing", row.id, row.authorId, row.authorId)
                setCheckpoint(c, "works", row.id)
            }
            count++
        }
        return count
    }

    private fun processChapters(db: Db, legacy: Connection, maxRows: Int): Int {
        var count = 0
        while (count < maxRows) {
            val cp = db.withConn { checkpoint(it, "chapters") }
            val row = legacy.legacyOne("select id, work_id, number, title, body, created_at from legacy_chapters where id > ? order by id limit 1", cp) { rs ->
                LegacyChapter(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getString(5) ?: "", legacyTs(rs, "created_at"))
            } ?: break
            db.tx { c ->
                val w = c.workOf(row.workId) ?: fail(409, "missing_work", "legacy chapter has no migrated work")
                val authorId = w.authorId
                c.exec("insert into chapters(chapter_id, work_id, number, title, state, created_by, created_at, published_at) values (?,?,?,?, 'published', ?, ?::timestamptz, ?::timestamptz) on conflict do nothing", row.id, row.workId, row.number, row.title, authorId, row.createdAt, row.createdAt)
                val paras = listOf(Paragraph("p-1", row.body))
                val sha = paragraphsSha(paras)
                c.exec("insert into chapter_revisions(chapter_id, number, paragraphs, body_sha256, created_by, created_at) values (?, 1, ?::jsonb, ?, ?, ?::timestamptz) on conflict (chapter_id, number) do nothing", row.id, paragraphsJson(paras).toString(), sha, authorId, row.createdAt)
                val revId = c.one("select revision_id from chapter_revisions where chapter_id = ? and number = 1", row.id) { it.getLong(1) }!!
                c.exec("update chapters set current_revision_id = ? where chapter_id = ? and current_revision_id is null", revId, row.id)
                c.exec("insert into collaborators(work_id, user_id, role, added_by, created_at) values (?,?, 'owner', ?, now()) on conflict (work_id, user_id) do nothing", row.workId, authorId, authorId)
                setCheckpoint(c, "chapters", row.id)
            }
            count++
        }
        return count
    }

    private fun processAnnotations(db: Db, legacy: Connection, maxRows: Int): Int {
        var count = 0
        while (count < maxRows) {
            val cp = db.withConn { checkpoint(it, "annotations") }
            val row = legacy.legacyOne("select id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body, created_at from legacy_annotations where id > ? order by id limit 1", cp) { rs ->
                LegacyAnnotation(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getInt(5), rs.getInt(6), rs.getString(7) ?: "", legacyTs(rs, "created_at"))
            } ?: break
            db.tx { c ->
                val ch = c.chapterOf(row.chapterId) ?: fail(409, "missing_chapter", "legacy annotation has no migrated chapter")
                val revId = ch.currentRevisionId ?: fail(409, "missing_revision", "legacy annotation chapter has no revision")
                val rev = c.revisionOf(revId) ?: fail(409, "missing_revision", "legacy annotation chapter has no revision")
                val para = rev.paragraphs.firstOrNull { it.id == row.paragraphId } ?: fail(409, "invalid_anchor", "annotation paragraph is missing")
                val clusters = Graphemes.list(para.text)
                if (row.start < 0 || row.start >= row.end || row.end > clusters.size) fail(409, "invalid_anchor", "annotation anchor is out of range")
                val quote = clusters.subList(row.start, row.end).joinToString("")
                c.exec("insert into annotations(annotation_id, chapter_id, paragraph_id, author_id, revision_id, start_grapheme, end_grapheme, paragraph_sha256, quote, quote_sha256, body, status, created_at) values (?,?,?,?,?,?,?,?,?,?,?, 'visible', ?::timestamptz) on conflict do nothing", row.id, row.chapterId, row.paragraphId, row.authorId, revId, row.start, row.end, paragraphSha(para.text), quote, sha256Hex(quote), row.body, row.createdAt)
                setCheckpoint(c, "annotations", row.id)
            }
            count++
        }
        return count
    }

    private fun syncSequences(db: Db) {
        val pairs = listOf("users" to "user_id", "works" to "work_id", "chapters" to "chapter_id", "chapter_revisions" to "revision_id", "annotations" to "annotation_id")
        db.withConn { c ->
            for ((table, col) in pairs) {
                c.one("select setval(pg_get_serial_sequence('$table', '$col'), coalesce((select max($col) from $table), 0), true)") { it.getLong(1) }
            }
        }
    }

    private fun backfill(cfg: Config, db: Db, maxRows: Int): Pair<Int, String> {
        val ctl = db.withConn { control(it) }
        if (ctl.state == "cutover" || ctl.state == "rolled_back") return refused("refused", "backfill is refused in state '" + ctl.state + "'")
        if (maxRows < 0) return Pair(1, obj("error" to obj("code" to "invalid", "message" to "max_rows must not be negative")).toString())
        val processed = LinkedHashMap<String, Int>()
        for (s in STAGES) processed[s] = 0
        var done = false
        db.maria().use { m ->
            var earlierDrained = true
            for (stage in STAGES) {
                if (!earlierDrained) break
                val n = when (stage) {
                    "users" -> processUsers(db, m, maxRows)
                    "works" -> processWorks(db, m, maxRows)
                    "chapters" -> processChapters(db, m, maxRows)
                    else -> processAnnotations(db, m, maxRows)
                }
                processed[stage] = n
                val cp = db.withConn { checkpoint(it, stage) }
                if (legacyExists(m, legacyTable(stage), cp)) earlierDrained = false
            }
            done = true
            for (stage in STAGES) {
                val cp = db.withConn { checkpoint(it, stage) }
                if (legacyExists(m, legacyTable(stage), cp)) { done = false; break }
            }
        }
        syncSequences(db)
        val cps = obj(
            "users" to db.withConn { checkpoint(it, "users") },
            "works" to db.withConn { checkpoint(it, "works") },
            "chapters" to db.withConn { checkpoint(it, "chapters") },
            "annotations" to db.withConn { checkpoint(it, "annotations") }
        )
        val resp = obj(
            "done" to done,
            "processed" to obj("users" to processed["users"], "works" to processed["works"], "chapters" to processed["chapters"], "annotations" to processed["annotations"]),
            "checkpoints" to cps
        )
        return Pair(0, resp.toString())
    }

    private fun digestUser(handle: String?, displayName: String?, email: String?, bio: String?): String =
        sha256Hex(canonical(obj("handle" to handle, "display_name" to displayName, "email" to email, "bio" to bio)))

    private fun digestWork(slug: String?, title: String?, authorId: Long, visibility: String?, status: String?): String =
        sha256Hex(canonical(obj("slug" to slug, "title" to title, "author_id" to authorId, "visibility" to visibility, "status" to status)))

    private fun digestChapter(workId: Long, number: Int, title: String?, body: String?): String =
        sha256Hex(canonical(obj("work_id" to workId, "number" to number, "title" to title, "body" to body)))

    private fun digestAnnotation(chapterId: Long, authorId: Long, paragraphId: String?, start: Int, end: Int, body: String?): String =
        sha256Hex(canonical(obj("chapter_id" to chapterId, "author_id" to authorId, "paragraph_id" to paragraphId, "start_grapheme" to start, "end_grapheme" to end, "body" to body)))

    private fun reconcile(db: Db): Pair<Int, String> {
        val ctl = db.withConn { control(it) }
        if (ctl.state == "cutover" || ctl.state == "rolled_back") return refused("refused", "reconcile is refused in state '" + ctl.state + "'")
        val mismatches = ArrayList<JsonNode>()
        val counts = LinkedHashMap<String, Int>()
        db.maria().use { m ->
            db.withConn { c ->
                val users = m.rows("select id, handle, display_name, email, bio from legacy_users order by id") { rs ->
                    LegacyUser(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), "")
                }
                counts["users"] = users.size
                for (u in users) {
                    val pg = c.one("select handle, display_name, email, bio from users where user_id = ?", u.id) { rs ->
                        arrayOf<Any?>(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))
                    }
                    if (pg == null) mismatches.add(obj("entity" to "user", "key" to u.id.toString(), "reason" to "missing_in_postgres"))
                    else if (digestUser(u.handle, u.displayName, u.email, u.bio) != digestUser(pg[0] as String?, pg[1] as String?, pg[2] as String?, pg[3] as String?)) {
                        mismatches.add(obj("entity" to "user", "key" to u.id.toString(), "reason" to "digest_mismatch"))
                    }
                }

                val works = m.rows("select id, slug, title, author_id, visibility, status from legacy_works order by id") { rs ->
                    LegacyWork(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6), "")
                }
                counts["works"] = works.size
                for (w in works) {
                    val pg = c.one("select slug, title, author_id, visibility, status from works where work_id = ?", w.id) { rs ->
                        arrayOf<Any?>(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5))
                    }
                    if (pg == null) mismatches.add(obj("entity" to "work", "key" to w.id.toString(), "reason" to "missing_in_postgres"))
                    else if (digestWork(w.slug, w.title, w.authorId, w.visibility, w.status) != digestWork(pg[0] as String?, pg[1] as String?, pg[2] as Long, pg[3] as String?, pg[4] as String?)) {
                        mismatches.add(obj("entity" to "work", "key" to w.id.toString(), "reason" to "digest_mismatch"))
                    }
                }

                val chapters = m.rows("select id, work_id, number, title, body from legacy_chapters order by id") { rs ->
                    LegacyChapter(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getString(5) ?: "", "")
                }
                counts["chapters"] = chapters.size
                for (ch in chapters) {
                    val pg = c.one("select ch.work_id, ch.number, ch.title, cr.paragraphs::text from chapters ch left join chapter_revisions cr on cr.revision_id = ch.current_revision_id where ch.chapter_id = ?", ch.id) { rs ->
                        arrayOf<Any?>(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4))
                    }
                    if (pg == null) mismatches.add(obj("entity" to "chapter", "key" to ch.id.toString(), "reason" to "missing_in_postgres"))
                    else {
                        val pgBody = parseParagraphs(pg[3] as String?).firstOrNull()?.text ?: ""
                        if (digestChapter(ch.workId, ch.number, ch.title, ch.body) != digestChapter(pg[0] as Long, pg[1] as Int, pg[2] as String?, pgBody)) {
                            mismatches.add(obj("entity" to "chapter", "key" to ch.id.toString(), "reason" to "digest_mismatch"))
                        }
                    }
                }

                val anns = m.rows("select id, chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body from legacy_annotations order by id") { rs ->
                    LegacyAnnotation(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getInt(5), rs.getInt(6), rs.getString(7) ?: "", "")
                }
                counts["annotations"] = anns.size
                for (a in anns) {
                    val pg = c.one("select chapter_id, author_id, paragraph_id, start_grapheme, end_grapheme, body from annotations where annotation_id = ?", a.id) { rs ->
                        arrayOf<Any?>(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getString(6))
                    }
                    if (pg == null) mismatches.add(obj("entity" to "annotation", "key" to a.id.toString(), "reason" to "missing_in_postgres"))
                    else if (digestAnnotation(a.chapterId, a.authorId, a.paragraphId, a.start, a.end, a.body) != digestAnnotation(pg[0] as Long, pg[1] as Long, pg[2] as String?, pg[3] as Int, pg[4] as Int, pg[5] as String?)) {
                        mismatches.add(obj("entity" to "annotation", "key" to a.id.toString(), "reason" to "digest_mismatch"))
                    }
                }
            }
        }
        val ok = mismatches.isEmpty()
        val state = if (ok) "legacy" else "refused"
        db.withConn { c -> c.exec("update migration_control set state = ?, reconcile_ok = ?, updated_at = now() where id = 1", state, ok) }
        val resp = obj(
            "ok" to ok, "state" to state,
            "counts" to obj("users" to counts["users"], "works" to counts["works"], "chapters" to counts["chapters"], "annotations" to counts["annotations"]),
            "mismatches" to arr(mismatches)
        )
        return Pair(if (ok) 0 else 2, resp.toString())
    }

    private fun cutover(cfg: Config, db: Db): Pair<Int, String> {
        val ctl = db.withConn { control(it) }
        if (ctl.state != "legacy" || !ctl.reconcileOk) return refused("conflict", "cutover requires state 'legacy' with reconcile_ok=true")
        db.maria().use { m -> m.createStatement().use { st -> st.execute("SET GLOBAL read_only = ON") } }
        db.withConn { c -> c.exec("update migration_control set state = 'cutover', legacy_read_only = true, updated_at = now() where id = 1") }
        return Pair(0, obj("state" to "cutover", "legacy_read_only" to true).toString())
    }

    private fun rollback(cfg: Config, db: Db): Pair<Int, String> {
        val ctl = db.withConn { control(it) }
        if (ctl.state != "cutover") return refused("conflict", "rollback requires state 'cutover'")
        db.maria().use { m -> m.createStatement().use { st -> st.execute("SET GLOBAL read_only = OFF") } }
        db.withConn { c -> c.exec("update migration_control set state = 'rolled_back', legacy_read_only = false, updated_at = now() where id = 1") }
        return Pair(0, obj("state" to "rolled_back", "legacy_read_only" to false).toString())
    }

    private fun status(db: Db): Pair<Int, String> {
        val ctl = db.withConn { control(it) }
        val cps = db.withConn { c ->
            c.rows("select name, last_id, updated_at from migration_checkpoint order by name") { rs ->
                obj("name" to rs.getString(1), "last_id" to rs.getLong(2), "updated_at" to rs.getTimestamp(3)?.toInstant()?.toString())
            }
        }
        val resp = obj(
            "control" to obj("state" to ctl.state, "legacy_read_only" to ctl.legacyReadOnly, "reconcile_ok" to ctl.reconcileOk),
            "checkpoints" to arr(cps)
        )
        return Pair(0, resp.toString())
    }

    fun run(cfg: Config, db: Db, command: String, args: JsonNode): Pair<Int, String> {
        return try {
            when (command) {
                "backfill" -> {
                    val node = args.get("max_rows")
                    val maxRows = if (node == null || node.isNull) Int.MAX_VALUE else when {
                        node.isIntegralNumber -> node.asInt()
                        node.isTextual -> node.asText().toIntOrNull() ?: fail(400, "invalid", "max_rows must be an integer")
                        else -> fail(400, "invalid", "max_rows must be an integer")
                    }
                    backfill(cfg, db, maxRows)
                }
                "reconcile" -> reconcile(db)
                "cutover" -> cutover(cfg, db)
                "rollback" -> rollback(cfg, db)
                "status" -> status(db)
                else -> Pair(1, obj("error" to obj("code" to "unknown_command", "message" to "unknown migration command: " + command)).toString())
            }
        } catch (e: ApiException) {
            Pair(2, obj("error" to obj("code" to e.code, "message" to e.message)).toString())
        } catch (e: Throwable) {
            System.err.println("migration failed: " + e)
            Pair(1, obj("error" to obj("code" to "migration_failed", "message" to (e.message ?: e.toString()))).toString())
        }
    }
}
