package ai.strawberry.store

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDeletionTest {

    private lateinit var app: Application
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private lateinit var approvals: ApprovalStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        approvals = ApprovalStore(app)
        memories = MemoryStore(app)
    }

    private fun pendingApproval(
        threadId: Long,
        requestingAgentId: Long,
        question: String,
        now: Long = 1_000L,
    ): Approval = approvals.createPending(
        threadId = threadId,
        requestingAgentId = requestingAgentId,
        kind = ApprovalKind.ASK_USER,
        capability = null,
        toolName = "ask_user",
        toolCallId = "call_1",
        question = question,
        options = listOf("Yes"),
        expiresAt = now + 60_000L,
        now = now,
    ) { "{}" }

    @Test
    fun `deleting an agent cleans up owned data and cancels its remaining group approvals`() {
        val strawberry = agents.strawberry()
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")

        val calendarMain = store.mainThread(calendar.id)
        val calendarExtra = store.newThread(calendar.id)
        store.saveAgentMessage(calendarMain.id, calendar.id, "assistant", "Main kept? no")
        store.saveAgentMessage(calendarExtra.id, calendar.id, "assistant", "Extra kept? no")
        store.saveUserMessageForTest(calendarExtra.id, "unique deleted phrase")
        val studyMain = store.mainThread(study.id)
        store.saveAgentMessage(studyMain.id, study.id, "assistant", "Study stays")

        val sharedGroup = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        val soloGroup = store.createGroupThread(listOf(calendar.id), "Solo")
        val carApprovalInGroup = pendingApproval(sharedGroup.id, calendar.id, "Delete me?")
        val studyApprovalInCalendarThread = pendingApproval(calendarMain.id, study.id, "Study card")

        assertTrue(agents.grant(calendar.id, "calendar_read"))
        assertTrue(agents.grant(study.id, "calendar_write"))
        memories.remember(MemoryScope.SHARED, null, "Lives in Berlin.", now = 1)
        memories.remember(MemoryScope.AGENT, calendar.id, "Exams red.", now = 2)
        memories.remember(MemoryScope.AGENT, study.id, "Quizzes green.", now = 3)
        memories.addNote(calendar.id, calendarMain.id, "Calendar note")
        memories.addNote(study.id, studyMain.id, "Study note")

        assertTrue(store.deleteAgent(calendar.id))

        assertNull(agents.get(calendar.id))
        assertNull(store.thread(calendarMain.id))
        assertNull(store.thread(calendarExtra.id))
        assertNull(store.thread(soloGroup.id))
        assertTrue(store.messages(calendarMain.id).isEmpty())
        assertTrue(store.messages(calendarExtra.id).isEmpty())
        assertNull(approvals.get(studyApprovalInCalendarThread.id))
        assertNull(approvals.checkpointForApproval(studyApprovalInCalendarThread.id))

        // Shared groups remain for the surviving member; removed member loses access.
        assertNotNull(store.thread(sharedGroup.id))
        assertEquals(listOf(study.id), store.members(sharedGroup.id))
        assertFalse(store.isMember(sharedGroup.id, calendar.id))

        // A pending approval requested by the deleted agent in a surviving group is cancelled.
        val cancelled = approvals.get(carApprovalInGroup.id)
        assertNotNull(cancelled)
        assertEquals(ApprovalStatus.CANCELLED, cancelled!!.status)
        assertEquals(Approval.OPTION_CANCEL, cancelled.answer)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(cancelled.id)!!.status)
        assertTrue(store.messages(sharedGroup.id).any { it.role == "approval" && it.content.contains("Cancelled") })

        assertTrue(agents.grants(calendar.id).isEmpty())
        assertTrue(memories.agentEntries(calendar.id).isEmpty())
        assertTrue(memories.allNotes().none { it.agentId == calendar.id })
        assertNotNull(agents.get(study.id))
        assertEquals(setOf("calendar_write"), agents.grants(study.id))
        assertEquals(listOf("Quizzes green."), memories.agentEntries(study.id).map { it.text })
        assertEquals(listOf("Lives in Berlin."), memories.sharedEntries().map { it.text })
        assertEquals(listOf("Study note"), memories.allNotes().map { it.text })
        assertNotNull(store.thread(studyMain.id))

        // Deleted thread content is gone from recall.
        assertTrue(store.searchHistory(strawberry.id, "unique deleted phrase").isEmpty())
        assertEquals(listOf("Study stays"), store.messages(studyMain.id).map { it.content })
    }

    @Test
    fun `deleting an agent cancels pending approvals outside groups but keeps completed answers`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val studyMain = store.mainThread(study.id)
        val pending = pendingApproval(studyMain.id, calendar.id, "Pending question")
        val completed = pendingApproval(studyMain.id, calendar.id, "Completed question")
        approvals.answer(completed.id, "Yes", now = 2_000L)
        approvals.markCheckpoint(completed.id, CheckpointStatus.RESUMED)

        assertTrue(store.deleteAgent(calendar.id))

        val cancelled = approvals.get(pending.id)!!
        assertEquals(ApprovalStatus.CANCELLED, cancelled.status)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(pending.id)!!.status)
        val kept = approvals.get(completed.id)!!
        assertEquals(ApprovalStatus.ANSWERED, kept.status)
        assertEquals("Yes", kept.answer)
        assertEquals(CheckpointStatus.RESUMED, approvals.checkpointForApproval(completed.id)!!.status)
    }

    @Test
    fun `deleting an agent preserves an expired approval with an active checkpoint`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val studyMain = store.mainThread(study.id)
        val expired = pendingApproval(studyMain.id, calendar.id, "Expired question")
        store.writableDatabase.execSQL(
            "UPDATE approvals SET status = ? WHERE id = ?",
            arrayOf<Any>(ApprovalStatus.EXPIRED.db(), expired.id),
        )

        assertTrue(store.deleteAgent(calendar.id))

        val kept = approvals.get(expired.id)!!
        assertEquals(ApprovalStatus.EXPIRED, kept.status)
        assertNull(kept.answer)
        assertEquals(CheckpointStatus.ACTIVE, approvals.checkpointForApproval(expired.id)!!.status)
    }

    @Test
    fun `failed agent deletion skips deferred thread and approval cleanup`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        var threadCleanupRan = false
        var approvalCleanupRan = false
        store.onBeforeThreadDelete = { { threadCleanupRan = true } }
        store.onBeforeAgentDelete = { approvalCleanupRan = true }
        store.writableDatabase.execSQL(
            "CREATE TRIGGER fail_agent_delete BEFORE DELETE ON agents " +
                "BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )

        assertTrue(runCatching { store.deleteAgent(calendar.id) }.isFailure)

        assertNotNull(agents.get(calendar.id))
        assertFalse(threadCleanupRan)
        assertFalse(approvalCleanupRan)
    }

    @Test
    fun `strawberry supervisor and missing agents cannot be deleted`() {
        val strawberry = agents.strawberry()
        val strawberryMain = store.mainThread(strawberry.id)
        store.saveAgentMessage(strawberryMain.id, strawberry.id, "assistant", "Still here")

        assertFalse(store.deleteAgent(strawberry.id))
        assertNotNull(agents.get(strawberry.id))
        assertNotNull(store.thread(strawberryMain.id))

        assertFalse(store.deleteAgent(999_999L))
    }

    private fun ChatStore.saveUserMessageForTest(threadId: Long, text: String) {
        saveMessage(threadId, "user", text)
    }
}
