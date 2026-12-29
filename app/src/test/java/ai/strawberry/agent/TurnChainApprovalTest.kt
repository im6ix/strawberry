package ai.strawberry.agent

import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.store.CheckpointStatus
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.ScheduleStore
import ai.strawberry.tools.ScheduleCancelTool
import ai.strawberry.tools.ScheduleCreateTool
import ai.strawberry.tools.ScheduleListTool
import ai.strawberry.tools.SchedulePauseTool
import ai.strawberry.tools.ScheduleUpdateTool
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
class TurnChainApprovalTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private lateinit var approvals: ApprovalStore
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

    private class FakeApprovalScheduler : ApprovalWorkScheduler {
        val enqueued = mutableListOf<Long>()
        var cleanupScheduled = 0
        override fun enqueueContinuation(approvalId: Long) {
            enqueued += approvalId
        }
        override fun scheduleCleanup() {
            cleanupScheduled++
        }
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        approvals = ApprovalStore(app)
    }

    private fun runner(
        model: ScriptedModel,
        ttlMillis: Long = 24L * 60L * 60L * 1000L,
    ) = TurnChainRunner(
        store = store,
        agents = agents,
        client = model,
        defaultModel = { "model-a" },
        approvalStore = approvals,
        approvalTtlMillis = { ttlMillis },
        clock = clock,
        zone = ZoneOffset.UTC,
    )

    private fun askTool(question: String, vararg options: String) = ScriptedModel.Step.Tool(
        "ask_user",
        JSONObject()
            .put("question", question)
            .put("options", JSONArray(options.toList())),
    )

    @Test
    fun `ask user parks the chain and answering resumes with the chosen option`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            askTool("Which exam should I check?", "Math", "Physics", "Cancel"),
            ScriptedModel.Step.Answer("Checking Math."),
        )
        val first = runBlocking { runner(model).run(thread.id, "check my exams") }

        assertTrue(first.parked)
        val approvalId = first.approvalId!!
        val approval = approvals.get(approvalId)!!
        assertEquals(ApprovalKind.ASK_USER, approval.kind)
        assertEquals(agent.id, approval.requestingAgentId)
        assertEquals("Which exam should I check?", approval.question)
        assertEquals(listOf("Math", "Physics", "Cancel"), approval.options)
        assertEquals(ApprovalStatus.PENDING, approval.status)
        assertEquals(
            "Which exam should I check?",
            store.messageRows(thread.id).single { it.message.approvalId == approvalId }.message.content,
        )
        assertEquals(CheckpointStatus.ACTIVE, approvals.activeCheckpoint(approvalId)!!.status)

        val outcome = approvals.answer(approvalId, "Math", clock.millis())
        assertTrue(outcome is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val resumed = runBlocking { runner(model).resumeApproval(approvalId) }

        assertEquals("Checking Math.", resumed.answers.single().content)
        val messages = store.messages(thread.id)
        assertEquals(listOf("user", "approval", "assistant"), messages.map { it.role })
        assertEquals("Which exam should I check?\nAnswer: Math", messages[1].content)
        assertEquals("Checking Math.", messages.last().content)
        // The resumed model request gets the chosen label as the tool result.
        val toolResult = model.requests.last().messages.last()
        assertEquals("tool", toolResult.role)
        assertEquals("Math", JSONObject(toolResult.content).getString("answer"))
        assertNotNull(approvals.checkpointForApproval(approvalId))
        assertEquals(CheckpointStatus.RESUMED, approvals.checkpointForApproval(approvalId)!!.status)
    }

    @Test
    fun `cancel aborts the parked chain without resuming`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(askTool("Which one?", "Math", "Physics"))
        val parked = runBlocking { runner(model).run(thread.id, "check") }
        val approvalId = parked.approvalId!!

        val outcome = approvals.answer(approvalId, Approval.OPTION_CANCEL, clock.millis())
        assertTrue(outcome is ai.strawberry.store.ApprovalAnswerOutcome.Cancelled)
        assertEquals(ApprovalStatus.CANCELLED, approvals.get(approvalId)!!.status)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approvalId)!!.status)
        assertNull(approvals.activeCheckpoint(approvalId))

        val resumed = runBlocking { runner(model).resumeApproval(approvalId) }
        assertTrue(resumed.answers.isEmpty())
        assertEquals(2, store.messages(thread.id).size)
        assertEquals("Which one?\nCancelled", store.messages(thread.id)[1].content)
    }

    @Test
    fun `nested delegated agent approval parks and resumes the whole stack`() {
        val lead = agents.create("Lead", "Coordinates work.", "Delegate to Calendar.")
        val calendar = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(lead.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Calendar").put("task", "Check exam dates"),
                id = "call_delegate",
            ),
            askTool("Which semester?", "Fall", "Spring"),
            ScriptedModel.Step.Answer("Fall exams are Friday."),
            ScriptedModel.Step.Answer("Calendar says Fall exams are Friday."),
        )

        val parked = runBlocking { runner(model).run(thread.id, "when are exams?") }
        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals(calendar.id, approval.requestingAgentId)
        assertEquals(listOf("Fall", "Spring", "Cancel"), approval.options)

        approvals.answer(approval.id, "Fall", clock.millis())
        val done = runBlocking { runner(model).resumeApproval(approval.id) }
        assertEquals("Calendar says Fall exams are Friday.", done.answers.single().content)
        val assistant = store.messages(thread.id).filter { it.role == "assistant" }
        assertEquals(listOf(lead.id, calendar.id, lead.id), assistant.map { it.senderAgentId })
        assertTrue(assistant[0].content.startsWith("@Calendar Check exam dates"))
        assertEquals("Fall exams are Friday.", assistant[1].content)
        assertEquals("Calendar says Fall exams are Friday.", assistant[2].content)
        val parentRequest = model.requests.last()
        assertTrue(parentRequest.messages.any { it.role == "tool" && it.content.contains("Fall exams are Friday.") })
        assertTrue(
            "child answer must not also be injected as a new user message",
            parentRequest.messages.none { it.role == "user" && it.content.contains("Fall exams are Friday.") },
        )
    }


    @Test
    fun `removed group member cannot resume a parked checkpoint`() {
        val lead = agents.create("Lead", "Coordinates work.", "Delegate.")
        val calendar = agents.create("Calendar", "Manages events.", "Check exams.")
        val group = store.createGroupThread(listOf(lead.id, calendar.id))
        val model = ScriptedModel(askTool("Which exam?", "Math"))
        val parked = runBlocking { runner(model).run(group.id, "@Calendar check") }
        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        store.removeMember(group.id, calendar.id)

        val outcome = approvals.answer(approval.id, "Math", clock.millis())
        assertTrue(outcome is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val resumed = runBlocking { runner(model).resumeApproval(approval.id) }

        assertTrue(resumed.answers.isEmpty())
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertEquals(1, model.requests.size)
        assertTrue(store.messages(group.id).none { it.role == "assistant" })
    }

    @Test
    fun `spawn approval never persists an always allow grant`() {
        val agent = agents.create("Strawberry", "Supervisor.", "Spawn helpers.")
        val thread = store.mainThread(agent.id)
        val approval = approvals.createPending(
            threadId = thread.id,
            requestingAgentId = agent.id,
            kind = ApprovalKind.POLICY_GATE,
            capability = "spawn_agent",
            toolName = "spawn_agent",
            toolCallId = "call_spawn",
            question = "Create a helper?",
            options = listOf("Allow once", "Always allow for Strawberry"),
            expiresAt = clock.millis() + 60_000L,
            now = clock.millis(),
            checkpointPayload = { "{}" },
        )

        val outcome = approvals.answer(approval.id, "Always allow for Strawberry", clock.millis())

        assertTrue(outcome is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        assertFalse(agents.hasGrant(agent.id, "spawn_agent"))
    }

    @Test
    fun `policy gate blocks schedule mutations until allow once or always allow`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        var executed = 0
        val gated = object : Tool {
            override val name = "schedule_create"
            override val capability: Capability = Capability.SCHEDULE_MANAGE
            override fun schema(): JSONObject = JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", name))
            override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
                executed++
                return ToolResult(true, JSONObject().put("created", true))
            }
        }
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("schedule_create", JSONObject(), id = "call_1"),
            ScriptedModel.Step.Answer("Tried to create it."),
            ScriptedModel.Step.Tool("schedule_create", JSONObject(), id = "call_2"),
            ScriptedModel.Step.Answer("Tried again."),
        )
        val gatedRunner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            toolFactory = { _, _, _ -> listOf(gated) },
            approvalStore = approvals,
            clock = clock,
            zone = ZoneOffset.UTC,
        )
        val parked = runBlocking { gatedRunner.run(thread.id, "make a schedule") }
        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals(ApprovalKind.POLICY_GATE, approval.kind)
        assertEquals("schedule_manage", approval.capability)
        assertEquals(
            listOf(
                "Allow once",
                "Always allow for Calendar",
                Approval.OPTION_CANCEL,
            ),
            approval.options,
        )
        assertTrue(agents.grants(agent.id).isEmpty())
        assertEquals(0, executed)

        approvals.answer(approval.id, "Allow once", clock.millis())
        val done = runBlocking { gatedRunner.resumeApproval(approval.id) }
        assertEquals("Tried to create it.", done.answers.single().content)
        assertEquals(1, executed)
        assertTrue(agents.grants(agent.id).isEmpty())

        // Always allow records a per-agent grant and future calls skip the card.
        val secondParked = runBlocking { gatedRunner.run(thread.id, "make another schedule") }
        assertTrue(secondParked.parked)
        val secondApproval = approvals.get(secondParked.approvalId!!)!!
        val manager = ApprovalManager(
            approvals = approvals,
            agents = agents,
            chatStore = store,
            scheduleStore = null,
            notifier = ScheduleNotifier(RuntimeEnvironment.getApplication(), AppPresence(), agents),
            presence = AppPresence().apply { setForeground(true) },
            chatEvents = ChatEvents(),
            scheduler = FakeApprovalScheduler(),
            clock = clock,
            localResume = { id, emit -> gatedRunner.resumeApproval(id, emit) },
        )
        runBlocking {
            manager.answerAndResume(secondApproval.id, "Always allow for Calendar", runner = gatedRunner)
        }
        assertTrue(agents.hasGrant(agent.id, "schedule_manage"))
        // Remaining scripted steps: the resume executes the second tool then answers.
        assertEquals(2, executed)
        assertEquals("Tried again.", store.messages(thread.id).last().content)
    }

    @Test
    fun `always allow grant is remembered per agent and capability`() {
        val first = agents.create("First", "First.", "First.")
        val second = agents.create("Second", "Second.", "Second.")
        assertTrue(agents.grant(first.id, "schedule_manage"))
        assertTrue(agents.hasGrant(first.id, "schedule_manage"))
        assertFalse(agents.hasGrant(second.id, "schedule_manage"))
        assertFalse(agents.hasGrant(first.id, "calendar_read"))
        agents.grant(first.id, "schedule_manage")
        assertEquals(1, agents.grants(first.id).count { it == "schedule_manage" })
    }

    @Test
    fun `calendar capability can be declared by a future tool and is gated`() {
        val agent = agents.create("Calendar", "Events.", "Read events.")
        val thread = store.mainThread(agent.id)
        val calendarTool = object : Tool {
            override val name = "calendar_events"
            override val capability: Capability = Capability.CALENDAR_READ
            override fun schema(): JSONObject = JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", name))
            override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult =
                ToolResult(true, JSONObject().put("events", JSONArray()))
        }
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("calendar_events", JSONObject(), id = "call_cal"),
            ScriptedModel.Step.Answer("Read your calendar."),
        )
        val runnerWithTool = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            toolFactory = { _, _, _ -> listOf(calendarTool) },
            approvalStore = approvals,
            clock = clock,
            zone = ZoneOffset.UTC,
        )
        val parked = runBlocking { runnerWithTool.run(thread.id, "what is on my calendar?") }
        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals("calendar_read", approval.capability)
        assertEquals(listOf("Allow once", "Always allow for Calendar", "Cancel"), approval.options)
    }

    @Test
    fun `resumed continuation sees messages added to the thread while parked`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            askTool("Which exam?", "Math", "Physics"),
            ScriptedModel.Step.Answer("Checking Math now."),
        )
        val parked = runBlocking { runner(model).run(thread.id, "check my exams") }
        val approvalId = parked.approvalId!!
        store.saveMessage(thread.id, "user", "actually check physics too")
        approvals.answer(approvalId, "Math", clock.millis())
        runBlocking { runner(model).resumeApproval(approvalId) }

        val resumedRequest = model.requests.last()
        assertTrue(
            resumedRequest.messages.any { it.content.contains("actually check physics too") },
        )
    }

    @Test
    fun `expired approval cancels checkpoint adds quiet note and rejects late answer`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(askTool("Which exam?", "Math", "Physics"))
        val parked = runBlocking {
            runner(model, ttlMillis = 1_000L).run(thread.id, "check my exams")
        }
        val approvalId = parked.approvalId!!
        val now = clock.millis() + 2_000L

        val expired = approvals.expireOverdue(now)
        assertEquals(1, expired.size)
        val approval = approvals.get(approvalId)!!
        assertEquals(ApprovalStatus.EXPIRED, approval.status)
        assertEquals(CheckpointStatus.EXPIRED, approvals.checkpointForApproval(approvalId)!!.status)
        val messages = store.messages(thread.id)
        assertEquals("system", messages.last().role)
        assertTrue(messages.last().content.contains("expired", ignoreCase = true))
        assertTrue(messages.last().content.lines().size == 1)
        assertEquals("Which exam?\nExpired", messages.single { it.role == "approval" }.content)

        val late = approvals.answer(approvalId, "Math", now + 1_000L)
        assertTrue(late is ai.strawberry.store.ApprovalAnswerOutcome.Rejected)
    }

    @Test
    fun `schedule mutation tools declare the schedule manage capability while listing stays ungated`() {
        val app = RuntimeEnvironment.getApplication()
        val scheduleStore = ScheduleStore(app)
        val scheduler = FakeScheduleScheduler()
        val tools = listOf(
            ScheduleCreateTool(scheduleStore, scheduler, { true }, clock, { ZoneOffset.UTC }),
            ScheduleUpdateTool(scheduleStore, scheduler, clock, { ZoneOffset.UTC }),
            SchedulePauseTool(scheduleStore, scheduler, clock),
            ScheduleCancelTool(scheduleStore, scheduler),
            ScheduleListTool(scheduleStore),
        )
        assertEquals(
            listOf(
                Capability.SCHEDULE_MANAGE,
                Capability.SCHEDULE_MANAGE,
                Capability.SCHEDULE_MANAGE,
                Capability.SCHEDULE_MANAGE,
                null,
            ),
            tools.map { it.capability },
        )
        assertEquals(Capability.SPAWN_AGENT, PolicyGate.capabilityForToolName("spawn_agent"))
        assertEquals(false, Capability.SPAWN_AGENT.allowsPersistentGrant)
        val spawnOptions = PolicyGate.requestFor("Strawberry", Capability.SPAWN_AGENT).options
        assertEquals(listOf("Create", "Cancel"), spawnOptions)
    }

    @Test
    fun `approval expiry preference defaults to 24 hours and is configurable`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("strawberry-test-ttl", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(24L, ai.strawberry.AppPrefs.approvalTtlHours(prefs))
        assertEquals(24L * 60L * 60L * 1000L, ai.strawberry.AppPrefs.approvalTtlMillis(prefs))
        ai.strawberry.AppPrefs.setApprovalTtlHours(prefs, 6L)
        assertEquals(6L, ai.strawberry.AppPrefs.approvalTtlHours(prefs))
    }
}
