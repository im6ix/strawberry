package ai.strawberry.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** One persisted message; [attachmentPath] and [attachmentMime] are set only when a file was attached. */
data class StoredMessage(
    val role: String,
    val content: String,
    val attachmentPath: String? = null,
    val attachmentMime: String? = null,
    /** The speaking agent for agent messages; null for user and system messages. */
    val senderAgentId: Long? = null,
)

/** A stored message together with its stable SQLite id, used by summaries and recall. */
data class StoredThreadMessage(
    val id: Long,
    val message: StoredMessage,
)

data class ThreadSummaryState(
    val summary: String?,
    val throughMessageId: Long?,
)

/** One bounded recall search result over an accessible thread's messages or summary. */
data class HistoryHit(
    val threadId: Long,
    val threadTitle: String,
    val updatedAt: Long,
    val source: String,
    val snippet: String,
)

/** One row of the home history list, derived from a thread's messages and never stored itself. */
data class ChatSummary(
    val id: Long,
    val createdAt: Long,
    val title: String,
    val preview: String,
    val sourceCount: Int,
    val answered: Boolean,
    val kind: String = "direct",
    val ownerAgentId: Long? = null,
    val isMain: Boolean = false,
    val agentName: String? = null,
    val agentEmoji: String? = null,
    val agentColor: String? = null,
    val memberNames: List<String> = emptyList(),
    val updatedAt: Long = createdAt,
)

/** Persists agents' threads and transcripts in raw SQLite, including the v1/v2 migration. */
open class ChatStore(context: android.content.Context) {

    private val helper = ConversationSchema.open(context)

    init {
        ConversationSchema.ensureSeeded(helper.writableDatabase)
    }

    val readableDatabase: SQLiteDatabase get() = helper.readableDatabase
    val writableDatabase: SQLiteDatabase get() = helper.writableDatabase

    fun close() = helper.close()

    fun strawberryAgentId(): Long =
        ConversationSchema.existingSupervisorId(writableDatabase)
            ?: error("Strawberry supervisor is not seeded")

    fun ensureStrawberrySeeded() {
        ConversationSchema.ensureSeeded(writableDatabase)
    }

    // ---- Agents' main threads and generic threads ----

    fun thread(id: Long): AgentThread? =
        readableDatabase.query(
            "threads",
            THREAD_COLUMNS,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.toThread() else null }

    fun threadExists(id: Long): Boolean = thread(id) != null

    fun chatExists(chatId: Long): Boolean = threadExists(chatId)

