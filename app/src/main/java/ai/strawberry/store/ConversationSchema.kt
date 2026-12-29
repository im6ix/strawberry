package ai.strawberry.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Shared SQLite schema for agents, threads, membership, messages and the legacy chat migration.
 * Both [ChatStore] and [AgentStore] open the same database through this helper definition.
 */
internal object ConversationSchema {
    const val DB_NAME = "strawberry.db"
    const val DB_VERSION = 8

    const val STRAWBERRY_NAME = "Strawberry"
    const val STRAWBERRY_DESCRIPTION =
        "Your default assistant and the supervisor of your agent team."
    const val STRAWBERRY_INSTRUCTIONS =
        "You are Strawberry, the user's personal assistant and team supervisor. " +
            "Answer everyday requests directly, keep track of the team, hand specialist " +
            "work to the right teammate when someone else is better suited, and propose a new " +
            "specialist agent when the user needs ongoing work no existing teammate covers."
    const val STRAWBERRY_EMOJI = "🍓"
    const val STRAWBERRY_COLOR = "#5B5B5B"

    fun open(context: Context): SQLiteOpenHelper = Helper(context.applicationContext)

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) = createTables(db)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
            upgrade(db, oldVersion)
    }

    private fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS agents (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "name TEXT NOT NULL, " +
                "description TEXT NOT NULL, " +
                "instructions TEXT NOT NULL, " +
                "avatar_emoji TEXT NOT NULL, " +
                "avatar_color TEXT NOT NULL, " +
                "avatar_path TEXT, " +
                "model_id TEXT, " +
                "is_supervisor INTEGER NOT NULL DEFAULT 0, " +
                "created_by_agent_id INTEGER, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS threads (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "kind TEXT NOT NULL, " +
                "title TEXT NOT NULL, " +
                "title_custom INTEGER NOT NULL DEFAULT 0, " +
                "owner_agent_id INTEGER, " +
                "is_main INTEGER NOT NULL DEFAULT 0, " +
                "summary TEXT, " +
                "summary_through_message_id INTEGER, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS thread_members (" +
                "thread_id INTEGER NOT NULL, " +
                "agent_id INTEGER NOT NULL, " +
                "PRIMARY KEY (thread_id, agent_id))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "thread_id INTEGER NOT NULL, " +
                "sender_agent_id INTEGER, " +
                "role TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "attachment_path TEXT, " +
                "attachment_mime TEXT)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_thread ON messages(thread_id, id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_threads_owner ON threads(owner_agent_id)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS approvals (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "thread_id INTEGER NOT NULL, " +
                "requesting_agent_id INTEGER NOT NULL, " +
                "kind TEXT NOT NULL, " +
                "capability TEXT, " +
                "tool_name TEXT, " +
                "tool_call_id TEXT, " +
                "payload TEXT, " +
                "question TEXT NOT NULL, " +
                "options TEXT NOT NULL, " +
                "status TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "expires_at INTEGER NOT NULL, " +
                "answered_at INTEGER, " +
                "answer TEXT, " +
                "message_id INTEGER)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_approvals_thread ON approvals(thread_id, id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_approvals_status ON approvals(status, expires_at)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS run_checkpoints (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "thread_id INTEGER NOT NULL, " +
                "approval_id INTEGER NOT NULL, " +
                "payload TEXT NOT NULL, " +
                "status TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "expires_at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_checkpoints_thread ON run_checkpoints(thread_id, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_checkpoints_approval ON run_checkpoints(approval_id, status)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS grants (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "agent_id INTEGER NOT NULL, " +
                "capability TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "UNIQUE(agent_id, capability))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS memories (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "scope TEXT NOT NULL, " +
                "agent_id INTEGER, " +
                "text TEXT NOT NULL, " +
                "source TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_scope ON memories(scope, agent_id)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS learning_notes (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "agent_id INTEGER NOT NULL, " +
                "thread_id INTEGER, " +
                "text TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "consumed_at INTEGER)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_learning_notes_pending " +
                "ON learning_notes(consumed_at, agent_id, id)",
        )
        RecallIndex.ensure(db)
    }

    private fun threadsHaveSummaryColumns(db: SQLiteDatabase): Boolean =
        tableExists(db, "threads") &&
            hasColumn(db, "threads", "summary") &&
            hasColumn(db, "threads", "summary_through_message_id")

    private fun ensureThreadSummaryColumns(db: SQLiteDatabase) {
        if (!tableExists(db, "threads")) return
        if (!hasColumn(db, "threads", "summary")) {
            db.execSQL("ALTER TABLE threads ADD COLUMN summary TEXT")
        }
        if (!hasColumn(db, "threads", "summary_through_message_id")) {
            db.execSQL("ALTER TABLE threads ADD COLUMN summary_through_message_id INTEGER")
        }
    }

    /** Upgrades legacy chats plus older phase schemas (custom titles, summaries, FTS), self-healing tables. */
    private fun upgrade(db: SQLiteDatabase, oldVersion: Int) {
        if (oldVersion < 3) {
            migrateChatsToThreads(db, oldVersion)
        } else {
            createTables(db)
        }
        ensureTitleCustomColumn(db)
        if (!threadsHaveSummaryColumns(db)) ensureThreadSummaryColumns(db)
        ensureApprovalPayloadColumn(db)
        if (oldVersion < 5) RecallIndex.rebuild(db)
    }

    private fun ensureApprovalPayloadColumn(db: SQLiteDatabase) {
        if (tableExists(db, "approvals") && !hasColumn(db, "approvals", "payload")) {
            db.execSQL("ALTER TABLE approvals ADD COLUMN payload TEXT")
        }
    }

    private fun ensureTitleCustomColumn(db: SQLiteDatabase) {
        if (tableExists(db, "threads") && !hasColumn(db, "threads", "title_custom")) {
            db.execSQL("ALTER TABLE threads ADD COLUMN title_custom INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun migrateChatsToThreads(db: SQLiteDatabase, oldVersion: Int) {
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val hadLegacyMessages = tableExists(db, "messages") && hasColumn(db, "messages", "chat_id")
            val hadChats = tableExists(db, "chats")
            if (hadLegacyMessages) {
                // Preserve the old table under a different name before creating the new schema.
                db.execSQL("ALTER TABLE messages RENAME TO legacy_messages")
            }
            createTables(db)
            val strawberryId = existingSupervisorId(db) ?: insertStrawberry(db, now)

            if (hadChats) {
                data class OldChat(val id: Long, val createdAt: Long)
                val chats = mutableListOf<OldChat>()
                db.rawQuery("SELECT id, created_at FROM chats ORDER BY id ASC", null).use { cursor ->
                    while (cursor.moveToNext()) chats += OldChat(cursor.getLong(0), cursor.getLong(1))
                }

                val messagesByChat = mutableMapOf<Long, MutableList<LegacyMessage>>()
                if (hadLegacyMessages) {
                    val hasAttachments = oldVersion >= 2 ||
                        hasColumn(db, "legacy_messages", "attachment_path")
                    val sql = "SELECT id, chat_id, role, content" +
                        (if (hasAttachments) ", attachment_path, attachment_mime" else ", NULL, NULL") +
                        " FROM legacy_messages ORDER BY id ASC"
                    db.rawQuery(sql, null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val chatId = cursor.getLong(1)
                            messagesByChat.getOrPut(chatId) { mutableListOf() } += LegacyMessage(
                                id = cursor.getLong(0),
                                chatId = chatId,
                                role = cursor.getString(2),
                                content = cursor.getString(3),
                                attachmentPath = cursor.getString(4),
                                attachmentMime = cursor.getString(5),
                            )
                        }
                    }
                }

                chats.forEach { chat ->
                    val chatMessages = messagesByChat[chat.id].orEmpty()
                    val title = chatMessages.firstOrNull { it.role == "user" }?.content.orEmpty()
                    val exists = db.rawQuery(
                        "SELECT 1 FROM threads WHERE id = ? LIMIT 1",
                        arrayOf(chat.id.toString()),
                    ).use { it.moveToFirst() }
                    if (!exists) {
                        // Preserve old chat ids so schedule.chat_id keeps pointing at its thread.
                        db.execSQL(
                            "INSERT INTO threads (id, kind, title, owner_agent_id, is_main, created_at, updated_at) " +
                                "VALUES (?, 'direct', ?, ?, 0, ?, ?)",
                            arrayOf<Any?>(chat.id, title, strawberryId, chat.createdAt, chat.createdAt),
                        )
                    }
                    chatMessages.forEach { msg ->
                        val sender = if (msg.role == "assistant") strawberryId else null
                        db.execSQL(
                            "INSERT INTO messages " +
                                "(id, thread_id, sender_agent_id, role, content, attachment_path, attachment_mime) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any?>(
                                msg.id,
                                chat.id,
                                sender,
                                msg.role,
                                msg.content,
                                msg.attachmentPath,
                                msg.attachmentMime,
                            ),
                        )
                    }
                }
            }

            if (hadLegacyMessages) {
                db.execSQL("DROP TABLE legacy_messages")
            }
            if (hadChats) {
                db.execSQL("DROP TABLE chats")
            }

            ensureMainThreadForAllDirectAgents(db, now)
            ensureStrawberryMainThread(db, strawberryId, now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private data class LegacyMessage(
        val id: Long,
        val chatId: Long,
        val role: String,
        val content: String,
        val attachmentPath: String?,
        val attachmentMime: String?,
    )

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == column) found = true
            }
            found
        }

    fun existingSupervisorId(db: SQLiteDatabase): Long? =
        db.rawQuery(
            "SELECT id FROM agents WHERE is_supervisor = 1 ORDER BY id ASC LIMIT 1",
            null,
        ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun insertStrawberry(db: SQLiteDatabase, now: Long): Long {
        val values = android.content.ContentValues().apply {
            put("name", STRAWBERRY_NAME)
            put("description", STRAWBERRY_DESCRIPTION)
            put("instructions", STRAWBERRY_INSTRUCTIONS)
            put("avatar_emoji", STRAWBERRY_EMOJI)
            put("avatar_color", STRAWBERRY_COLOR)
            putNull("avatar_path")
            putNull("model_id")
            put("is_supervisor", 1)
            putNull("created_by_agent_id")
            put("created_at", now)
            put("updated_at", now)
        }
        return db.insertOrThrow("agents", null, values)
    }

    fun ensureSeeded(db: SQLiteDatabase, now: Long = System.currentTimeMillis()) {
        createTables(db)
        ensureTitleCustomColumn(db)
        if (!threadsHaveSummaryColumns(db)) ensureThreadSummaryColumns(db)
        ensureApprovalPayloadColumn(db)
        var strawberryId = existingSupervisorId(db) ?: insertStrawberry(db, now)
        ensureStrawberryMainThread(db, strawberryId, now)
        ensureMainThreadForAllDirectAgents(db, now)
    }

    private fun ensureStrawberryMainThread(db: SQLiteDatabase, strawberryId: Long, now: Long) {
        val exists = db.rawQuery(
            "SELECT 1 FROM threads WHERE kind = 'direct' AND owner_agent_id = ? AND is_main = 1 LIMIT 1",
            arrayOf(strawberryId.toString()),
        ).use { it.moveToFirst() }
        if (!exists) {
            db.execSQL(
                "INSERT INTO threads (kind, title, title_custom, owner_agent_id, is_main, created_at, updated_at) " +
                    "VALUES ('direct', ?, 1, ?, 1, ?, ?)",
                arrayOf<Any?>(STRAWBERRY_NAME, strawberryId, now, now),
            )
        } else {
            // Keep the default chat identifiable even in databases migrated/created before its
            // main thread had a built-in title.
            db.update(
                "threads",
                android.content.ContentValues().apply {
                    put("title", STRAWBERRY_NAME)
                    put("title_custom", 1)
                },
                "kind = 'direct' AND owner_agent_id = ? AND is_main = 1 AND title = ''",
                arrayOf(strawberryId.toString()),
            )
        }
    }

    private fun ensureMainThreadForAllDirectAgents(db: SQLiteDatabase, now: Long) {
        val missing = mutableListOf<Long>()
        db.rawQuery(
            "SELECT a.id FROM agents a WHERE NOT EXISTS (" +
                "SELECT 1 FROM threads t WHERE t.owner_agent_id = a.id AND t.is_main = 1 AND t.kind = 'direct'" +
                ") ORDER BY a.id ASC",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) missing += cursor.getLong(0)
        }
        missing.forEach { agentId ->
            db.execSQL(
                "INSERT INTO threads (kind, title, owner_agent_id, is_main, created_at, updated_at) " +
                    "VALUES ('direct', '', ?, 1, ?, ?)",
                arrayOf(agentId, now, now),
            )
        }
    }
}
