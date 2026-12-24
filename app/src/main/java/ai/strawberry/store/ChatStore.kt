package ai.strawberry.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** Persists agents' threads and transcripts in raw SQLite, including the v1/v2 migration. */
open class ChatStore(context: android.content.Context) {

    private val helper = ConversationSchema.open(context)

    init {
        ConversationSchema.ensureSeeded(helper.writableDatabase)
    }

    val readableDatabase: SQLiteDatabase get() = helper.readableDatabase
    val writableDatabase: SQLiteDatabase get() = helper.writableDatabase

    /**
     * Prepares notification/checkpoint cleanup while a thread's approval rows still exist.
     * The returned action is only invoked after the delete transaction commits.
     */
    internal var onBeforeThreadDelete: ((Long) -> (() -> Unit)?)? = null

    /** Cancels remaining agent approval work after deletion commits; when unset, the store falls back to SQL. */
    internal var onBeforeAgentDelete: ((Long) -> Unit)? = null

    /** Runs after a thread and its rows are deleted so the UI can refresh. */
    internal var onThreadDeleted: ((Long) -> Unit)? = null

    fun close() = helper.close()

    fun strawberryAgentId(): Long =
        ConversationSchema.existingSupervisorId(writableDatabase)
            ?: error("Strawberry supervisor is not seeded")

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
        val id = insertThread(
            db = writableDatabase,
            kind = ThreadKind.DIRECT,
            title = title,
            titleCustom = title.isNotBlank(),
            ownerAgentId = agentId,
            isMain = true,
            now = now,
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
        val id = insertThread(
            db = writableDatabase,
            kind = ThreadKind.DIRECT,
            title = title.trim(),
            titleCustom = title.isNotBlank(),
            ownerAgentId = agentId,
            isMain = false,
            now = now,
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
            threadId = insertThread(
                db = db,
                kind = ThreadKind.GROUP,
                title = resolvedTitle,
                titleCustom = true,
                ownerAgentId = null,
                isMain = false,
                now = now,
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
            RecallIndex.upsert(db, "summary", threadId, threadId, clean)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun messageRows(threadId: Long): List<StoredThreadMessage> {
        val rows = readableDatabase.query(
            "messages",
            arrayOf(
                "id", "role", "content", "attachment_path", "attachment_mime",
                "sender_agent_id",
                "(SELECT a.id FROM approvals a WHERE a.message_id = messages.id LIMIT 1)",
            ),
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
                        approvalId = if (cursor.isNull(6)) null else cursor.getLong(6),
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

    fun searchHistory(agentId: Long, query: String, limit: Int = DEFAULT_SEARCH_LIMIT): List<HistoryHit> =
        RecallIndex.search(readableDatabase, threadsForAgent(agentId), query, limit)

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
        val cleanup = onBeforeThreadDelete?.invoke(threadId)
        val db = writableDatabase
        db.beginTransaction()
        try {
            deleteThreadRows(db, threadId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        cleanup?.invoke()
        onThreadDeleted?.invoke(threadId)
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
            RecallIndex.upsert(db, "message", threadId, id, content)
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

    /**
     * Deletes a non-supervisor agent and every row that would otherwise become orphaned:
     * owned direct threads (and their recall entries/messages/approvals/checkpoints), empty
     * groups left behind, group memberships, its grants, private memory, notes, and pending
     * approvals it requested in surviving groups. Strawberry is never deletable.
     */
    fun deleteAgent(agentId: Long, now: Long = System.currentTimeMillis()): Boolean {
        val db = writableDatabase
        var exists = false
        var supervisor = false
        db.rawQuery(
            "SELECT is_supervisor FROM agents WHERE id = ? LIMIT 1",
            arrayOf(agentId.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                exists = true
                supervisor = cursor.getInt(0) != 0
            }
        }
        if (!exists || supervisor) return false

        val directThreadIds = db.rawQuery(
            "SELECT id FROM threads WHERE kind = ? AND owner_agent_id = ?",
            arrayOf(ThreadKind.DIRECT.db(), agentId.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        val memberGroupIds = db.rawQuery(
            "SELECT t.id FROM threads t JOIN thread_members m ON m.thread_id = t.id " +
                "WHERE t.kind = ? AND m.agent_id = ?",
            arrayOf(ThreadKind.GROUP.db(), agentId.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        val emptyGroupIds = memberGroupIds.filter { groupId ->
            db.rawQuery(
                "SELECT COUNT(*) FROM thread_members WHERE thread_id = ?",
                arrayOf(groupId.toString()),
            ).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) <= 1 }
        }
        val threadsToDelete = (directThreadIds + emptyGroupIds).distinct()
        val approvalHook = onBeforeAgentDelete
        val threadCleanups = threadsToDelete.mapNotNull { onBeforeThreadDelete?.invoke(it) }

        db.beginTransaction()
        try {
            if (approvalHook == null) cancelAgentApprovals(db, agentId, now)
            threadsToDelete.forEach { deleteThreadRows(db, it) }
            db.delete(
                "thread_members",
                "agent_id = ?",
                arrayOf(agentId.toString()),
            )
            db.delete("grants", "agent_id = ?", arrayOf(agentId.toString()))
            db.delete(
                "memories",
                "scope = ? AND agent_id = ?",
                arrayOf(MemoryScope.AGENT.key, agentId.toString()),
            )
            db.delete("learning_notes", "agent_id = ?", arrayOf(agentId.toString()))
            db.delete("agents", "id = ?", arrayOf(agentId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        threadCleanups.forEach { it() }
        approvalHook?.invoke(agentId)
        threadsToDelete.forEach { onThreadDeleted?.invoke(it) }
        return true
    }

    private fun cancelAgentApprovals(
        db: SQLiteDatabase,
        agentId: Long,
        now: Long,
    ) {
        data class Row(
            val id: Long,
            val question: String,
            val messageId: Long?,
            val status: String,
            val answeredAt: Long?,
        )
        val rows = db.rawQuery(
            "SELECT id, question, message_id, status, answered_at FROM approvals " +
                "WHERE requesting_agent_id = ?",
            arrayOf(agentId.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        Row(
                            id = cursor.getLong(0),
                            question = cursor.getString(1).orEmpty(),
                            messageId = if (cursor.isNull(2)) null else cursor.getLong(2),
                            status = cursor.getString(3).orEmpty(),
                            answeredAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                        ),
                    )
                }
            }
        }
        rows.forEach { row ->
            val pending = row.status.equals(ApprovalStatus.PENDING.db(), ignoreCase = true)
            val answered = row.status.equals(ApprovalStatus.ANSWERED.db(), ignoreCase = true)
            val activeCheckpoint = answered && db.rawQuery(
                "SELECT 1 FROM run_checkpoints WHERE approval_id = ? AND status = ? LIMIT 1",
                arrayOf(row.id.toString(), CheckpointStatus.ACTIVE.db()),
            ).use { it.moveToFirst() }
            if (!pending && !activeCheckpoint) return@forEach
            val updated = db.update(
                "approvals",
                ContentValues().apply {
                    put("status", ApprovalStatus.CANCELLED.db())
                    put("answer", Approval.OPTION_CANCEL)
                    put("answered_at", row.answeredAt ?: now)
                },
                "id = ? AND status IN (?, ?)",
                arrayOf(
                    row.id.toString(),
                    ApprovalStatus.PENDING.db(),
                    ApprovalStatus.ANSWERED.db(),
                ),
            )
            if (updated <= 0) return@forEach
            row.messageId?.let { messageId ->
                db.update(
                    "messages",
                    ContentValues().apply { put("content", "${row.question}\nCancelled") },
                    "id = ?",
                    arrayOf(messageId.toString()),
                )
            }
            db.update(
                "run_checkpoints",
                ContentValues().apply { put("status", CheckpointStatus.CANCELLED.db()) },
                "approval_id = ?",
                arrayOf(row.id.toString()),
            )
        }
    }

    private fun deleteThreadRows(db: SQLiteDatabase, threadId: Long) {
        RecallIndex.deleteThread(db, threadId)
        db.delete("run_checkpoints", "thread_id = ?", arrayOf(threadId.toString()))
        db.delete("approvals", "thread_id = ?", arrayOf(threadId.toString()))
        db.delete("messages", "thread_id = ?", arrayOf(threadId.toString()))
        db.delete("thread_members", "thread_id = ?", arrayOf(threadId.toString()))
        db.delete("threads", "id = ?", arrayOf(threadId.toString()))
    }

    fun deleteMessage(id: Long): List<Long> {
        val db = writableDatabase
        val threadId = db.rawQuery(
            "SELECT thread_id FROM messages WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return emptyList()
        val removedApprovals: List<Long>
        db.beginTransaction()
        try {
            RecallIndex.deleteMessage(db, id)
            db.delete("messages", "id = ?", arrayOf(id.toString()))
            removedApprovals = cancelApprovalsForDeletedMessages(db, listOf(id), System.currentTimeMillis())
            invalidateSummaryIfMessageAtOrBeforeWatermark(db, threadId, id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshDerivedTitle(threadId)
        return removedApprovals
    }

    /**
     * A deleted approval card cancels any still-pending question and any active parked chain.
     * Returns the affected approval ids so the caller can clear notifications and scheduled runs.
     */
    private fun cancelApprovalsForDeletedMessages(
        db: SQLiteDatabase,
        messageIds: List<Long>,
        now: Long,
    ): List<Long> {
        if (messageIds.isEmpty()) return emptyList()
        val approvalIds = messageIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            val args = chunk.map { it.toString() }.toTypedArray()
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT id FROM approvals WHERE message_id IN ($placeholders)",
                args,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        }.distinct()
        if (approvalIds.isEmpty()) return emptyList()

        val pendingApprovalIds = approvalIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            val args = chunk.map { it.toString() }.toTypedArray()
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT id FROM approvals WHERE status = ? AND id IN ($placeholders)",
                arrayOf(ApprovalStatus.PENDING.db()) + args,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        }.distinct()
        val cancellableCheckpointIds = approvalIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            val args = chunk.map { it.toString() }.toTypedArray()
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT DISTINCT approval_id FROM run_checkpoints " +
                    "WHERE status IN (?, ?) AND approval_id IN ($placeholders)",
                arrayOf(
                    CheckpointStatus.ACTIVE.db(),
                    CheckpointStatus.RESUMED.db(),
                ) + args,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        }.distinct()
        cancellableCheckpointIds.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            val args = chunk.map { it.toString() }.toTypedArray()
            val placeholders = chunk.joinToString(",") { "?" }
            db.update(
                "run_checkpoints",
                ContentValues().apply { put("status", CheckpointStatus.CANCELLED.db()) },
                "status IN (?, ?) AND approval_id IN ($placeholders)",
                arrayOf(
                    CheckpointStatus.ACTIVE.db(),
                    CheckpointStatus.RESUMED.db(),
                ) + args,
            )
            db.update(
                "approvals",
                ContentValues().apply {
                    put("status", ApprovalStatus.CANCELLED.db())
                    put("answer", Approval.OPTION_CANCEL)
                },
                "status = ? AND id IN ($placeholders)",
                arrayOf(ApprovalStatus.ANSWERED.db()) + args,
            )
        }
        approvalIds.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            val args = chunk.map { it.toString() }.toTypedArray()
            val placeholders = chunk.joinToString(",") { "?" }
            db.update(
                "approvals",
                ContentValues().apply {
                    put("status", ApprovalStatus.CANCELLED.db())
                    put("answered_at", now)
                    put("answer", Approval.OPTION_CANCEL)
                },
                "status = ? AND id IN ($placeholders)",
                arrayOf(ApprovalStatus.PENDING.db()) + args,
            )
        }
        return (cancellableCheckpointIds + pendingApprovalIds).distinct()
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
    fun deleteMessageAt(threadId: Long, index: Int): List<Long> {
        val id = rowIdAt(threadId, index) ?: return emptyList()
        return deleteMessage(id)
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


    /** Deletes the row at [index] and every later row in the same thread. */
    fun deleteFromAt(threadId: Long, index: Int): List<Long> {
        val targetId = rowIdAt(threadId, index) ?: return emptyList()
        val db = writableDatabase
        val removedApprovals: List<Long>
        db.beginTransaction()
        try {
            val deletedIds = mutableListOf<Long>()
            db.rawQuery(
                "SELECT id FROM messages WHERE thread_id = ? AND id >= ?",
                arrayOf(threadId.toString(), targetId.toString()),
            ).use { cursor -> while (cursor.moveToNext()) deletedIds += cursor.getLong(0) }
            deletedIds.forEach { RecallIndex.deleteMessage(db, it) }
            db.delete(
                "messages",
                "thread_id = ? AND id >= ?",
                arrayOf(threadId.toString(), targetId.toString()),
            )
            removedApprovals = cancelApprovalsForDeletedMessages(db, deletedIds, System.currentTimeMillis())
            invalidateSummaryIfMessageAtOrBeforeWatermark(db, threadId, targetId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshDerivedTitle(threadId)
        return removedApprovals
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            RecallIndex.clear(db)
            db.delete("run_checkpoints", null, null)
            db.delete("approvals", null, null)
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
                val isStrawberry = agentId == strawberryId
                insertThread(
                    db = db,
                    kind = ThreadKind.DIRECT,
                    title = if (isStrawberry) ConversationSchema.STRAWBERRY_NAME else "",
                    titleCustom = isStrawberry,
                    ownerAgentId = agentId,
                    isMain = true,
                    now = now,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertThread(
        db: SQLiteDatabase,
        kind: ThreadKind,
        title: String,
        titleCustom: Boolean,
        ownerAgentId: Long?,
        isMain: Boolean,
        now: Long,
    ): Long = db.insertOrThrow(
        "threads",
        null,
        ContentValues().apply {
            put("kind", kind.db())
            put("title", title)
            put("title_custom", if (titleCustom) 1 else 0)
            if (ownerAgentId == null) putNull("owner_agent_id") else put("owner_agent_id", ownerAgentId)
            put("is_main", if (isMain) 1 else 0)
            put("created_at", now)
            put("updated_at", now)
        },
    )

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
        RecallIndex.deleteSummary(db, threadId)
    }

    private companion object {
        val THREAD_COLUMNS = arrayOf(
            "id", "kind", "title", "owner_agent_id", "is_main",
            "summary", "summary_through_message_id", "created_at", "updated_at",
        )
        const val DEFAULT_SEARCH_LIMIT = 5
        const val SQLITE_IN_CHUNK_SIZE = 500
    }
}
