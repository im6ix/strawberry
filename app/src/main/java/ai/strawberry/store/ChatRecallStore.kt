package ai.strawberry.store

import android.database.sqlite.SQLiteDatabase

/** Deterministic FTS/LIKE recall search and index maintenance for accessible threads. */
internal object RecallIndex {
    private const val MAX_SEARCH_LIMIT = 10
    private const val MAX_LIKE_ROWS = 50
    private const val SNIPPET_CHARS = 180
    private const val SNIPPET_CONTEXT = 60

    /** Optional FTS index; search falls back to LIKE if FTS is unavailable. */
    fun ensure(db: SQLiteDatabase) {
        try {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS recall_fts USING fts4(" +
                    "doc_type, thread_id, ref_id, body)",
            )
        } catch (_: Exception) {
            // Some SQLite builds omit FTS; recall still works via LIKE.
        }
    }

    fun rebuild(db: SQLiteDatabase) {
        if (!ftsTableExists(db)) return
        try {
            db.execSQL("DELETE FROM recall_fts")
            db.execSQL(
                "INSERT INTO recall_fts(doc_type, thread_id, ref_id, body) " +
                    "SELECT 'message', thread_id, id, content FROM messages",
            )
            db.execSQL(
                "INSERT INTO recall_fts(doc_type, thread_id, ref_id, body) " +
                    "SELECT 'summary', id, id, summary FROM threads " +
                    "WHERE summary IS NOT NULL AND trim(summary) != ''",
            )
        } catch (_: Exception) {
            // Leave FTS unpopulated; search falls back to LIKE.
        }
    }

