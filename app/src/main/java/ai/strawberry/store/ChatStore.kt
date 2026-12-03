package ai.strawberry.store

import ai.strawberry.net.ChatMessage
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Persists chat transcripts in raw SQLite: one row per message, ordered by insertion. */
class ChatStore(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL)")
        db.execSQL(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "chat_id INTEGER NOT NULL, " +
                "role TEXT NOT NULL, " +
                "content TEXT NOT NULL)",
        )
    }

    // v1 schema: there is no older version to migrate.
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun newChat(): Long {
        val values = ContentValues().apply { put("created_at", System.currentTimeMillis()) }
        return writableDatabase.insertOrThrow("chats", null, values)
    }

    fun saveMessage(chatId: Long, role: String, content: String) {
        val values = ContentValues().apply {
            put("chat_id", chatId)
            put("role", role)
            put("content", content)
        }
        writableDatabase.insertOrThrow("messages", null, values)
    }

    fun messages(chatId: Long): List<ChatMessage> {
        val rows = readableDatabase.query(
            "messages",
            arrayOf("role", "content"),
            "chat_id = ?",
            arrayOf(chatId.toString()),
            null,
            null,
            "id ASC",
        )
        val out = mutableListOf<ChatMessage>()
        rows.use {
            while (it.moveToNext()) {
                out += ChatMessage(it.getString(0), it.getString(1))
            }
        }
        return out
    }

    private companion object {
        const val DB_NAME = "strawberry.db"
    }
}