    fun threads(): List<AgentThread> =
        readableDatabase.query(
            "threads",
            THREAD_COLUMNS,
            null,
            null,
            null,
            null,
            "created_at DESC, id DESC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toThread()) } }

    fun mainThread(agentId: Long): AgentThread {
        val existing = readableDatabase.query(
            "threads",
            THREAD_COLUMNS,
            "kind = ? AND owner_agent_id = ? AND is_main = 1",
            arrayOf(ThreadKind.DIRECT.db(), agentId.toString()),
            null,
            null,
            "id ASC",
            "1",
        ).use { if (it.moveToFirst()) it.toThread() else null }
        if (existing != null) return existing
        val now = System.currentTimeMillis()
        val title = if (agentId == ConversationSchema.existingSupervisorId(writableDatabase)) {
            ConversationSchema.STRAWBERRY_NAME
        } else {
            ""
        }
        val id = writableDatabase.insertOrThrow(
            "threads",
            null,
            ContentValues().apply {
                put("kind", ThreadKind.DIRECT.db())
                put("title", title)
                put("title_custom", if (title.isNotBlank()) 1 else 0)
                put("owner_agent_id", agentId)
                put("is_main", 1)
                put("created_at", now)
                put("updated_at", now)
            },
        )
        return checkNotNull(thread(id))
    }

    fun createMainThread(agentId: Long, title: String = "", now: Long = System.currentTimeMillis()): AgentThread {
        mainThread(agentId)
        if (title.isNotBlank()) updateThreadTitleInternal(mainThread(agentId).id, title, now)
        return checkNotNull(thread(mainThread(agentId).id))
    }

    fun newThread(
        agentId: Long,
        title: String = "",
        now: Long = System.currentTimeMillis(),
    ): AgentThread {
        val id = writableDatabase.insertOrThrow(
            "threads",
            null,
            ContentValues().apply {
                put("kind", ThreadKind.DIRECT.db())
                put("title", title.trim())
                put("title_custom", if (title.isNotBlank()) 1 else 0)
                put("owner_agent_id", agentId)
                put("is_main", 0)
                put("created_at", now)
                put("updated_at", now)
            },
        )
        return checkNotNull(thread(id))
    }

    /** Legacy v1 chat creation: a new direct thread for Strawberry. */
    fun newChat(): Long = newThread(strawberryAgentId()).id

    fun createGroupThread(
        memberIds: List<Long>,
        title: String = "",
        now: Long = System.currentTimeMillis(),
    ): AgentThread {
        val unique = memberIds.distinct().filter { id -> agentExists(id) }
        require(unique.isNotEmpty()) { "a group chat needs at least one member agent" }
        val names = agentNames(unique)
        val resolvedTitle = title.trim().ifEmpty { names.joinToString(", ") }
        val db = writableDatabase
        var threadId = 0L
        db.beginTransaction()
        try {
            threadId = db.insertOrThrow(
                "threads",
                null,
                ContentValues().apply {
                    put("kind", ThreadKind.GROUP.db())
                    putNull("owner_agent_id")
                    put("title", resolvedTitle)
                    put("title_custom", 1)
                    put("is_main", 0)
                    put("created_at", now)
                    put("updated_at", now)
                },
            )
            unique.forEach { agentId ->
                db.insertWithOnConflict(
                    "thread_members",
                    null,
                    ContentValues().apply {
                        put("thread_id", threadId)
                        put("agent_id", agentId)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return checkNotNull(thread(threadId))
    }

    fun members(threadId: Long): List<Long> =
        readableDatabase.query(
            "thread_members",
            arrayOf("agent_id"),
            "thread_id = ?",
            arrayOf(threadId.toString()),
            null,
            null,
            "agent_id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    fun addMember(threadId: Long, agentId: Long) {
        if (!threadExists(threadId) || !agentExists(agentId)) return
        writableDatabase.insertWithOnConflict(
            "thread_members",
            null,
            ContentValues().apply {
                put("thread_id", threadId)
                put("agent_id", agentId)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        touchThread(threadId)
    }

    fun removeMember(threadId: Long, agentId: Long) {
        writableDatabase.delete(
            "thread_members",
            "thread_id = ? AND agent_id = ?",
            arrayOf(threadId.toString(), agentId.toString()),
        )
        touchThread(threadId)
    }

    fun isMember(threadId: Long, agentId: Long): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM thread_members WHERE thread_id = ? AND agent_id = ? LIMIT 1",
            arrayOf(threadId.toString(), agentId.toString()),
        ).use { it.moveToFirst() }

    fun threadOwnerAgentId(threadId: Long): Long? =
        readableDatabase.rawQuery(
            "SELECT owner_agent_id FROM threads WHERE id = ? LIMIT 1",
            arrayOf(threadId.toString()),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    fun updateThreadTitle(threadId: Long, title: String) {
        updateThreadTitleInternal(threadId, title, System.currentTimeMillis())
    }

    // ---- Thread summaries and recall ----

    fun threadSummary(threadId: Long): ThreadSummaryState? =
        readableDatabase.query(
            "threads",
            arrayOf("summary", "summary_through_message_id"),
            "id = ?",
            arrayOf(threadId.toString()),
            null,
            null,
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            ThreadSummaryState(
                summary = if (cursor.isNull(0)) null else cursor.getString(0),
                throughMessageId = if (cursor.isNull(1)) null else cursor.getLong(1),
            )
        }

    /**
     * Atomically saves a rolling summary when the thread and summarized messages still match
     * the caller's snapshot. Returns false when an edit/delete raced the summarizer.
     */
    fun commitSummary(
        threadId: Long,
        expectedOldWatermark: Long?,
        throughMessageId: Long,
        expectedMessagesThrough: Int,
        summary: String,
    ): Boolean {
        val clean = summary.trim()
        if (clean.isEmpty()) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            var currentWatermark: Long? = null
            var exists = false
            db.rawQuery(
                "SELECT summary_through_message_id FROM threads WHERE id = ? LIMIT 1",
                arrayOf(threadId.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    exists = true
                    currentWatermark = if (cursor.isNull(0)) null else cursor.getLong(0)
                }
            }
            if (!exists || currentWatermark != expectedOldWatermark) return false
            val throughExists = db.rawQuery(
                "SELECT 1 FROM messages WHERE thread_id = ? AND id = ? LIMIT 1",
                arrayOf(threadId.toString(), throughMessageId.toString()),
            ).use { it.moveToFirst() }
            if (!throughExists) return false
            val countThrough = db.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE thread_id = ? AND id <= ?",
                arrayOf(threadId.toString(), throughMessageId.toString()),
            ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
            if (countThrough != expectedMessagesThrough) return false
            db.update(
                "threads",
                ContentValues().apply {
                    put("summary", clean)
                    put("summary_through_message_id", throughMessageId)
                },
                "id = ?",
                arrayOf(threadId.toString()),
            )
            ftsUpsert(db, "summary", threadId, threadId, clean)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun invalidateSummary(threadId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            invalidateSummaryInternal(db, threadId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun messageRows(threadId: Long): List<StoredThreadMessage> {
        val rows = readableDatabase.query(
            "messages",
            arrayOf("id", "role", "content", "attachment_path", "attachment_mime", "sender_agent_id"),
            "thread_id = ?",
            arrayOf(threadId.toString()),
            null,
            null,
            "id ASC",
        )
        val out = mutableListOf<StoredThreadMessage>()
        rows.use { cursor ->
            while (cursor.moveToNext()) {
                out += StoredThreadMessage(
                    id = cursor.getLong(0),
                    message = StoredMessage(
                        role = cursor.getString(1),
                        content = cursor.getString(2),
                        attachmentPath = cursor.getString(3),
                        attachmentMime = cursor.getString(4),
                        senderAgentId = if (cursor.isNull(5)) null else cursor.getLong(5),
                    ),
                )
            }
        }
        return out
    }

    fun accessibleThread(threadId: Long, agentId: Long): AgentThread? {
        val candidate = thread(threadId) ?: return null
        val allowed = when (candidate.kind) {
            ThreadKind.DIRECT -> candidate.ownerAgentId == agentId
            ThreadKind.GROUP -> isMember(threadId, agentId)
        }
        return candidate.takeIf { allowed }
    }

    fun searchHistory(agentId: Long, query: String, limit: Int = DEFAULT_SEARCH_LIMIT): List<HistoryHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val accessible = threadsForAgent(agentId)
        if (accessible.isEmpty()) return emptyList()
        val byId = accessible.associateBy { it.id }
        val capped = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val tokens = tokenizeQuery(trimmed)
        if (tokens.isEmpty()) return emptyList()
        val ftsHits = searchHistoryFts(tokens, byId)
        val hits = ftsHits ?: searchHistoryLike(tokens, byId)
        return hits.take(capped)
    }

    private fun updateThreadTitleInternal(threadId: Long, title: String, now: Long) {
        writableDatabase.update(
            "threads",
            ContentValues().apply {
                put("title", title)
                put("title_custom", 1)
                put("updated_at", now)
            },
            "id = ?",
            arrayOf(threadId.toString()),
        )
    }

    fun deleteThread(threadId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ftsDeleteThread(db, threadId)
            db.delete("messages", "thread_id = ?", arrayOf(threadId.toString()))
            db.delete("thread_members", "thread_id = ?", arrayOf(threadId.toString()))
            db.delete("threads", "id = ?", arrayOf(threadId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun threadsForAgent(agentId: Long): List<AgentThread> =
        readableDatabase.rawQuery(
            "SELECT * FROM threads WHERE (kind = 'direct' AND owner_agent_id = ?) " +
                "OR (kind = 'group' AND id IN (SELECT thread_id FROM thread_members WHERE agent_id = ?)) " +
                "ORDER BY updated_at DESC, id DESC",
            arrayOf(agentId.toString(), agentId.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toThread()) } }

    // ---- Messages ----

    open fun saveMessage(
        chatId: Long,
        role: String,
        content: String,
        attachmentPath: String? = null,
        attachmentMime: String? = null,
    ): Long = saveMessage(chatId, null, role, content, attachmentPath, attachmentMime)

    /** Saves a message and updates its thread in one transaction, including optional sender attribution. */
    open fun saveMessage(
        threadId: Long,
        senderAgentId: Long?,
        role: String,
        content: String,
        attachmentPath: String? = null,
        attachmentMime: String? = null,
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow(
                "messages",
                null,
                ContentValues().apply {
                    put("thread_id", threadId)
                    if (senderAgentId == null) putNull("sender_agent_id") else put("sender_agent_id", senderAgentId)
                    put("role", role)
                    put("content", content)
                    putNullableString("attachment_path", attachmentPath)
                    putNullableString("attachment_mime", attachmentMime)
                },
            )
            ftsUpsert(db, "message", threadId, id, content)
            val now = System.currentTimeMillis()
            val (existingTitle, existingCustom) = db.rawQuery(
                "SELECT title, title_custom FROM threads WHERE id = ? LIMIT 1",
                arrayOf(threadId.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() to (cursor.getInt(1) != 0) else "" to false
            }
            val values = ContentValues().apply {
                put("updated_at", now)
                if (role == "user" && existingTitle.isBlank() && !existingCustom) {
                    put("title", content.trim())
                    put("title_custom", 0)
                }
            }
            db.update("threads", values, "id = ?", arrayOf(threadId.toString()))
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /** Saves an agent-authored message attributed to [senderAgentId]. */
    open fun saveAgentMessage(
        threadId: Long,
        senderAgentId: Long?,
        role: String,
        content: String,
        attachmentPath: String? = null,
        attachmentMime: String? = null,
    ): Long = saveMessage(threadId, senderAgentId, role, content, attachmentPath, attachmentMime)

    fun deleteMessage(id: Long) {
        val db = writableDatabase
        val threadId = db.rawQuery(
            "SELECT thread_id FROM messages WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return
        db.beginTransaction()
        try {
            ftsDeleteMessage(db, id)
            db.delete("messages", "id = ?", arrayOf(id.toString()))
            invalidateSummaryIfMessageAtOrBeforeWatermark(db, threadId, id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshDerivedTitle(threadId)
    }

    /** Direct threads derive their title from their first user message unless the title was explicitly set. */
    private fun refreshDerivedTitle(threadId: Long) {
        data class TitleState(
            val kind: String,
            val isMain: Boolean,
            val titleCustom: Boolean,
            val isSupervisor: Boolean,
        )
        val db = writableDatabase
        val thread = db.rawQuery(
            "SELECT t.kind, t.is_main, t.title_custom, a.is_supervisor FROM threads t " +
                "LEFT JOIN agents a ON a.id = t.owner_agent_id WHERE t.id = ? LIMIT 1",
            arrayOf(threadId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return
            TitleState(
                kind = cursor.getString(0),
                isMain = cursor.getInt(1) != 0,
                titleCustom = cursor.getInt(2) != 0,
                isSupervisor = !cursor.isNull(3) && cursor.getInt(3) != 0,
            )
        }
        if (thread.kind != ThreadKind.DIRECT.db() || thread.titleCustom ||
            (thread.isMain && thread.isSupervisor)
        ) return
        val title = db.rawQuery(
            "SELECT content FROM messages WHERE thread_id = ? AND role = 'user' ORDER BY id ASC LIMIT 1",
            arrayOf(threadId.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty().trim() else "" }
        db.update(
            "threads",
            ContentValues().apply { put("title", title) },
            "id = ?",
            arrayOf(threadId.toString()),
        )
    }

    private fun rowIdAt(threadId: Long, index: Int): Long? = readableDatabase.rawQuery(
        "SELECT id FROM messages WHERE thread_id = ? ORDER BY id ASC LIMIT 1 OFFSET ?",
        arrayOf(threadId.toString(), index.toString()),
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    /** Deletes exactly the row at [index] (0-based in insertion order), even with duplicate text. */
    fun deleteMessageAt(threadId: Long, index: Int) {
        val id = rowIdAt(threadId, index) ?: return
        deleteMessage(id)
    }

    fun messages(threadId: Long): List<StoredMessage> =
        messageRows(threadId).map { it.message }

    /** History rows, newest activity first: stored title or first user message, preview last assistant. */
    fun summaries(): List<ChatSummary> = querySummaries(includeEmptyMain = false)

    /** The permanent Strawberry default chat row, even while its main thread is empty. */
    fun defaultChatSummary(): ChatSummary? {
        val strawberryId = runCatching { strawberryAgentId() }.getOrNull() ?: return null
        val main = mainThread(strawberryId)
        val summary = querySummaries(includeEmptyMain = true).firstOrNull { it.id == main.id }
            ?: return null
        return summary.copy(title = summary.title.ifBlank { ConversationSchema.STRAWBERRY_NAME })
    }

    private fun querySummaries(includeEmptyMain: Boolean): List<ChatSummary> {
        data class Accum(
            var id: Long = 0L,
            var createdAt: Long = 0L,
            var updatedAt: Long = 0L,
            var kind: String = "direct",
            var storedTitle: String = "",
            var ownerAgentId: Long? = null,
            var isMain: Boolean = false,
            var agentName: String? = null,
            var agentEmoji: String? = null,
            var agentColor: String? = null,
            var firstUserTitle: String? = null,
            var preview: String = "",
            var answered: Boolean = false,
            var sourceCount: Int = 0,
            var hasMessage: Boolean = false,
        )

        val rows = readableDatabase.rawQuery(
            "SELECT t.id, t.created_at, t.updated_at, t.kind, t.title, t.owner_agent_id, t.is_main, " +
                "a.name, a.avatar_emoji, a.avatar_color, m.role, m.content " +
                "FROM threads t " +
                "LEFT JOIN agents a ON a.id = t.owner_agent_id " +
                "LEFT JOIN messages m ON m.thread_id = t.id " +
                "ORDER BY t.updated_at DESC, t.id DESC, m.id ASC",
            null,
        )
        val out = mutableListOf<ChatSummary>()
        var current: Accum? = null
        fun finish() {
            val acc = current ?: return
            // Main threads stay invisible in Home history until they have a message; the
            // permanent Strawberry default chat is surfaced separately by defaultChatSummary().
            if (!acc.hasMessage && acc.isMain && !includeEmptyMain) return
            // A set thread/group title wins; only untitled threads derive from the first user message.
            val title = acc.storedTitle.ifBlank { acc.firstUserTitle.orEmpty() }
            val members = if (acc.kind == ThreadKind.GROUP.name.lowercase()) {
                agentNames(members(acc.id))
            } else {
                emptyList()
            }
            out += ChatSummary(
                id = acc.id,
                createdAt = acc.createdAt,
                title = title,
                preview = acc.preview,
                sourceCount = acc.sourceCount,
                answered = acc.answered,
                kind = acc.kind,
                ownerAgentId = acc.ownerAgentId,
                isMain = acc.isMain,
                agentName = acc.agentName,
                agentEmoji = acc.agentEmoji,
                agentColor = acc.agentColor,
                memberNames = members,
                updatedAt = acc.updatedAt,
            )
        }
        rows.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                if (current?.id != id) {
                    finish()
                    current = Accum(
                        id = id,
                        createdAt = cursor.getLong(1),
                        updatedAt = cursor.getLong(2),
                        kind = cursor.getString(3),
                        storedTitle = cursor.getString(4),
                        ownerAgentId = if (cursor.isNull(5)) null else cursor.getLong(5),
                        isMain = cursor.getInt(6) != 0,
                        agentName = if (cursor.isNull(7)) null else cursor.getString(7),
                        agentEmoji = if (cursor.isNull(8)) null else cursor.getString(8),
                        agentColor = if (cursor.isNull(9)) null else cursor.getString(9),
                    )
                }
                val acc = current
                if (cursor.isNull(10)) continue
                acc.hasMessage = true
                val role = cursor.getString(10)
                val content = cursor.getString(11)
                if (role == "user" && acc.firstUserTitle == null) acc.firstUserTitle = content
                if (role == "assistant") {
                    acc.preview = content
                    acc.answered = true
                    acc.sourceCount += URL.findAll(content).count()
                }
            }
            finish()
        }
        return out
    }

    /** Deletes the row at [index] and every later row in the same thread. */
    fun deleteFromAt(threadId: Long, index: Int) {
        val targetId = rowIdAt(threadId, index) ?: return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deletedIds = mutableListOf<Long>()
            db.rawQuery(
                "SELECT id FROM messages WHERE thread_id = ? AND id >= ?",
                arrayOf(threadId.toString(), targetId.toString()),
            ).use { cursor -> while (cursor.moveToNext()) deletedIds += cursor.getLong(0) }
            deletedIds.forEach { ftsDeleteMessage(db, it) }
            db.delete(
                "messages",
                "thread_id = ? AND id >= ?",
                arrayOf(threadId.toString(), targetId.toString()),
            )
            invalidateSummaryIfMessageAtOrBeforeWatermark(db, threadId, targetId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshDerivedTitle(threadId)
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ftsClear(db)
            db.delete("messages", null, null)
            db.delete("thread_members", null, null)
            db.delete("threads", null, null)
            val agentIds = mutableListOf<Long>()
            db.rawQuery("SELECT id FROM agents ORDER BY id ASC", null).use { cursor ->
                while (cursor.moveToNext()) agentIds += cursor.getLong(0)
            }
            val now = System.currentTimeMillis()
            val strawberryId = ConversationSchema.existingSupervisorId(db)
            agentIds.forEach { agentId ->
                db.insertOrThrow(
                    "threads",
                    null,
                    ContentValues().apply {
                        put("kind", ThreadKind.DIRECT.db())
                        put("title", if (agentId == strawberryId) ConversationSchema.STRAWBERRY_NAME else "")
                        put("title_custom", if (agentId == strawberryId) 1 else 0)
                        put("owner_agent_id", agentId)
                        put("is_main", 1)
                        put("created_at", now)
                        put("updated_at", now)
                    },
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun touchThread(threadId: Long) {
        writableDatabase.update(
            "threads",
            ContentValues().apply { put("updated_at", System.currentTimeMillis()) },
            "id = ?",
            arrayOf(threadId.toString()),
        )
    }

    private fun agentExists(agentId: Long): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM agents WHERE id = ? LIMIT 1",
            arrayOf(agentId.toString()),
        ).use { it.moveToFirst() }

    private fun agentNames(ids: List<Long>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        ids.forEach { id ->
            readableDatabase.rawQuery(
                "SELECT name FROM agents WHERE id = ? LIMIT 1",
                arrayOf(id.toString()),
            ).use { if (it.moveToFirst()) out += it.getString(0) }
        }
        return out
    }

    private fun android.database.Cursor.toThread(): AgentThread = AgentThread(
        id = getLong(getColumnIndexOrThrow("id")),
        kind = ThreadKind.fromDb(getString(getColumnIndexOrThrow("kind"))),
        title = getString(getColumnIndexOrThrow("title")),
        ownerAgentId = if (isNull(getColumnIndexOrThrow("owner_agent_id"))) {
            null
        } else {
            getLong(getColumnIndexOrThrow("owner_agent_id"))
        },
        isMain = getInt(getColumnIndexOrThrow("is_main")) != 0,
        summary = nullableString("summary"),
        summaryThroughMessageId = nullableLong("summary_through_message_id"),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
    )

    private fun android.database.Cursor.nullableString(name: String): String? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getString(index)
    }

    private fun android.database.Cursor.nullableLong(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getLong(index)
    }

    private fun ContentValues.putNullableString(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun invalidateSummaryIfMessageAtOrBeforeWatermark(
        db: SQLiteDatabase,
        threadId: Long,
        deletedMessageId: Long,
    ) {
        val watermark = db.rawQuery(
            "SELECT summary_through_message_id FROM threads WHERE id = ? LIMIT 1",
            arrayOf(threadId.toString()),
        ).use {
            if (!it.moveToFirst() || it.isNull(0)) null else it.getLong(0)
        }
        if (watermark != null && deletedMessageId <= watermark) {
            invalidateSummaryInternal(db, threadId)
        }
    }

    private fun invalidateSummaryInternal(db: SQLiteDatabase, threadId: Long) {
        db.update(
            "threads",
            ContentValues().apply {
                putNull("summary")
                putNull("summary_through_message_id")
            },
            "id = ?",
            arrayOf(threadId.toString()),
        )
        ftsDeleteSummary(db, threadId)
    }

    private fun tokenizeQuery(query: String): List<String> =
        Regex("[\\p{L}\\p{N}_]+")
            .findAll(query)
            .map { it.value }
            .filter { it.isNotBlank() }
            .take(8)
            .toList()

    private fun searchHistoryFts(
        tokens: List<String>,
        accessible: Map<Long, AgentThread>,
    ): List<HistoryHit>? {
        val db = readableDatabase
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
            hits.sortedWith(
                compareByDescending<HistoryHit> { it.updatedAt }
                    .thenByDescending { it.threadId }
                    .thenBy { it.source },
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun searchHistoryLike(
        tokens: List<String>,
        accessible: Map<Long, AgentThread>,
    ): List<HistoryHit> {
        if (accessible.isEmpty()) return emptyList()
        val db = readableDatabase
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
        return hits.sortedWith(
            compareByDescending<HistoryHit> { it.updatedAt }
                .thenByDescending { it.threadId }
                .thenBy { it.source },
        )
    }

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

    private fun ftsTableExists(db: SQLiteDatabase): Boolean =
        try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'recall_fts' LIMIT 1",
                null,
            ).use { it.moveToFirst() }
        } catch (_: Exception) {
            false
        }

    private fun ftsUpsert(
        db: SQLiteDatabase,
        docType: String,
        threadId: Long,
        refId: Long,
        body: String,
    ) {
        if (!ftsTableExists(db)) return
        try {
            db.delete(
                "recall_fts",
                "doc_type = ? AND ref_id = ?",
                arrayOf(docType, refId.toString()),
            )
            db.execSQL(
                "INSERT INTO recall_fts(doc_type, thread_id, ref_id, body) VALUES (?, ?, ?, ?)",
                arrayOf(docType, threadId.toString(), refId.toString(), body),
            )
        } catch (_: Exception) {
            // Search falls back to LIKE when FTS maintenance fails.
        }
    }

    private fun ftsDeleteMessage(db: SQLiteDatabase, messageId: Long) {
        if (!ftsTableExists(db)) return
        try {
            db.delete(
                "recall_fts",
                "doc_type = 'message' AND ref_id = ?",
                arrayOf(messageId.toString()),
            )
        } catch (_: Exception) {
        }
    }

    private fun ftsDeleteSummary(db: SQLiteDatabase, threadId: Long) {
        if (!ftsTableExists(db)) return
        try {
            db.delete(
                "recall_fts",
                "doc_type = 'summary' AND ref_id = ?",
                arrayOf(threadId.toString()),
            )
        } catch (_: Exception) {
        }
    }

    private fun ftsDeleteThread(db: SQLiteDatabase, threadId: Long) {
        if (!ftsTableExists(db)) return
        try {
            db.delete("recall_fts", "thread_id = ?", arrayOf(threadId.toString()))
        } catch (_: Exception) {
        }
    }

    private fun ftsClear(db: SQLiteDatabase) {
        if (!ftsTableExists(db)) return
        try {
            db.delete("recall_fts", null, null)
        } catch (_: Exception) {
        }
    }

    private companion object {
        val THREAD_COLUMNS = arrayOf(
            "id", "kind", "title", "owner_agent_id", "is_main",
            "summary", "summary_through_message_id", "created_at", "updated_at",
        )
        val URL = Regex("https?://")
        const val DEFAULT_SEARCH_LIMIT = 5
        const val MAX_SEARCH_LIMIT = 10
        const val MAX_LIKE_ROWS = 50
        const val SNIPPET_CHARS = 180
        const val SNIPPET_CONTEXT = 60
    }
}