    fun search(
        db: SQLiteDatabase,
        accessible: List<AgentThread>,
        query: String,
        limit: Int,
    ): List<HistoryHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || accessible.isEmpty()) return emptyList()
        val tokens = tokenizeQuery(trimmed)
        if (tokens.isEmpty()) return emptyList()
        val byId = accessible.associateBy { it.id }
        val capped = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val hits = searchFts(db, tokens, byId) ?: searchLike(db, tokens, byId)
        return hits.take(capped)
    }

    fun upsert(
        db: SQLiteDatabase,
        docType: String,
        threadId: Long,
        refId: Long,
        body: String,
    ) = withFts(db) {
        db.delete(
            "recall_fts",
            "doc_type = ? AND ref_id = ?",
            arrayOf(docType, refId.toString()),
        )
        db.execSQL(
            "INSERT INTO recall_fts(doc_type, thread_id, ref_id, body) VALUES (?, ?, ?, ?)",
            arrayOf(docType, threadId.toString(), refId.toString(), body),
        )
    }

    fun deleteMessage(db: SQLiteDatabase, messageId: Long) =
        deleteWhere(db, "doc_type = 'message' AND ref_id = ?", arrayOf(messageId.toString()))

    fun deleteSummary(db: SQLiteDatabase, threadId: Long) =
        deleteWhere(db, "doc_type = 'summary' AND ref_id = ?", arrayOf(threadId.toString()))

    fun deleteThread(db: SQLiteDatabase, threadId: Long) =
        deleteWhere(db, "thread_id = ?", arrayOf(threadId.toString()))

    fun clear(db: SQLiteDatabase) = deleteWhere(db, null, null)

    private fun deleteWhere(db: SQLiteDatabase, where: String?, args: Array<String>?) =
        withFts(db) { db.delete("recall_fts", where, args) }

    private fun withFts(db: SQLiteDatabase, block: () -> Unit) {
        if (!ftsTableExists(db)) return
        try {
            block()
        } catch (_: Exception) {
            // Search falls back to LIKE when FTS maintenance fails.
        }
    }

    private fun ftsTableExists(db: SQLiteDatabase): Boolean =
        try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'recall_fts' LIMIT 1",
                null,
            ).use { it.moveToFirst() }
        } catch (_: Exception) {
            false
        }

    private fun searchFts(
        db: SQLiteDatabase,
        tokens: List<String>,
        accessible: Map<Long, AgentThread>,
    ): List<HistoryHit>? {
        if (!ftsTableExists(db)) return null
        return try {
            val match = tokens.joinToString(" AND ") { token ->
                "\"" + token.replace("\"", "\"\"") + "\""
            }
            val hits = mutableListOf<HistoryHit>()
            db.rawQuery(
                "SELECT doc_type, thread_id, body FROM recall_fts WHERE body MATCH ?",
                arrayOf(match),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val threadId = cursor.getString(1)?.toLongOrNull() ?: continue
                    val thread = accessible[threadId] ?: continue
                    val source = cursor.getString(0).orEmpty()
                    val body = cursor.getString(2).orEmpty()
                    hits += HistoryHit(
                        threadId = threadId,
                        threadTitle = recallTitle(thread),
                        updatedAt = thread.updatedAt,
                        source = source,
                        snippet = recallSnippet(body, tokens),
                    )
                }
            }
            sortedHits(hits)
        } catch (_: Exception) {
            null
        }
    }

    private fun searchLike(
        db: SQLiteDatabase,
        tokens: List<String>,
        accessible: Map<Long, AgentThread>,
    ): List<HistoryHit> {
        val ids = accessible.keys.toList()
        val idPlaceholders = ids.joinToString(",") { "?" }
        val likeArgs = tokens.map { "%$it%" }
        val contentMatch = tokens.joinToString(" AND ") { "content LIKE ?" }
        val summaryMatch = tokens.joinToString(" AND ") { "summary LIKE ?" }
        val hits = mutableListOf<HistoryHit>()

        db.rawQuery(
            "SELECT m.thread_id, m.content FROM messages m " +
                "WHERE m.thread_id IN ($idPlaceholders) AND $contentMatch " +
                "ORDER BY m.id DESC LIMIT ?",
            (ids.map { it.toString() } + likeArgs + MAX_LIKE_ROWS.toString()).toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val threadId = cursor.getLong(0)
                val thread = accessible[threadId] ?: continue
                hits += HistoryHit(
                    threadId = threadId,
                    threadTitle = recallTitle(thread),
                    updatedAt = thread.updatedAt,
                    source = "message",
                    snippet = recallSnippet(cursor.getString(1).orEmpty(), tokens),
                )
            }
        }

        db.rawQuery(
            "SELECT id, summary FROM threads " +
                "WHERE id IN ($idPlaceholders) AND summary IS NOT NULL AND $summaryMatch",
            (ids.map { it.toString() } + likeArgs).toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val threadId = cursor.getLong(0)
                val thread = accessible[threadId] ?: continue
                hits += HistoryHit(
                    threadId = threadId,
                    threadTitle = recallTitle(thread),
                    updatedAt = thread.updatedAt,
                    source = "summary",
                    snippet = recallSnippet(cursor.getString(1).orEmpty(), tokens),
                )
            }
        }
        return sortedHits(hits)
    }

    private fun sortedHits(hits: List<HistoryHit>): List<HistoryHit> =
        hits.sortedWith(
            compareByDescending<HistoryHit> { it.updatedAt }
                .thenByDescending { it.threadId }
                .thenBy { it.source },
        )

    private fun tokenizeQuery(query: String): List<String> =
        Regex("[\\p{L}\\p{N}_]+")
            .findAll(query)
            .map { it.value }
            .filter { it.isNotBlank() }
            .take(8)
            .toList()

    private fun recallTitle(thread: AgentThread): String =
        thread.title.trim().ifBlank { "Untitled thread" }

    private fun recallSnippet(body: String, tokens: List<String>): String {
        val normalized = body.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return ""
        if (normalized.length <= SNIPPET_CHARS) return normalized
        val lower = normalized.lowercase()
        val matchIndex = tokens.asSequence()
            .map { lower.indexOf(it.lowercase()) }
            .filter { it >= 0 }
            .minOrNull()
            ?: 0
        val start = (matchIndex - SNIPPET_CONTEXT).coerceAtLeast(0)
        val prefix = if (start > 0) "…" else ""
        val maxBody = SNIPPET_CHARS - prefix.length - 1
        val raw = normalized.substring(start, (start + maxBody).coerceAtMost(normalized.length))
        val suffix = if (start + raw.length < normalized.length) "…" else ""
        return prefix + raw.take((SNIPPET_CHARS - prefix.length - suffix.length).coerceAtLeast(0)) + suffix
    }
}
