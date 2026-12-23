package ai.strawberry.agent

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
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
class ThreadCompactorTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        ModelCatalog.update(
            listOf(
                ModelInfo("small", "Small", 2_000, vision = false),
                ModelInfo("big", "Big", 128_000, vision = false),
            ),
        )
        agents = AgentStore(app)
        store = ChatStore(app)
    }

    @After
    fun tearDown() {
        ModelCatalog.clear()
    }

    private fun saveLongConversation(threadId: Long, agentId: Long, count: Int, prefix: String) {
        repeat(count) { index ->
            val n = index + 1
            val isUser = index % 2 == 0
            val content = "$prefix-$n " + "x".repeat(500)
            if (isUser) {
                store.saveMessage(threadId, "user", content)
            } else {
                store.saveAgentMessage(threadId, agentId, "assistant", content)
            }
        }
    }

    @Test
    fun `compacts oldest chunk incrementally and keeps raw messages and recent tail`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.", modelId = "small")
        val thread = store.createMainThread(agent.id)
        saveLongConversation(thread.id, agent.id, 8, "old")
        val model = ScriptedModel(ScriptedModel.Step.Answer("Compact summary one"))
        val compactor = ThreadCompactor(store, agents, model) { "small" }

        assertTrue(compactor.compactIfNeeded(thread.id))

        val request = model.requests.single()
        assertEquals("small", request.model)
        assertEquals(0, request.tools.length())
        assertTrue(request.messages.first().content.contains("rolling summary"))
        val summaryPrompt = request.messages.last().content
        assertTrue(summaryPrompt.contains("Previous summary:\n(none)"))
        assertTrue(summaryPrompt.contains("old-1"))
        assertTrue(summaryPrompt.contains("User: old-1"))
        assertFalse(summaryPrompt.contains("old-8"))

        val updated = store.thread(thread.id)!!
        assertEquals("Compact summary one", updated.summary)
        val watermark = updated.summaryThroughMessageId
        assertNotNull(watermark)
        val rows = store.messageRows(thread.id)
        assertEquals(8, rows.size)
        val tail = rows.filter { it.id > watermark!! }
        assertTrue(tail.isNotEmpty() && tail.size < rows.size)
        assertTrue(tail.last().message.content.contains("old-8"))

        // A second incremental pass includes the old summary and advances the watermark.
        saveLongConversation(thread.id, agent.id, 6, "new")
        val secondModel = ScriptedModel(ScriptedModel.Step.Answer("Compact summary two"))
        val second = ThreadCompactor(store, agents, secondModel) { "small" }
        assertTrue(second.compactIfNeeded(thread.id))
        val secondPrompt = secondModel.requests.single().messages.last().content
        assertTrue(secondPrompt.contains("Previous summary:\nCompact summary one"))
        val twice = store.thread(thread.id)!!
        assertEquals("Compact summary two", twice.summary)
        assertTrue(twice.summaryThroughMessageId!! > watermark!!)
        assertEquals(14, store.messageRows(thread.id).size)
    }

    @Test
    fun `summarizer failure keeps old summary and watermark and retries lazily`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.", modelId = "small")
        val thread = store.createMainThread(agent.id)
        saveLongConversation(thread.id, agent.id, 8, "first")
        assertTrue(
            ThreadCompactor(
                store,
                agents,
                ScriptedModel(ScriptedModel.Step.Answer("Stable summary")),
            ) { "small" }.compactIfNeeded(thread.id),
        )
        val watermark = store.thread(thread.id)!!.summaryThroughMessageId

        saveLongConversation(thread.id, agent.id, 6, "second")
        val failing = ScriptedModel(ScriptedModel.Step.Fail(RuntimeException("offline")))
        assertFalse(ThreadCompactor(store, agents, failing) { "small" }.compactIfNeeded(thread.id))

        assertEquals("Stable summary", store.thread(thread.id)!!.summary)
        assertEquals(watermark, store.thread(thread.id)!!.summaryThroughMessageId)

        val retry = ScriptedModel(ScriptedModel.Step.Answer("Retried summary"))
        assertTrue(ThreadCompactor(store, agents, retry) { "small" }.compactIfNeeded(thread.id))
        assertEquals("Retried summary", store.thread(thread.id)!!.summary)
        assertTrue(retry.requests.single().messages.last().content.contains("Stable summary"))
    }

    @Test
    fun `long thread catches up through multiple summarizer chunks and keeps the recent tail`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.", modelId = "small")
        val thread = store.createMainThread(agent.id)
        saveLongConversation(thread.id, agent.id, 24, "old")
        val steps = (1..12).map { ScriptedModel.Step.Answer("Catch-up summary $it") }.toTypedArray()
        val model = ScriptedModel(*steps)
        val compactor = ThreadCompactor(store, agents, model) { "small" }

        assertTrue(compactor.compactIfNeeded(thread.id))

        assertTrue("expected multiple summarizer passes", model.requests.size > 1)
        assertFalse(compactor.needsCompaction(thread.id))
        assertTrue(
            model.requests[1].messages.last().content
                .contains("Previous summary:\nCatch-up summary 1"),
        )
        val updated = store.thread(thread.id)!!
        assertNotNull(updated.summaryThroughMessageId)
        assertEquals("Catch-up summary ${model.requests.size}", updated.summary)
        val rows = store.messageRows(thread.id)
        assertEquals(24, rows.size)
        val watermark = updated.summaryThroughMessageId!!
        val tail = rows.filter { it.id > watermark }
        assertTrue(tail.isNotEmpty())
        assertTrue(tail.last().message.content.contains("old-24"))
        val names = agents.list().associate { it.id to it.name }
        val usable = ContextBudget.usableWindow(ModelCatalog.contextWindow("small"))
        val tailTokens = tail.sumOf { row ->
            val rendered = TranscriptRenderer.toChatMessage(-1L, names, row.message)!!
            ContextBudget.estimateMessageTokens(rendered)
        }
        assertTrue(tailTokens <= ContextBudget.compactionThreshold(usable))

        // The assembler sees the catch-up summary and the entire remaining tail, with no gap.
        val assembled = ContextAssembler().assemble(
            agentId = agent.id,
            speakerNames = names,
            baseSystemPrompt = "base",
            toolSchemas = JSONArray(),
            contextWindow = 2_000,
            summary = updated.summary,
            summaryThroughMessageId = watermark,
            historyMessages = rows,
            turnText = "next",
            turnImages = emptyList(),
        )
        assertTrue(assembled.estimatedInputTokens <= usable)
        assertEquals(tail.size, assembled.history.size)
        assertTrue(assembled.history.last().content.contains("old-24"))
    }

    @Test
    fun `group compaction uses smallest member context window and handles new smaller member`() = runBlocking {
        val big = agents.create("Big", "Big model.", "Job.", modelId = "big")
        val small = agents.create("Small", "Small model.", "Job.", modelId = "small")
        val group = store.createGroupThread(listOf(big.id), title = "Team")
        saveLongConversation(group.id, big.id, 8, "group")
        val model = ScriptedModel(ScriptedModel.Step.Answer("Group summary"))
        val compactor = ThreadCompactor(store, agents, model) { "big" }

        assertFalse(compactor.needsCompaction(group.id))
        store.addMember(group.id, small.id)
        assertTrue(compactor.needsCompaction(group.id))
        assertTrue(compactor.compactIfNeeded(group.id))
        assertEquals("big", model.requests.single().model)
        assertEquals("Group summary", store.thread(group.id)!!.summary)

        val directBig = store.createMainThread(big.id)
        saveLongConversation(directBig.id, big.id, 8, "direct")
        assertFalse(compactor.needsCompaction(directBig.id))
    }

    @Test
    fun `edit or delete before watermark invalidates summary and lazy pass recomputes from remaining`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.", modelId = "small")
        val thread = store.createMainThread(agent.id)
        saveLongConversation(thread.id, agent.id, 8, "old")
        assertTrue(
            ThreadCompactor(
                store,
                agents,
                ScriptedModel(ScriptedModel.Step.Answer("Original summary")),
            ) { "small" }.compactIfNeeded(thread.id),
        )
        val oldestId = store.messageRows(thread.id).first().id
        assertTrue(oldestId <= store.thread(thread.id)!!.summaryThroughMessageId!!)

        store.deleteMessage(oldestId)
        assertNull(store.thread(thread.id)!!.summary)
        assertNull(store.thread(thread.id)!!.summaryThroughMessageId)

        val model = ScriptedModel(ScriptedModel.Step.Answer("Recomputed summary"))
        assertTrue(ThreadCompactor(store, agents, model) { "small" }.compactIfNeeded(thread.id))
        val prompt = model.requests.single().messages.last().content
        assertTrue(prompt.contains("Previous summary:\n(none)"))
        assertFalse(prompt.contains("old-1 "))
        assertEquals("Recomputed summary", store.thread(thread.id)!!.summary)
    }

    @Test
    fun `turn chain compacts lazily before a run and injects the summary`() = runBlocking {
        val big = agents.create("Big", "Big model.", "Job.", modelId = "big")
        val small = agents.create("Small", "Small model.", "Job.", modelId = "small")
        val group = store.createGroupThread(listOf(big.id, small.id), title = "Team")
        saveLongConversation(group.id, big.id, 8, "old")
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Lazy summary"),
            ScriptedModel.Step.Answer("Agent reply"),
        )
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "small" },
            clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC),
            zone = ZoneOffset.UTC,
        )

        val result = runner.run(group.id, "@Big hello")

        assertEquals("Agent reply", result.answers.single().content)
        assertEquals(2, model.requests.size)
        assertTrue(model.requests[0].messages.first().content.contains("rolling summary"))
        val agentSystem = model.requests[1].messages.first().content
        assertTrue(agentSystem.contains("Earlier conversation summary:\nLazy summary"))
        assertEquals("Lazy summary", store.thread(group.id)!!.summary)
    }

    @Test
    fun `turn chain compacts asynchronously off the critical path after a turn`() = runBlocking {
        val agent = agents.create("Alpha", "Helps.", "Job.", modelId = "small")
        val thread = store.createMainThread(agent.id)
        // Just under the compaction threshold before this turn.
        saveLongConversation(thread.id, agent.id, 5, "warm")
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("done " + "y".repeat(200)),
            ScriptedModel.Step.Answer("Async summary"),
        )
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "small" },
            clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC),
            zone = ZoneOffset.UTC,
            compactionScope = scope,
        )

        runner.run(thread.id, "go")

        assertEquals("Async summary", store.thread(thread.id)!!.summary)
        assertEquals(2, model.requests.size)
        assertTrue(model.requests[1].messages.first().content.contains("rolling summary"))
    }
}
