package ai.strawberry.agent

import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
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
class SpawnAgentTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private lateinit var approvals: ApprovalStore
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        approvals = ApprovalStore(app)
    }

    private fun runner(model: ScriptedModel) = TurnChainRunner(
        store = store,
        agents = agents,
        client = model,
        defaultModel = { "model-a" },
        approvalStore = approvals,
        approvalTtlMillis = { 24L * 60L * 60L * 1000L },
        clock = clock,
        zone = ZoneOffset.UTC,
    )

    private fun spawnStep(): ScriptedModel.Step.Tool = ScriptedModel.Step.Tool(
        "spawn_agent",
        JSONObject()
            .put("name", "University")
            .put("avatar", "🎓")
            .put("description", "Checks the university portal for important updates.")
            .put("instructions", "Check the uni site daily, report important changes, and add deadlines to the calendar.")
            .put("task", "Check the university website now for anything important."),
        id = "call_spawn",
    )

    @Test
    fun `spawn parks for approval then creates helper with main thread task and first run`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val model = ScriptedModel(
            spawnStep(),
            ScriptedModel.Step.Answer("The university site has a new exam notice."),
            ScriptedModel.Step.Answer("Created University in its own chat."),
        )

        val parked = runBlocking { runner(model).run(thread.id, "check my uni website daily") }

        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals(ApprovalKind.POLICY_GATE, approval.kind)
        assertEquals("spawn_agent", approval.capability)
        assertEquals(listOf("Create", Approval.OPTION_CANCEL), approval.options)
        assertFalse("cancelling is required but nothing is created before approval", agents.list().any { it.name == "University" })
        val payload = JSONObject(approval.payload ?: error("spawn proposal payload missing"))
        assertEquals("University", payload.getString("name"))
        assertEquals("🎓", payload.getString("avatar"))
        assertEquals("Checks the university portal for important updates.", payload.getString("description"))
        assertEquals(
            "Check the uni site daily, report important changes, and add deadlines to the calendar.",
            payload.getString("instructions"),
        )
        assertEquals("Check the university website now for anything important.", payload.getString("task"))

        val outcome = approvals.answer(approval.id, "Create", clock.millis())
        assertTrue(outcome is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val resumed = runBlocking { runner(model).resumeApproval(approval.id) }

        val helper = agents.findByName("University")
        assertNotNull(helper)
        helper!!
        assertEquals(strawberry.id, helper.createdByAgentId)
        assertEquals("Checks the university portal for important updates.", helper.description)
        assertEquals(
            "Check the uni site daily, report important changes, and add deadlines to the calendar.",
            helper.instructions,
        )
        assertEquals("🎓", helper.avatarEmoji)
        assertFalse(helper.isSupervisor)

        val main = store.mainThread(helper.id)
        assertTrue(main.isMain)
        assertEquals(helper.id, main.ownerAgentId)
        val messages = store.messages(main.id)
        assertEquals(listOf("user", "assistant"), messages.map { it.role })
        assertEquals("Check the university website now for anything important.", messages[0].content)
        assertNull(messages[0].senderAgentId)
        assertEquals("The university site has a new exam notice.", messages[1].content)
        assertEquals(helper.id, messages[1].senderAgentId)

        assertEquals("Created University in its own chat.", store.messages(thread.id).last().content)
        assertEquals("Created University in its own chat.", resumed.answers.last().content)
        val spawnToolResult = model.requests[2].messages.last()
        assertEquals("tool", spawnToolResult.role)
        assertTrue(spawnToolResult.content.contains("created and assigned"))
        assertTrue(spawnToolResult.content.contains("University"))
        assertTrue(agents.directory(excludeAgentId = strawberry.id).any { it.id == helper.id })
    }

    @Test
    fun `cancelling a spawn creates no agent thread or task`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val model = ScriptedModel(spawnStep())
        val parked = runBlocking { runner(model).run(thread.id, "check my uni website daily") }

        val approval = approvals.get(parked.approvalId!!)!!
        val cancelled = approvals.answer(approval.id, Approval.OPTION_CANCEL, clock.millis())

        assertTrue(cancelled is ai.strawberry.store.ApprovalAnswerOutcome.Cancelled)
        assertEquals(ApprovalStatus.CANCELLED, approvals.get(approval.id)!!.status)
        assertEquals(1, agents.list().size)
        assertEquals(1, store.threads().size)
        assertFalse(store.messages(thread.id).any { it.role == "assistant" })
        val resumed = runBlocking { runner(model).resumeApproval(approval.id) }
        assertTrue(resumed.answers.isEmpty())
        assertEquals(1, agents.list().size)
        assertEquals(1, store.threads().size)
    }

    @Test
    fun `spawn can hand off to an async starter after assigning the task`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val calls = mutableListOf<Triple<Long, Long, String>>()
        val model = ScriptedModel(
            spawnStep(),
            ScriptedModel.Step.Answer("Created University and assigned its first task."),
        )
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            approvalStore = approvals,
            approvalTtlMillis = { 24L * 60L * 60L * 1000L },
            clock = clock,
            zone = ZoneOffset.UTC,
            spawnStarter = { agent, main, task ->
                calls += Triple(agent.id, main.id, task)
            },
        )
        val parked = runBlocking { runner.run(thread.id, "check my uni website daily") }
        val approval = approvals.get(parked.approvalId!!)!!
        approvals.answer(approval.id, "Create", clock.millis())
        val resumed = runBlocking { runner.resumeApproval(approval.id) }

        val helper = agents.findByName("University")!!
        val main = store.mainThread(helper.id)
        assertEquals(
            listOf(Triple(helper.id, main.id, "Check the university website now for anything important.")),
            calls,
        )
        assertEquals(listOf("Check the university website now for anything important."), store.messages(main.id).map { it.content })
        assertEquals("Created University and assigned its first task.", resumed.answers.single().content)
    }

    @Test
    fun `invalid spawn arguments return a tool error without an approval card or agent`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "spawn_agent",
                JSONObject().put("name", "Incomplete"),
                id = "call_bad_spawn",
            ),
            ScriptedModel.Step.Answer("I could not create that agent."),
        )
        val result = runBlocking { runner(model).run(thread.id, "make something") }

        assertFalse(result.parked)
        assertTrue(approvals.forThread(thread.id).isEmpty())
        assertEquals(1, agents.list().size)
        assertEquals("I could not create that agent.", result.answers.single().content)
        val toolResult = model.requests[1].messages.last()
        assertEquals("tool", toolResult.role)
        assertTrue(toolResult.content.contains("error"))
    }

    @Test
    fun `any agent can spawn and spawn is gated again even if a grant row exists`() {
        val calendar = agents.create("Calendar", "Manages events.", "Track deadlines.")
        agents.grant(calendar.id, "spawn_agent")
        val thread = store.mainThread(calendar.id)
        val model = ScriptedModel(
            spawnStep(),
            ScriptedModel.Step.Answer("Helper finished its first check."),
            ScriptedModel.Step.Answer("I created a University helper."),
        )

        val parked = runBlocking { runner(model).run(thread.id, "I also need a uni watcher") }

        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals(listOf("Create", Approval.OPTION_CANCEL), approval.options)
        assertFalse(approval.options.any { it.contains("Always allow", ignoreCase = true) })
        approvals.answer(approval.id, "Create", clock.millis())
        runBlocking { runner(model).resumeApproval(approval.id) }

        val helper = agents.findByName("University")!!
        assertEquals(calendar.id, helper.createdByAgentId)
        assertEquals("Helper finished its first check.", store.messages(store.mainThread(helper.id).id)[1].content)
        assertEquals("I created a University helper.", store.messages(thread.id).last().content)
    }
}
