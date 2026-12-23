package ai.strawberry.store

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatStoreTest {

    @Test
    fun `saveMessage returns sequential inserted ids`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()

        val first = store.saveMessage(chat, "user", "one")
        val second = store.saveMessage(chat, "assistant", "two")

        assertTrue(first > 0)
        assertEquals(first + 1, second)
    }

    @Test
    fun `messages round-trip in order`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()

        store.saveMessage(chat, "user", "find rust headless browsers")
        store.saveMessage(chat, "assistant", "Here are three candidates.")

        assertEquals(
            listOf(
                StoredMessage("user", "find rust headless browsers"),
                StoredMessage("assistant", "Here are three candidates."),
            ),
            store.messages(chat),
        )
    }

    @Test
    fun `new chats are isolated`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val first = store.newChat()
        val second = store.newChat()

        store.saveMessage(first, "user", "one")
        store.saveMessage(second, "user", "two")

        assertEquals(listOf(StoredMessage("user", "one")), store.messages(first))
        assertEquals(listOf(StoredMessage("user", "two")), store.messages(second))
    }

    @Test
    fun `new chat ids are distinct`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())

        assertNotEquals(store.newChat(), store.newChat())
    }

    @Test
    fun `messages round-trip attachments`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()

        store.saveMessage(chat, "user", "describe", "/tmp/cat.jpg", "image/jpeg")
        store.saveMessage(chat, "assistant", "A cat.")

        assertEquals(
            listOf(
                StoredMessage("user", "describe", "/tmp/cat.jpg", "image/jpeg"),
                StoredMessage("assistant", "A cat."),
            ),
            store.messages(chat),
        )
    }

    @Test
    fun `v1 database migrates to v2 and keeps rows`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v1 ->
            v1.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL)")
            v1.execSQL(
                "CREATE TABLE messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "chat_id INTEGER NOT NULL, " +
                    "role TEXT NOT NULL, " +
                    "content TEXT NOT NULL)",
            )
            v1.execSQL("INSERT INTO chats (id, created_at) VALUES (1, 42)")
            v1.execSQL("INSERT INTO messages (chat_id, role, content) VALUES (1, 'user', 'legacy question')")
            v1.version = 1
        }

        val store = ChatStore(app)

        assertEquals(listOf(StoredMessage("user", "legacy question")), store.messages(1))
    }

    @Test
    fun `v3 database upgrade backfills recall fts for existing messages`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v3 ->
            v3.execSQL(
                "CREATE TABLE threads (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "kind TEXT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "owner_agent_id INTEGER, " +
                    "is_main INTEGER NOT NULL DEFAULT 0, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)",
            )
            v3.execSQL(
                "CREATE TABLE messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "thread_id INTEGER NOT NULL, " +
                    "sender_agent_id INTEGER, " +
                    "role TEXT NOT NULL, " +
                    "content TEXT NOT NULL, " +
                    "attachment_path TEXT, " +
                    "attachment_mime TEXT)",
            )
            v3.execSQL(
                "INSERT INTO threads (id, kind, title, owner_agent_id, is_main, created_at, updated_at) " +
                    "VALUES (1, 'direct', 'Legacy thread', 1, 1, 1, 1)",
            )
            v3.execSQL(
                "INSERT INTO messages (id, thread_id, sender_agent_id, role, content) " +
                    "VALUES (1, 1, NULL, 'user', 'legacy nebula question')",
            )
            v3.version = 3
        }

        val store = ChatStore(app)
        val hits = store.searchHistory(1, "nebula")

        assertEquals(1, hits.size)
        assertEquals(1, hits.single().threadId)
        assertEquals("message", hits.single().source)
        val ftsCount = store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM recall_fts WHERE body MATCH ?",
            arrayOf("nebula"),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
        assertEquals(1, ftsCount)
    }

    @Test
    fun `v4 database upgrade adds summary columns and backfills recall fts without losing custom titles`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v4 ->
            v4.execSQL(
                "CREATE TABLE threads (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, title TEXT NOT NULL, " +
                    "title_custom INTEGER NOT NULL DEFAULT 0, owner_agent_id INTEGER, " +
                    "is_main INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            )
            v4.execSQL(
                "CREATE TABLE messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL, " +
                    "sender_agent_id INTEGER, role TEXT NOT NULL, content TEXT NOT NULL, " +
                    "attachment_path TEXT, attachment_mime TEXT)",
            )
            v4.execSQL(
                "INSERT INTO threads (id, kind, title, title_custom, owner_agent_id, is_main, created_at, updated_at) " +
                    "VALUES (7, 'direct', 'Pinned', 1, 1, 1, 42, 42)",
            )
            v4.execSQL(
                "INSERT INTO messages (id, thread_id, sender_agent_id, role, content) " +
                    "VALUES (1, 7, NULL, 'user', 'legacy comet question')",
            )
            v4.version = 4
        }

        val store = ChatStore(app)
        assertEquals(5, ConversationSchema.DB_VERSION)
        assertEquals("Pinned", store.thread(7)?.title)
        val hits = store.searchHistory(1, "comet")
        assertEquals(1, hits.size)
        assertEquals(7, hits.single().threadId)
        assertEquals("Pinned", hits.single().threadTitle)
        store.deleteMessageAt(7, 0)
        assertEquals("Pinned", store.thread(7)?.title)
        assertTrue(store.messages(7).isEmpty())
    }

    @Test
    fun `summaries derive title preview answered and source count newest first`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val older = store.newChat()
        store.saveMessage(older, "user", "find http://example.com and https://a.dev pages")
        store.saveMessage(older, "assistant", "Try https://one.example and https://two.example")
        store.saveMessage(older, "assistant", "Final https://three.example")
        val newer = store.newChat()
        store.saveMessage(newer, "user", "just asking")

        val summaries = store.summaries()

        assertEquals(listOf(newer, older), summaries.map { it.id })
        assertEquals("just asking", summaries[0].title)
        assertEquals("", summaries[0].preview)
        assertEquals(0, summaries[0].sourceCount)
        assertTrue(!summaries[0].answered)
        assertEquals("find http://example.com and https://a.dev pages", summaries[1].title)
        assertEquals("Final https://three.example", summaries[1].preview)
        assertEquals(3, summaries[1].sourceCount)
        assertTrue(summaries[1].answered)
        assertTrue(summaries[0].createdAt >= summaries[1].createdAt)
    }

    @Test
    fun `deleteMessageAt removes exactly the indexed duplicate row`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "duplicate prompt", "/tmp/first.jpg", "image/jpeg")
        store.saveMessage(chat, "user", "duplicate prompt", "/tmp/second.jpg", "image/jpeg")
        store.saveMessage(chat, "assistant", "duplicate prompt")

        store.deleteMessageAt(chat, 1)

        assertEquals(
            listOf(
                StoredMessage("user", "duplicate prompt", "/tmp/first.jpg", "image/jpeg"),
                StoredMessage("assistant", "duplicate prompt"),
            ),
            store.messages(chat),
        )
    }

    @Test
    fun `deleteFromAt removes the indexed row and everything after it in the chat`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        val other = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        store.saveMessage(chat, "assistant", "second answer")
        store.saveMessage(other, "user", "other chat question")

        store.deleteFromAt(chat, 2)

        assertEquals(
            listOf(
                StoredMessage("user", "first question"),
                StoredMessage("assistant", "first answer"),
            ),
            store.messages(chat),
        )
        assertEquals(listOf(StoredMessage("user", "other chat question")), store.messages(other))
    }

    @Test
    fun `deleting the first user message re-derives a direct thread title`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        assertEquals("first question", store.summaries().single { it.id == chat }.title)

        store.deleteMessageAt(chat, 0)

        assertEquals("second question", store.summaries().single { it.id == chat }.title)
    }

    @Test
    fun `editing from the first message re-derives the title after the replacement is saved`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "old prompt")
        store.saveMessage(chat, "assistant", "old answer")

        store.deleteFromAt(chat, 0)
        assertEquals("", store.summaries().single { it.id == chat }.title)

        store.saveMessage(chat, "user", "new prompt")
        assertEquals("new prompt", store.summaries().single { it.id == chat }.title)
    }

    @Test
    fun `v3 database adds the custom title flag without losing data`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v3 ->
            v3.execSQL(
                "CREATE TABLE threads (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, title TEXT NOT NULL, " +
                    "owner_agent_id INTEGER, is_main INTEGER NOT NULL DEFAULT 0, " +
                    "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            )
            v3.execSQL(
                "CREATE TABLE messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL, " +
                    "sender_agent_id INTEGER, role TEXT NOT NULL, content TEXT NOT NULL, " +
                    "attachment_path TEXT, attachment_mime TEXT)",
            )
            v3.execSQL(
                "INSERT INTO threads (id, kind, title, owner_agent_id, is_main, created_at, updated_at) " +
                    "VALUES (7, 'direct', 'Old prompt', NULL, 0, 42, 42)",
            )
            v3.execSQL(
                "INSERT INTO messages (id, thread_id, sender_agent_id, role, content) " +
                    "VALUES (1, 7, NULL, 'user', 'Old prompt')",
            )
            v3.version = 3
        }

        val store = ChatStore(app)

        assertEquals("Old prompt", store.thread(7)?.title)
        store.updateThreadTitle(7, "Pinned")
        store.deleteMessageAt(7, 0)
        assertEquals("Pinned", store.summaries().single { it.id == 7L }.title)
    }

    @Test
    fun `explicit direct thread title survives deleting the first message`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.updateThreadTitle(chat, "Pinned title")

        store.deleteMessageAt(chat, 0)

        assertEquals("Pinned title", store.summaries().single { it.id == chat }.title)
    }

    @Test
    fun `deleteFromAt with an out-of-range index changes nothing`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "question")
        store.saveMessage(chat, "assistant", "answer")

        store.deleteFromAt(chat, 2)

        assertEquals(
            listOf(StoredMessage("user", "question"), StoredMessage("assistant", "answer")),
            store.messages(chat),
        )
    }

    @Test
    fun `clearAll removes chats and messages`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "hi")
        store.saveMessage(chat, "assistant", "hello")

        store.clearAll()

        assertEquals(emptyList<StoredMessage>(), store.messages(chat))
        assertEquals(emptyList<ChatSummary>(), store.summaries())
    }

    @Test
    fun `summary and watermark persist and stale commits are rejected`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.strawberryMainThread()
        store.saveMessage(chat, "user", "one")
        store.saveMessage(chat, "assistant", "two")
        store.saveMessage(chat, "user", "three")

        val firstRows = store.messageRows(chat)
        val through = firstRows[1].id
        assertTrue(store.commitSummary(chat, null, through, 2, "first summary"))
        val firstThread = store.thread(chat)!!
        assertEquals("first summary", firstThread.summary)
        assertEquals(through, firstThread.summaryThroughMessageId)
        // Same expected watermark but the commit no longer matches the current thread state.
        assertTrue(!store.commitSummary(chat, null, through, 2, "stale"))

        store.saveMessage(chat, "assistant", "four")
        val secondRows = store.messageRows(chat)
        val newThrough = secondRows.last().id
        assertTrue(
            store.commitSummary(
                chat,
                through,
                newThrough,
                secondRows.count { it.id <= newThrough },
                "second summary",
            ),
        )
        assertEquals("second summary", store.thread(chat)!!.summary)
        assertEquals(newThrough, store.thread(chat)!!.summaryThroughMessageId)

        // Deleting a message at/before the watermark discards summary + watermark.
        store.deleteMessage(firstRows[0].id)
        assertEquals(null, store.thread(chat)!!.summary)
        assertEquals(null, store.thread(chat)!!.summaryThroughMessageId)
        assertEquals(3, store.messages(chat).size)
    }

    @Test
    fun `deleting after watermark keeps summary while edit-like purge before watermark clears it`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.strawberryMainThread()
        store.saveMessage(chat, "user", "one")
        store.saveMessage(chat, "assistant", "two")
        store.saveMessage(chat, "user", "three")
        val rows = store.messageRows(chat)
        assertTrue(store.commitSummary(chat, null, rows[1].id, 2, "kept summary"))

        store.deleteMessage(rows[2].id)
        assertEquals("kept summary", store.thread(chat)!!.summary)
        assertEquals(rows[1].id, store.thread(chat)!!.summaryThroughMessageId)

        store.deleteFromAt(chat, 0)
        assertEquals(null, store.thread(chat)!!.summary)
        assertEquals(null, store.thread(chat)!!.summaryThroughMessageId)
    }

    @Test
    fun `deleting a thread removes its messages summary and watermark`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "one")
        store.saveMessage(chat, "assistant", "two")
        val rows = store.messageRows(chat)
        assertTrue(store.commitSummary(chat, null, rows.last().id, 2, "gone soon"))

        store.deleteThread(chat)

        assertEquals(null, store.thread(chat))
        assertEquals(emptyList<StoredMessage>(), store.messages(chat))
        assertEquals(null, store.threadSummary(chat))
    }

    private fun ChatStore.strawberryMainThread(): Long =
        mainThread(strawberryAgentId()).id
}
