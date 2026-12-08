package ai.strawberry.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** One persisted message; [attachmentPath] and [attachmentMime] are set only when a file was attached. */
data class StoredMessage(
    val role: String,
    val content: String,
    val attachmentPath: String? = null,
    val attachmentMime: String? = null,
)

/** One row of the home history list, derived from a chat's messages and never stored itself. */
data class ChatSummary(
    val id: Long,
    val createdAt: Long,
    val title: String,
    val preview: String,
    val sourceCount: Int,
    val answered: Boolean,
)

/** Persists chat transcripts in raw SQLite: one row per message, ordered by insertion. */
class ChatStore(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL)")
        db.execSQL(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "chat_id INTEGER NOT NULL, " +
                "role TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "attachment_path TEXT, " +
                "attachment_mime TEXT)",
        )
    }

    // v1 -> v2 adds attachment columns to messages; existing rows keep their content with null attachments.
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN attachment_path TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN attachment_mime TEXT")
        }
    }

    fun newChat(): Long {
        val values = ContentValues().apply { put("created_at", System.currentTimeMillis()) }
        return writableDatabase.insertOrThrow("chats", null, values)
    }

    fun saveMessage(
        chatId: Long,
        role: String,
        content: String,
        attachmentPath: String? = null,
        attachmentMime: String? = null,
    ) {
        val values = ContentValues().apply {
            put("chat_id", chatId)
            put("role", role)
            put("content", content)
            put("attachment_path", attachmentPath)
            put("attachment_mime", attachmentMime)
        }
        writableDatabase.insertOrThrow("messages", null, values)
    }

    /** Deletes only the lowest-id row matching the exact message; duplicate prompts keep their later copy. */
    fun deleteMessage(chatId: Long, role: String, content: String) {
        writableDatabase.execSQL(
            "DELETE FROM messages WHERE id = (" +
                "SELECT id FROM messages WHERE chat_id = ? AND role = ? AND content = ? ORDER BY id ASC LIMIT 1)",
            arrayOf<Any>(chatId, role, content),
        )
    }

    fun messages(chatId: Long): List<StoredMessage> {
        val rows = readableDatabase.query(
            "messages",
            arrayOf("role", "content", "attachment_path", "attachment_mime"),
            "chat_id = ?",
            arrayOf(chatId.toString()),
            null,
            null,
            "id ASC",
        )
        val out = mutableListOf<StoredMessage>()
        rows.use {
            while (it.moveToNext()) {
                out += StoredMessage(it.getString(0), it.getString(1), it.getString(2), it.getString(3))
            }
        }
        return out
    }

    /** History rows, newest chat first: title = first user message, preview = last assistant message. */
    fun summaries(): List<ChatSummary> {
        val rows = readableDatabase.rawQuery(
            "SELECT c.id, c.created_at, m.role, m.content FROM chats c " +
                "LEFT JOIN messages m ON m.chat_id = c.id " +
                "ORDER BY c.created_at DESC, c.id DESC, m.id ASC",
            null,
        )
        val out = mutableListOf<ChatSummary>()
        var id = 0L
        var createdAt = 0L
        var title: String? = null
        var preview = ""
        var answered = false
        var sourceCount = 0
        fun collect() {
            if (id != 0L) out += ChatSummary(id, createdAt, title ?: "", preview, sourceCount, answered)
        }
        rows.use {
            while (it.moveToNext()) {
                if (it.getLong(0) != id) {
                    collect()
                    id = it.getLong(0)
                    createdAt = it.getLong(1)
                    title = null
                    preview = ""
                    answered = false
                    sourceCount = 0
                }
                val role = it.getString(2) ?: continue
                val content = it.getString(3)
                if (role == "user" && title == null) title = content
                if (role == "assistant") {
                    preview = content
                    answered = true
                    sourceCount += URL.findAll(content).count()
                }
            }
            collect()
        }
        return out
    }

    /**
     * Deletes the first row matching (role, content) by ascending id AND every later row in the
     * same chat. Used by Edit: the rest of the thread is stale once a prompt changes.
     */
    fun deleteFrom(chatId: Long, role: String, content: String) {
        val id = readableDatabase.rawQuery(
            "SELECT id FROM messages WHERE chat_id = ? AND role = ? AND content = ? ORDER BY id ASC LIMIT 1",
            arrayOf(chatId.toString(), role, content),
        ).use { if (it.moveToFirst()) it.getLong(0) else return }
        writableDatabase.delete("messages", "chat_id = ? AND id >= ?", arrayOf(chatId.toString(), id.toString()))
    }

    fun clearAll() {
        writableDatabase.apply {
            delete("messages", null, null)
            delete("chats", null, null)
        }
    }

    private companion object {
        const val DB_NAME = "strawberry.db"
        val URL = Regex("https?://")
    }
}
