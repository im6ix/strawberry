package ai.strawberry.agent

import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TurnChainRunnerTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
    }

    @After
    fun tearDown() {
        ModelCatalog.clear()
    }

    private fun runner(
        model: ScriptedModel,
        limits: TurnChainLimits = TurnChainLimits(),
        defaultModel: () -> String = { "model-a" },
    ) = TurnChainRunner(
        store = store,
        agents = agents,
        client = model,
        defaultModel = defaultModel,
        limits = limits,
        clock = clock,
        zone = ZoneOffset.UTC,
    )

    @Test
    fun `router request stays within a small model window while keeping member names`() = runBlocking {
        ModelCatalog.update(listOf(ModelInfo("tiny", "Tiny", 1_000, vision = false)))
        try {
            val alpha = agents.create("Alpha", "Handles quizzes. " + "a".repeat(2_000), "Quiz job.")
            val beta = agents.create("Beta", "Handles events. " + "b".repeat(2_000), "Event job.")
            val model = ScriptedModel(ScriptedModel.Step.Answer("Beta"))
            val router = GroupRouter(model) { "tiny" }

            val chosen = router.choose(
                userMessage = "what is on my calendar? " + "u".repeat(2_000),
                recentMessages = (1..12).map { "User: " + "r".repeat(1_500) },
                members = listOf(alpha, beta),
            )

            assertEquals("Beta", chosen?.name)
            val request = model.requests.single()
            assertTrue(
                ContextBudget.estimateMessagesTokens(request.messages) <=
                    ContextBudget.usableWindow(1_000),
            )
            val prompt = request.messages.last().content
            assertTrue(prompt.contains("Alpha"))
            assertTrue(prompt.contains("Beta"))
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `direct run uses owner identity saves attribution and includes team directory`() {
        val strawberry = agents.strawberry()
        val calendar = agents.create("Calendar", "Manages events.", "Color exams red.")
        val thread = store.createMainThread(calendar.id)
        val model = ScriptedModel(ScriptedModel.Step.Answer("Done."))

        val result = runBlocking {
            runner(model).run(thread.id, "help me")
        }

        assertEquals(listOf("Done."), result.answers.map { it.content })
        val messages = store.messages(thread.id)
        assertEquals(listOf("user", "assistant"), messages.map { it.role })
        assertTrue(messages[0].senderAgentId == null)
        assertEquals(calendar.id, messages[1].senderAgentId)
        val system = model.requests.single().messages.first()
        assertEquals("system", system.role)
        assertTrue(system.content.contains("You are Calendar"))
        assertTrue(system.content.contains("Color exams red."))
        assertTrue(system.content.contains("Manages events."))
        assertTrue(system.content.contains("Strawberry"))
        assertTrue(system.content.contains("supervisor"))
        assertTrue(system.content.contains("delegate"))
        assertTrue(system.content.contains("History recall"))
        assertTrue(system.content.contains("search_history"))
        assertTrue(strawberry.isSupervisor)
    }

    @Test
    fun `delegation posts visible mention returns answer to caller and saves each speaker`() {
        val lead = agents.create("Lead", "Coordinates work.", "Ask Calendar for dates.")
        val calendar = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.createMainThread(lead.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Calendar").put("task", "Check exam dates"),
                id = "call_1",
            ),
            ScriptedModel.Step.Answer("Exams are Friday."),
            ScriptedModel.Step.Answer("Calendar says exams are Friday."),
        )

        val result = runBlocking { runner(model).run(thread.id, "When are exams?") }

        assertEquals(listOf("Calendar says exams are Friday."), result.answers.map { it.content })
        val messages = store.messages(thread.id)
        assertEquals(3, messages.count { it.role == "assistant" })
        assertEquals("When are exams?", messages[0].content)
        assertEquals("@Calendar Check exam dates", messages[1].content)
        assertEquals(lead.id, messages[1].senderAgentId)
        assertEquals("Exams are Friday.", messages[2].content)
        assertEquals(calendar.id, messages[2].senderAgentId)
        assertEquals("Calendar says exams are Friday.", messages[3].content)
        assertEquals(lead.id, messages[3].senderAgentId)

        assertEquals(3, model.requests.size)
        val targetSystem = model.requests[1].messages.first().content
        assertTrue(targetSystem.contains("You are Calendar"))
        assertTrue(model.requests[1].messages.any { it.content.contains("@Calendar Check exam dates") })
        val toolResult = model.requests[2].messages.last()
        assertEquals("tool", toolResult.role)
        assertTrue(toolResult.content.contains("Exams are Friday."))
    }

    @Test
    fun `multiple group mentions run in mention order and later agent sees earlier answer`() {
        val a = agents.create("Alpha", "First.", "First job.")
        val b = agents.create("Beta", "Second.", "Second job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Beta did it."),
            ScriptedModel.Step.Answer("Alpha followed."),
        )

        val result = runBlocking {
            runner(model).run(group.id, "@Beta go first then @Alpha")
        }

        assertEquals(listOf("Beta", "Alpha"), result.answers.map { it.agentName })
        val assistant = store.messages(group.id).filter { it.role == "assistant" }
        assertEquals(listOf(b.id, a.id), assistant.map { it.senderAgentId })
        val alphaMessages = model.requests[1].messages.map { it.content }
        assertTrue(alphaMessages.any { it.contains("Beta: Beta did it.") })
    }

    @Test
    fun `group auto-router picks one member without posting a router message`() {
        val a = agents.create("Alpha", "Handles quizzes.", "Quiz job.")
        val b = agents.create("Beta", "Handles events.", "Event job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Beta"),
            ScriptedModel.Step.Answer("Event answer."),
        )

        val result = runBlocking { runner(model).run(group.id, "what is on my calendar?") }

        assertEquals(listOf("Beta"), result.answers.map { it.agentName })
        assertEquals(2, model.requests.size)
        val routerSystem = model.requests[0].messages.first().content
        assertTrue(routerSystem.contains("member"))
        val stored = store.messages(group.id)
        assertEquals(listOf("user", "assistant"), stored.map { it.role })
        assertEquals(b.id, stored[1].senderAgentId)
    }

    @Test
    fun `group router failure posts a notice and runs no agent`() {
        val a = agents.create("Alpha", "Handles quizzes.", "Quiz job.")
        val b = agents.create("Beta", "Handles events.", "Event job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val model = ScriptedModel(ScriptedModel.Step.Answer("NONE"))

        val result = runBlocking { runner(model).run(group.id, "hello group") }

        assertTrue(result.answers.isEmpty())
        assertEquals(1, model.requests.size)
        val stored = store.messages(group.id)
        assertEquals(listOf("user", "system"), stored.map { it.role })
        assertTrue(stored.last().content.contains("@"))
        assertTrue(stored.last().content.contains("mention", ignoreCase = true))
    }

    @Test
    fun `direct thread can temporarily pull in any teammate without adding membership`() {
        val lead = agents.create("Lead", "Lead.", "Lead job.")
        val helper = agents.create("Helper", "Helper.", "Helper job.")
        val direct = store.createMainThread(lead.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Helper").put("task", "Do helper work"),
            ),
            ScriptedModel.Step.Answer("Helper answer."),
            ScriptedModel.Step.Answer("Lead answer."),
        )

        runBlocking { runner(model).run(direct.id, "please get help") }

        val assistant = store.messages(direct.id).filter { it.role == "assistant" }
        assertEquals(listOf(lead.id, helper.id, lead.id), assistant.map { it.senderAgentId })
        assertTrue(store.members(direct.id).isEmpty())
    }

    @Test
    fun `group delegation to a non-member is refused and caller can finish`() {
        val a = agents.create("Alpha", "A.", "A job.")
        val b = agents.create("Beta", "B.", "B job.")
        val outsider = agents.create("Outsider", "C.", "C job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Outsider").put("task", "Do outsider work"),
            ),
            ScriptedModel.Step.Answer("I could not delegate to Outsider."),
        )

        runBlocking { runner(model).run(group.id, "@Alpha delegate to Outsider") }

        val toolResult = model.requests[1].messages.last()
        assertTrue(toolResult.content.contains("not a member"))
        val stored = store.messages(group.id)
        assertEquals(listOf(a.id), stored.filter { it.role == "assistant" }.map { it.senderAgentId })
        assertTrue(stored.none { it.content.contains("Outsider:") })
    }

    @Test
    fun `repeated identical delegation is refused with a tool error`() {
        val lead = agents.create("Lead", "Lead.", "Lead job.")
        val helper = agents.create("Helper", "Helper.", "Helper job.")
        val thread = store.createMainThread(lead.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "Helper").put("task", "same")),
            ScriptedModel.Step.Answer("Helper once."),
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "Helper").put("task", "same")),
            ScriptedModel.Step.Answer("Finished."),
        )

        runBlocking { runner(model).run(thread.id, "go") }

        val secondToolResult = model.requests[3].messages.last()
        assertTrue(secondToolResult.content.contains("already delegated"))
        assertEquals(
            1,
            store.messages(thread.id).count { it.senderAgentId == helper.id },
        )
    }

    @Test
    fun `depth limit returns tool error at fourth delegation level`() {
        val a = agents.create("A", "A.", "A job.")
        val b = agents.create("B", "B.", "B job.")
        val c = agents.create("C", "C.", "C job.")
        val d = agents.create("D", "D.", "D job.")
        val e = agents.create("E", "E.", "E job.")
        val thread = store.createMainThread(a.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "B").put("task", "b")),
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "C").put("task", "c")),
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "D").put("task", "d")),
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "E").put("task", "e")),
            ScriptedModel.Step.Answer("D finished."),
            ScriptedModel.Step.Answer("C finished."),
            ScriptedModel.Step.Answer("B finished."),
            ScriptedModel.Step.Answer("A finished."),
        )

        val result = runBlocking { runner(model).run(thread.id, "deep") }

        assertFalse(result.stoppedAtLimit)
        val dToolRequest = model.requests[4]
        val lastTool = dToolRequest.messages.last()
        assertEquals("tool", lastTool.role)
        assertTrue(lastTool.content.contains("depth limit"))
        assertTrue(store.messages(thread.id).none { it.senderAgentId == e.id })
        assertEquals("A finished.", result.answers.single().content)
    }

    @Test
    fun `delegated messages are emitted and saved with their sender`() = runBlocking {
        val lead = agents.create("Lead", "Lead.", "Lead job.")
        val helper = agents.create("Helper", "Helper.", "Helper job.")
        val thread = store.createMainThread(lead.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Helper").put("task", "Do helper work"),
            ),
            ScriptedModel.Step.Answer("Helper answer."),
            ScriptedModel.Step.Answer("Lead answer."),
        )
        val sent = mutableListOf<Pair<Long, String>>()

        runner(model).run(thread.id, "go") { event ->
            if (event is LoopEvent.MessageSent) sent += event.senderAgentId to event.content
        }

        assertEquals(listOf(helper.id to "Helper answer.", lead.id to "Lead answer."), sent)
        assertTrue(store.messages(thread.id).any { it.senderAgentId == helper.id && it.content == "Helper answer." })
    }

    @Test
    fun `separate runners serialize runs on the same thread`() = runBlocking {
        val agent = agents.create("A", "A.", "A job.")
        val thread = store.createMainThread(agent.id)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val blocking = object : ChatModel {
            override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
                firstStarted.complete(Unit)
                releaseFirst.await()
                return ChatResult("first", emptyList())
            }
        }
        val secondModel = ScriptedModel(ScriptedModel.Step.Answer("second"))
        val firstJob = launch(Dispatchers.IO) {
            TurnChainRunner(
                store = store,
                agents = agents,
                client = blocking,
                defaultModel = { "model-a" },
                clock = clock,
                zone = ZoneOffset.UTC,
            ).run(thread.id, "one")
        }
        firstStarted.await()
        val secondReady = CompletableDeferred<Unit>()
        val secondJob = launch(Dispatchers.IO) {
            secondReady.complete(Unit)
            TurnChainRunner(
                store = store,
                agents = agents,
                client = secondModel,
                defaultModel = { "model-a" },
                clock = clock,
                zone = ZoneOffset.UTC,
            ).run(thread.id, "two")
        }
        secondReady.await()
        delay(150)
        assertTrue(secondModel.requests.isEmpty())

        releaseFirst.complete(Unit)
        firstJob.join()
        secondJob.join()

        assertEquals(1, secondModel.requests.size)
        assertEquals(
            listOf("one", "two"),
            store.messages(thread.id).filter { it.role == "user" }.map { it.content },
        )
    }

    @Test
    fun `group thread marks the run as a group for tools`() = runBlocking {
        val a = agents.create("Alpha", "A.", "A job.")
        val b = agents.create("Beta", "B.", "B job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val flags = mutableListOf<Boolean>()
        val probe = object : Tool {
            override val name = "probe"
            override fun schema(): JSONObject = JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("parameters", JSONObject().put("type", "object")))
            override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
                flags += ctx.info.isGroupThread
                return ToolResult(true, JSONObject())
            }
        }
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("probe", JSONObject()),
            ScriptedModel.Step.Answer("ok"),
        )

        TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            toolFactory = { _, _, _ -> listOf(probe) },
            clock = clock,
            zone = ZoneOffset.UTC,
        ).run(group.id, "@Alpha check")

        assertEquals(listOf(true), flags)
    }

    @Test
    fun `old history images become placeholders while current turn keeps image parts`() {
        val alpha = agents.create("Alpha", "Helps.", "Job.")
        val thread = store.createMainThread(alpha.id)
        val app = RuntimeEnvironment.getApplication()
        val oldFile = java.io.File(app.cacheDir, "old-${System.nanoTime()}.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val newFile = java.io.File(app.cacheDir, "new-${System.nanoTime()}.jpg").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        try {
            store.saveMessage(thread.id, "user", "old photo", oldFile.absolutePath, "image/jpeg")
            store.saveAgentMessage(thread.id, alpha.id, "assistant", "old answer")
            val model = ScriptedModel(ScriptedModel.Step.Answer("new answer"))

            runBlocking {
                runner(model).run(
                    thread.id,
                    "new photo",
                    attachmentPath = newFile.absolutePath,
                    attachmentMime = "image/jpeg",
                )
            }

            val request = model.requests.single()
            val history = request.messages.drop(1).dropLast(1)
            assertTrue(
                history.any {
                    it.role == "user" && it.content == "old photo\n[image]" && it.images.isEmpty()
                },
            )
            val turn = request.messages.last()
            assertEquals("new photo", turn.content)
            assertEquals(
                listOf(ai.strawberry.ui.common.ImageStore.base64(newFile.absolutePath)),
                turn.images,
            )
            val stored = store.messages(thread.id)
            assertEquals(4, stored.size)
            assertEquals(oldFile.absolutePath, stored[0].attachmentPath)
            assertEquals(newFile.absolutePath, stored[2].attachmentPath)
        } finally {
            oldFile.delete()
            newFile.delete()
        }
    }

    @Test
    fun `send_message saves each bubble separately and preserves line breaks`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.")
        val thread = store.createMainThread(agent.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "on it."),
                id = "msg_1",
            ),
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "TM271: 30 of 50,\nTM470: 49 of 50"),
                id = "msg_2",
            ),
            ScriptedModel.Step.Stop,
        )
        val events = mutableListOf<Pair<Long, String>>()

        val result = runner(model).run(thread.id, "check my grades") { event ->
            if (event is LoopEvent.MessageSent) {
                events += event.senderAgentId to event.content
            }
        }

        assertEquals(
            listOf(agent.id to "on it.", agent.id to "TM271: 30 of 50,\nTM470: 49 of 50"),
            events,
        )
        val stored = store.messages(thread.id)
        assertEquals(listOf("user", "assistant", "assistant"), stored.map { it.role })
        assertEquals(listOf("on it.", "TM271: 30 of 50,\nTM470: 49 of 50"), stored.drop(1).map { it.content })
        assertTrue(stored.drop(1).all { it.senderAgentId == agent.id })
        assertEquals(
            listOf("on it.", "TM271: 30 of 50,\nTM470: 49 of 50"),
            result.messages.map { it.content },
        )
        assertEquals("on it.\n\nTM271: 30 of 50,\nTM470: 49 of 50", result.answers.single().content)
    }

    @Test
    fun `plain final assistant text is forwarded through send_message`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.")
        val thread = store.createMainThread(agent.id)
        val model = ScriptedModel(ScriptedModel.Step.Answer("plain answer"))
        val sent = mutableListOf<Pair<Long, String>>()
        val deltas = mutableListOf<String>()
        val result = runner(model).run(thread.id, "hi") { event ->
            when (event) {
                is LoopEvent.MessageSent -> sent += event.senderAgentId to event.content
                is LoopEvent.AnswerDelta -> deltas += event.text
                else -> Unit
            }
        }

        assertEquals(listOf("plain answer"), deltas)
        assertEquals(listOf(agent.id to "plain answer"), sent)
        assertEquals(listOf("plain answer"), result.messages.map { it.content })
        assertEquals("plain answer", result.answers.single().content)
        val stored = store.messages(thread.id)
        assertEquals(listOf("user", "assistant"), stored.map { it.role })
        assertEquals("plain answer", stored[1].content)
    }

    @Test
    fun `plain delegated final text is forwarded through send_message`() = runBlocking {
        val lead = agents.create("Lead", "Coordinates work.", "Delegate to Calendar.")
        val calendar = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.createMainThread(lead.id)
        val plain = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult = when {
                req.messages.last().role == "tool" -> ChatResult("Calendar says exams are Friday.", emptyList())
                req.messages.first().content.contains("You are Calendar") ->
                    ChatResult("Exams are Friday.", emptyList())
                else -> ChatResult(
                    "",
                    listOf(
                        ai.strawberry.net.PendingToolCall(
                            0,
                            "call_delegate",
                            "delegate",
                            JSONObject().put("agent", "Calendar").put("task", "Check exam dates").toString(),
                        ),
                    ),
                )
            }
        }

        val result = TurnChainRunner(
            store = store,
            agents = agents,
            client = plain,
            defaultModel = { "model-a" },
            clock = clock,
            zone = ZoneOffset.UTC,
        ).run(thread.id, "when are exams?")

        assertEquals("Calendar says exams are Friday.", result.answers.single().content)
        val assistant = store.messages(thread.id).filter { it.role == "assistant" }
        assertEquals(
            listOf(
                lead.id to "@Calendar Check exam dates",
                calendar.id to "Exams are Friday.",
                lead.id to "Calendar says exams are Friday.",
            ),
            assistant.map { it.senderAgentId to it.content },
        )
    }

    @Test
    fun `send_message schema stays in the request under a tight context window`() = runBlocking {
        ModelCatalog.update(listOf(ModelInfo("tiny", "Tiny", 1_000, vision = false)))
        try {
            val agent = agents.create("Alpha", "Helps.", "Job.")
            val thread = store.createMainThread(agent.id)
            val optional = (1..8).map { index ->
                object : Tool {
                    override val name = "optional_$index"
                    override fun schema(): JSONObject = JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", name)
                                .put("description", "x".repeat(200))
                                .put("parameters", JSONObject().put("type", "object")),
                        )
                    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult =
                        ToolResult(true, JSONObject())
                }
            }
            val model = ScriptedModel(ScriptedModel.Step.Answer("ok"))

            TurnChainRunner(
                store = store,
                agents = agents,
                client = model,
                defaultModel = { "tiny" },
                toolFactory = { _, _, _ -> optional },
                clock = clock,
                zone = ZoneOffset.UTC,
            ).run(thread.id, "hi")

            val tools = model.requests.single().tools
            val names = (0 until tools.length())
                .map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
            assertEquals("send_message", names.first())
            assertTrue(names.any { it.startsWith("optional_") })
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `group mentions let each agent send multiple attributed messages`() = runBlocking {
        val alpha = agents.create("Alpha", "First.", "First job.")
        val beta = agents.create("Beta", "Second.", "Second job.")
        val group = store.createGroupThread(listOf(alpha.id, beta.id), "Team")
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("send_message", JSONObject().put("text", "beta one"), id = "m1"),
            ScriptedModel.Step.Tool("send_message", JSONObject().put("text", "beta two"), id = "m2"),
            ScriptedModel.Step.Stop,
            ScriptedModel.Step.Tool("send_message", JSONObject().put("text", "alpha one"), id = "m3"),
            ScriptedModel.Step.Stop,
        )

        val result = runner(model).run(group.id, "@Beta go first then @Alpha")

        val assistant = store.messages(group.id).filter { it.role == "assistant" }
        assertEquals(listOf(beta.id, beta.id, alpha.id), assistant.map { it.senderAgentId })
        assertEquals(listOf("beta one", "beta two", "alpha one"), assistant.map { it.content })
        assertEquals(listOf("beta one", "beta two", "alpha one"), result.messages.map { it.content })
    }

    @Test
    fun `turn limit stops whole chain with a quiet notice`() {
        val a = agents.create("A", "A.", "A job.")
        val b = agents.create("B", "B.", "B job.")
        val c = agents.create("C", "C.", "C job.")
        val thread = store.createMainThread(a.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "B").put("task", "b")),
            ScriptedModel.Step.Tool("delegate", JSONObject().put("agent", "C").put("task", "c")),
        )

        val result = runBlocking {
            runner(model, limits = TurnChainLimits(maxAgentTurns = 2)).run(thread.id, "go")
        }

        assertTrue(result.stoppedAtLimit)
        assertTrue(result.answers.isEmpty())
        val stored = store.messages(thread.id)
        assertEquals("system", stored.last().role)
        assertTrue(stored.last().content.contains("limit"))
        assertTrue(stored.none { it.senderAgentId == c.id })
    }
}
