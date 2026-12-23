package ai.strawberry.store

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApprovalStoreUpgradeTest {

    @Test
    fun `v6 approval table upgrade adds payload column and keeps existing approvals`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v6 ->
            v6.execSQL(
                "CREATE TABLE approvals (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "thread_id INTEGER NOT NULL, " +
                    "requesting_agent_id INTEGER NOT NULL, " +
                    "kind TEXT NOT NULL, " +
                    "capability TEXT, " +
                    "tool_name TEXT, " +
                    "tool_call_id TEXT, " +
                    "question TEXT NOT NULL, " +
                    "options TEXT NOT NULL, " +
                    "status TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "expires_at INTEGER NOT NULL, " +
                    "answered_at INTEGER, " +
                    "answer TEXT, " +
                    "message_id INTEGER)",
            )
            v6.execSQL(
                "INSERT INTO approvals " +
                    "(id, thread_id, requesting_agent_id, kind, question, options, status, created_at, expires_at) " +
                    "VALUES (3, 7, 1, 'ask_user', 'Old question?', '[\"Yes\",\"Cancel\"]', 'pending', 10, 100)",
            )
            v6.version = 6
        }

        val approvals = ApprovalStore(app)
        val old = approvals.get(3)!!
        assertEquals("Old question?", old.question)
        assertEquals(listOf("Yes", "Cancel"), old.options)
        assertNull(old.payload)

        val store = ChatStore(app)
        val thread = store.mainThread(RuntimeEnvironment.getApplication().let {
            AgentStore(it).strawberry().id
        })
        val created = approvals.createPending(
            threadId = thread.id,
            requestingAgentId = 1,
            kind = ai.strawberry.store.ApprovalKind.POLICY_GATE,
            capability = "spawn_agent",
            toolName = "spawn_agent",
            toolCallId = "call_1",
            question = "Create a new agent?",
            options = listOf("Create", "Cancel"),
            expiresAt = 200,
            now = 20,
            payload = """{"name":"University"}""",
            checkpointPayload = { "{}" },
        )
        assertEquals("""{"name":"University"}""", approvals.get(created.id)!!.payload)
    }
}
