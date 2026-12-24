package ai.strawberry.store

import ai.strawberry.agent.Capability
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray

/** Outcome of trying to answer an approval; late answers and expiry are rejected. */
sealed class ApprovalAnswerOutcome {
    data class Answered(val approval: Approval) : ApprovalAnswerOutcome()
    data class Cancelled(val approval: Approval) : ApprovalAnswerOutcome()
    data class Expired(val approval: Approval) : ApprovalAnswerOutcome()
    data class Rejected(val reason: String) : ApprovalAnswerOutcome()
}

/**
 * Persists approval cards and their parked-chain checkpoints in the shared conversation DB.
 * Approval cards are anchored by a thread message so they sort inline with the transcript.
 */
class ApprovalStore(context: Context) {

    private val helper = ConversationSchema.open(context)

    init {
        ConversationSchema.ensureSeeded(helper.writableDatabase)
    }

    fun close() = helper.close()

    fun createPending(
        threadId: Long,
        requestingAgentId: Long,
        kind: ApprovalKind,
        capability: String?,
        toolName: String?,
        toolCallId: String?,
        question: String,
        options: List<String>,
        expiresAt: Long,
        now: Long,
        payload: String? = null,
        checkpointPayload: (messageId: Long) -> String,
    ): Approval {
        val db = helper.writableDatabase
        var approvalId = 0L
        db.beginTransaction()
        try {
            require(threadExists(db, threadId)) { "thread $threadId does not exist" }
            val cleanQuestion = question.trim().ifEmpty { "Approval needed" }
            val cleanOptions = normalizeOptions(options)
            val messageId = db.insertOrThrow(
                "messages",
                null,
                ContentValues().apply {
                    put("thread_id", threadId)
                    put("sender_agent_id", requestingAgentId)
                    put("role", "approval")
                    put("content", cleanQuestion)
                },
            )
            RecallIndex.upsert(db, "message", threadId, messageId, cleanQuestion)
            db.update(
                "threads",
                ContentValues().apply { put("updated_at", now) },
                "id = ?",
                arrayOf(threadId.toString()),
            )
            approvalId = db.insertOrThrow(
                "approvals",
                null,
                ContentValues().apply {
                    put("thread_id", threadId)
                    put("requesting_agent_id", requestingAgentId)
                    put("kind", kind.db())
                    putNullable("capability", capability)
                    putNullable("tool_name", toolName)
                    putNullable("tool_call_id", toolCallId)
                    putNullable("payload", payload)
                    put("question", cleanQuestion)
                    put("options", JSONArray(cleanOptions).toString())
                    put("status", ApprovalStatus.PENDING.db())
                    put("created_at", now)
                    put("expires_at", expiresAt)
                    putNull("answered_at")
                    putNull("answer")
                    put("message_id", messageId)
                },
            )
            val payload = checkpointPayload(messageId)
            db.insertOrThrow(
                "run_checkpoints",
                null,
                ContentValues().apply {
                    put("thread_id", threadId)
                    put("approval_id", approvalId)
                    put("payload", payload)
                    put("status", CheckpointStatus.ACTIVE.db())
                    put("created_at", now)
                    put("expires_at", expiresAt)
                },
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return checkNotNull(get(approvalId)) { "approval $approvalId was not created" }
    }

    fun get(id: Long): Approval? =
        helper.readableDatabase.query(
            "approvals",
            APPROVAL_COLUMNS,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.toApproval() else null }

    fun forThread(threadId: Long): List<Approval> =
        helper.readableDatabase.query(
            "approvals",
            APPROVAL_COLUMNS,
            "thread_id = ?",
            arrayOf(threadId.toString()),
            null,
            null,
            "CASE WHEN message_id IS NULL THEN id ELSE message_id END ASC, id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toApproval()) } }

    fun pendingForThread(threadId: Long): List<Approval> =
        forThread(threadId).filter { it.status == ApprovalStatus.PENDING }

    fun forRequestingAgent(agentId: Long): List<Approval> =
        helper.readableDatabase.query(
            "approvals",
            APPROVAL_COLUMNS,
            "requesting_agent_id = ?",
            arrayOf(agentId.toString()),
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toApproval()) } }

    fun pending(): List<Approval> =
        helper.readableDatabase.query(
            "approvals",
            APPROVAL_COLUMNS,
            "status = ?",
            arrayOf(ApprovalStatus.PENDING.db()),
            null,
            null,
            "expires_at ASC, id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toApproval()) } }

    /** Answers a pending approval, or lazily expires it when its deadline passed. */
    fun answer(id: Long, option: String, now: Long): ApprovalAnswerOutcome {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val approval = queryApproval(db, id)
                ?: return ApprovalAnswerOutcome.Rejected("approval not found")
            if (approval.status != ApprovalStatus.PENDING) {
                return ApprovalAnswerOutcome.Rejected(
                    "approval is already ${approval.status.name.lowercase()}",
                )
            }
            if (now >= approval.expiresAt) {
                val expired = expireInTransaction(db, approval, now)
                db.setTransactionSuccessful()
                return ApprovalAnswerOutcome.Expired(expired)
            }
            val chosen = option.trim()
            if (chosen !in approval.options) {
                return ApprovalAnswerOutcome.Rejected("option is not available")
            }
            val cancelled = chosen == Approval.OPTION_CANCEL
            val status = if (cancelled) ApprovalStatus.CANCELLED else ApprovalStatus.ANSWERED
            db.update(
                "approvals",
                ContentValues().apply {
                    put("status", status.db())
                    put("answered_at", now)
                    put("answer", chosen)
                },
                "id = ?",
                arrayOf(id.toString()),
            )
            val messageContent = resolvedMessageContent(approval, status, chosen)
            updateApprovalMessage(db, approval, messageContent)
            if (cancelled) {
                setCheckpointStatus(db, id, CheckpointStatus.CANCELLED)
            } else {
                recordAlwaysAllowGrant(db, approval, chosen, now)
            }
            db.setTransactionSuccessful()
            val updated = checkNotNull(queryApproval(db, id))
            return if (cancelled) {
                ApprovalAnswerOutcome.Cancelled(updated)
            } else {
                ApprovalAnswerOutcome.Answered(updated)
            }
        } finally {
            db.endTransaction()
        }
    }

    /** Expires every pending approval whose deadline is at or before [now]. */
    fun expireOverdue(now: Long): List<Approval> {
        val db = helper.writableDatabase
        val expired = mutableListOf<Approval>()
        db.beginTransaction()
        try {
            val due = mutableListOf<Approval>()
            db.query(
                "approvals",
                APPROVAL_COLUMNS,
                "status = ? AND expires_at <= ?",
                arrayOf(ApprovalStatus.PENDING.db(), now.toString()),
                null,
                null,
                "id ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) due += cursor.toApproval()
            }
            due.forEach { approval ->
                expired += expireInTransaction(db, approval, now)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return expired
    }

    fun checkpointForApproval(approvalId: Long): StoredCheckpoint? =
        helper.readableDatabase.query(
            "run_checkpoints",
            CHECKPOINT_COLUMNS,
            "approval_id = ?",
            arrayOf(approvalId.toString()),
            null,
            null,
            "id DESC",
            "1",
        ).use { if (it.moveToFirst()) it.toCheckpoint() else null }

    fun activeCheckpoint(approvalId: Long): StoredCheckpoint? =
        helper.readableDatabase.query(
            "run_checkpoints",
            CHECKPOINT_COLUMNS,
            "approval_id = ? AND status = ?",
            arrayOf(approvalId.toString(), CheckpointStatus.ACTIVE.db()),
            null,
            null,
            "id DESC",
            "1",
        ).use { if (it.moveToFirst()) it.toCheckpoint() else null }

    fun activeCheckpointsForThread(threadId: Long): List<StoredCheckpoint> =
        helper.readableDatabase.query(
            "run_checkpoints",
            CHECKPOINT_COLUMNS,
            "thread_id = ? AND status = ?",
            arrayOf(threadId.toString(), CheckpointStatus.ACTIVE.db()),
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toCheckpoint()) } }

    fun activeCheckpoints(): List<StoredCheckpoint> =
        helper.readableDatabase.query(
            "run_checkpoints",
            CHECKPOINT_COLUMNS,
            "status = ?",
            arrayOf(CheckpointStatus.ACTIVE.db()),
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toCheckpoint()) } }

    fun checkpointsWithStatus(status: CheckpointStatus): List<StoredCheckpoint> =
        helper.readableDatabase.query(
            "run_checkpoints",
            CHECKPOINT_COLUMNS,
            "status = ?",
            arrayOf(status.db()),
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toCheckpoint()) } }

    /** Cancels a pending or answered-but-unresumed approval along with its checkpoint. */
    fun cancelPendingOrActive(approvalId: Long, now: Long): Approval? {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val approval = queryApproval(db, approvalId)
            if (approval != null &&
                (approval.status == ApprovalStatus.PENDING || approval.status == ApprovalStatus.ANSWERED)
            ) {
                db.update(
                    "approvals",
                    ContentValues().apply {
                        put("status", ApprovalStatus.CANCELLED.db())
                        put("answer", Approval.OPTION_CANCEL)
                        put("answered_at", approval.answeredAt ?: now)
                    },
                    "id = ? AND status IN (?, ?)",
                    arrayOf(
                        approvalId.toString(),
                        ApprovalStatus.PENDING.db(),
                        ApprovalStatus.ANSWERED.db(),
                    ),
                )
                updateApprovalMessage(db, approval, resolvedMessageContent(approval, ApprovalStatus.CANCELLED, null))
                setCheckpointStatus(db, approvalId, CheckpointStatus.CANCELLED)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return get(approvalId)
    }

    fun markCheckpoint(approvalId: Long, status: CheckpointStatus): Boolean =
        helper.writableDatabase.update(
            "run_checkpoints",
            ContentValues().apply { put("status", status.db()) },
            "approval_id = ?",
            arrayOf(approvalId.toString()),
        ) > 0

    /** Atomically claims an active checkpoint for one answer, refusing cancelled/deleted cards. */
    fun claimActiveCheckpoint(approvalId: Long): Boolean {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val approval = queryApproval(db, approvalId)
            if (approval == null || approval.status != ApprovalStatus.ANSWERED) return false
            val updated = db.update(
                "run_checkpoints",
                ContentValues().apply { put("status", CheckpointStatus.RESUMED.db()) },
                "approval_id = ? AND status = ?",
                arrayOf(approvalId.toString(), CheckpointStatus.ACTIVE.db()),
            )
            if (updated <= 0) return false
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun recordAlwaysAllowGrant(
        db: SQLiteDatabase,
        approval: Approval,
        chosen: String,
        now: Long,
    ) {
        if (approval.kind != ApprovalKind.POLICY_GATE) return
        val capability = Capability.fromKey(approval.capability ?: return) ?: return
        if (!capability.allowsPersistentGrant) return
        val agentName = db.rawQuery(
            "SELECT name FROM agents WHERE id = ? LIMIT 1",
            arrayOf(approval.requestingAgentId.toString()),
        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return
        if (chosen != Approval.alwaysAllowOption(agentName)) return
        db.insertWithOnConflict(
            "grants",
            null,
            ContentValues().apply {
                put("agent_id", approval.requestingAgentId)
                put("capability", approval.capability)
                put("created_at", now)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
    }

    private fun expireInTransaction(
        db: SQLiteDatabase,
        approval: Approval,
        now: Long,
    ): Approval {
        db.update(
            "approvals",
            ContentValues().apply {
                put("status", ApprovalStatus.EXPIRED.db())
                putNull("answer")
            },
            "id = ? AND status = ?",
            arrayOf(approval.id.toString(), ApprovalStatus.PENDING.db()),
        )
        val messageContent = resolvedMessageContent(approval, ApprovalStatus.EXPIRED, null)
        updateApprovalMessage(db, approval, messageContent)
        setCheckpointStatus(db, approval.id, CheckpointStatus.EXPIRED)
        if (threadExists(db, approval.threadId)) {
            val note = expiryNote(approval.question)
            val noteId = db.insertOrThrow(
                "messages",
                null,
                ContentValues().apply {
                    put("thread_id", approval.threadId)
                    putNull("sender_agent_id")
                    put("role", "system")
                    put("content", note)
                },
            )
            RecallIndex.upsert(db, "message", approval.threadId, noteId, note)
            db.update(
                "threads",
                ContentValues().apply { put("updated_at", now) },
                "id = ?",
                arrayOf(approval.threadId.toString()),
            )
        }
        return approval.copy(status = ApprovalStatus.EXPIRED, answer = null)
    }

    private fun updateApprovalMessage(
        db: SQLiteDatabase,
        approval: Approval,
        content: String,
    ) {
        val messageId = approval.messageId ?: return
        val updated = db.update(
            "messages",
            ContentValues().apply { put("content", content) },
            "id = ?",
            arrayOf(messageId.toString()),
        )
        if (updated > 0) RecallIndex.upsert(db, "message", approval.threadId, messageId, content)
    }

    private fun setCheckpointStatus(
        db: SQLiteDatabase,
        approvalId: Long,
        status: CheckpointStatus,
    ) {
        db.update(
            "run_checkpoints",
            ContentValues().apply { put("status", status.db()) },
            "approval_id = ?",
            arrayOf(approvalId.toString()),
        )
    }

    private fun queryApproval(db: SQLiteDatabase, id: Long): Approval? =
        db.query(
            "approvals",
            APPROVAL_COLUMNS,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.toApproval() else null }

    private fun threadExists(db: SQLiteDatabase, threadId: Long): Boolean =
        db.rawQuery(
            "SELECT 1 FROM threads WHERE id = ? LIMIT 1",
            arrayOf(threadId.toString()),
        ).use { it.moveToFirst() }

    private fun normalizeOptions(options: List<String>): List<String> {
        val choices = options
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.equals(Approval.OPTION_CANCEL, ignoreCase = true) }
            .distinct()
        return choices + Approval.OPTION_CANCEL
    }

    private fun resolvedMessageContent(
        approval: Approval,
        status: ApprovalStatus,
        answer: String?,
    ): String {
        val outcome = when (status) {
            ApprovalStatus.ANSWERED -> "Answer: ${answer.orEmpty()}"
            ApprovalStatus.CANCELLED -> "Cancelled"
            ApprovalStatus.EXPIRED -> "Expired"
            ApprovalStatus.PENDING -> return approval.question
        }
        return "${approval.question}\n$outcome"
    }

    private fun expiryNote(question: String): String {
        val oneLine = question.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.isEmpty()) {
            "Approval expired."
        } else {
            "Approval expired: ${oneLine.take(100)}"
        }
    }

    private fun ContentValues.putNullable(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun Cursor.toApproval(): Approval = Approval(
        id = getLong(getColumnIndexOrThrow("id")),
        threadId = getLong(getColumnIndexOrThrow("thread_id")),
        requestingAgentId = getLong(getColumnIndexOrThrow("requesting_agent_id")),
        kind = ApprovalKind.fromDb(getString(getColumnIndexOrThrow("kind"))),
        capability = nullableString("capability"),
        toolName = nullableString("tool_name"),
        toolCallId = nullableString("tool_call_id"),
        question = getString(getColumnIndexOrThrow("question")),
        options = parseOptions(getString(getColumnIndexOrThrow("options"))),
        status = ApprovalStatus.fromDb(getString(getColumnIndexOrThrow("status"))),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        expiresAt = getLong(getColumnIndexOrThrow("expires_at")),
        answeredAt = nullableLong("answered_at"),
        answer = nullableString("answer"),
        messageId = nullableLong("message_id"),
        payload = nullableString("payload"),
    )

    private fun Cursor.toCheckpoint(): StoredCheckpoint = StoredCheckpoint(
        id = getLong(getColumnIndexOrThrow("id")),
        threadId = getLong(getColumnIndexOrThrow("thread_id")),
        approvalId = getLong(getColumnIndexOrThrow("approval_id")),
        payload = getString(getColumnIndexOrThrow("payload")),
        status = CheckpointStatus.fromDb(getString(getColumnIndexOrThrow("status"))),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        expiresAt = getLong(getColumnIndexOrThrow("expires_at")),
    )

    private fun Cursor.nullableString(name: String): String? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.nullableLong(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getLong(index)
    }

    private fun parseOptions(raw: String): List<String> = try {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                array.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
    } catch (_: Exception) {
        listOf(Approval.OPTION_CANCEL)
    }

    private companion object {
        val APPROVAL_COLUMNS = arrayOf(
            "id", "thread_id", "requesting_agent_id", "kind", "capability", "tool_name",
            "tool_call_id", "question", "options", "status", "created_at", "expires_at",
            "answered_at", "answer", "message_id", "payload",
        )
        val CHECKPOINT_COLUMNS = arrayOf(
            "id", "thread_id", "approval_id", "payload", "status", "created_at", "expires_at",
        )
    }
}
