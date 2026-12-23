package ai.strawberry.agent

import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecallToolsTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        ModelCatalog.clear()
        agents = AgentStore(app)
        store = ChatStore(app)
    }

    @After
    fun tearDown() {
        ModelCatalog.clear()
    }

    private fun context(agentId: Long, threadId: Long = 0L): RunContext =
        RunContext(PageCache(), {}, RunInfo(agentId = agentId, threadId = threadId))

    private fun setUpdated(threadId: Long, timestamp: Long) {
        store.writableDatabase.execSQL(
            "UPDATE threads SET updated_at = ? WHERE id = ?",
            arrayOf(timestamp, threadId),
        )
    }

    @Test
    fun `search history only covers owned and member threads and clips snippets`() = runBlocking {
        val alpha = agents.create("Alpha", "Alpha.", "Alpha job.")
        val beta = agents.create("Beta", "Beta.", "Beta job.")
        val alphaMain = store.mainThread(alpha.id).id
        val alphaExtra = store.newThread(alpha.id).id
        val betaMain = store.mainThread(beta.id).id
        val group = store.createGroupThread(listOf(alpha.id, beta.id), "Study Group").id

        store.saveMessage(alphaMain, "user", "photosynthesis quiz question")
        store.saveAgentMessage(alphaMain, alpha.id, "assistant", "quiz on photosynthesis")
        store.saveMessage(alphaExtra, "user", "quiz schedule")
        store.saveMessage(betaMain, "user", "secret beta quiz")
        store.saveMessage(group, "user", "group quiz notes")
        store.saveAgentMessage(group, beta.id, "assistant", "quiz answers")
        setUpdated(alphaExtra, 5_000)
        setUpdated(alphaMain, 4_000)
        setUpdated(group, 3_000)
        setUpdated(betaMain, 2_000)

        val result = SearchHistoryTool(store).execute(
            JSONObject().put("query", "quiz"),
            context(alpha.id),
        )

        assertTrue(result.ok)
        val results = result.json.getJSONArray("results")
        assertTrue(results.length() in 1..5)
        val ids = (0 until results.length()).map { results.getJSONObject(it).getLong("thread_id") }
        assertTrue(ids.contains(alphaMain))
        assertTrue(ids.contains(alphaExtra))
        assertTrue(ids.contains(group))
        assertFalse(ids.contains(betaMain))
        for (i in 0 until results.length()) {
            val item = results.getJSONObject(i)
            assertTrue(item.getString("title").isNotBlank())
            assertTrue(item.getString("date").isNotBlank())
            assertTrue(item.getString("snippet").length <= 180)
            assertTrue(item.getString("source") == "message" || item.getString("source") == "summary")
        }
        assertEquals(alphaExtra, results.getJSONObject(0).getLong("thread_id"))
    }

    @Test
    fun `search history includes summaries and falls back to LIKE when FTS is unavailable`() = runBlocking {
        val alpha = agents.create("Alpha", "Alpha.", "Alpha job.")
        val thread = store.newThread(alpha.id).id
        store.saveMessage(thread, "user", "schedule for the week")
        val row = store.messageRows(thread).single()
        assertTrue(
            store.commitSummary(
                thread,
                null,
                row.id,
                1,
                "Revision notes about the upcoming quiz and lab report.",
            ),
        )

        val ftsCount = store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM recall_fts",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        assertTrue(ftsCount >= 2)
        val directMatch = store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM recall_fts WHERE body MATCH ?",
            arrayOf("\"revision\""),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        assertEquals(1, directMatch)

        val summaryHit = SearchHistoryTool(store).execute(
            JSONObject().put("query", "revision"),
            context(alpha.id),
        )
        assertTrue(summaryHit.ok)
        val results = summaryHit.json.getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals("summary", results.getJSONObject(0).getString("source"))
        assertEquals(thread, results.getJSONObject(0).getLong("thread_id"))

        val fallbackThread = store.newThread(alpha.id).id
        store.saveMessage(fallbackThread, "user", "fallback keyword unicorn")
        store.writableDatabase.execSQL("DROP TABLE IF EXISTS recall_fts")
        val fallback = SearchHistoryTool(store).execute(
            JSONObject().put("query", "unicorn"),
            context(alpha.id),
        )
        assertTrue(fallback.ok)
        val fallbackResults = fallback.json.getJSONArray("results")
        assertEquals(1, fallbackResults.length())
        assertEquals(fallbackThread, fallbackResults.getJSONObject(0).getLong("thread_id"))
        assertTrue(fallbackResults.getJSONObject(0).getString("snippet").contains("unicorn"))
    }

    @Test
    fun `list threads is scoped newest first with bounded summary snippets`() = runBlocking {
        val alpha = agents.create("Alpha", "Alpha.", "Alpha job.")
        val beta = agents.create("Beta", "Beta.", "Beta job.")
        val alphaMain = store.mainThread(alpha.id).id
        val alphaExtra = store.newThread(alpha.id).id
        val betaMain = store.mainThread(beta.id).id
        val group = store.createGroupThread(listOf(alpha.id, beta.id), "Team").id

        store.saveMessage(alphaMain, "user", "main question")
        val row = store.messageRows(alphaMain).single()
        val longSummary = "Important summary. " + "detail ".repeat(100)
        assertTrue(store.commitSummary(alphaMain, null, row.id, 1, longSummary))
        store.saveMessage(alphaExtra, "user", "extra preview text")
        store.saveMessage(group, "user", "group preview text")
        store.saveMessage(betaMain, "user", "beta private")
        setUpdated(alphaMain, 1_000)
        setUpdated(alphaExtra, 4_000)
        setUpdated(group, 2_000)
        setUpdated(betaMain, 5_000)

        val result = ListThreadsTool(store, agents).execute(JSONObject(), context(alpha.id))

        assertTrue(result.ok)
        val threads = result.json.getJSONArray("threads")
        assertEquals(3, threads.length())
        assertEquals(alphaExtra, threads.getJSONObject(0).getLong("thread_id"))
        assertEquals(group, threads.getJSONObject(1).getLong("thread_id"))
        assertEquals(alphaMain, threads.getJSONObject(2).getLong("thread_id"))
        val allIds = (0 until threads.length()).map { threads.getJSONObject(it).getLong("thread_id") }
        assertFalse(allIds.contains(betaMain))
        val summarySnippet = threads.getJSONObject(2).getString("summary_snippet")
        assertTrue(summarySnippet.startsWith("Important summary."))
        assertTrue(summarySnippet.length <= 200)
        val extraSnippet = threads.getJSONObject(0).getString("summary_snippet")
        assertTrue(extraSnippet.contains("extra preview text"))
        assertTrue(threads.getJSONObject(2).getString("kind") == "direct")
        assertTrue(threads.getJSONObject(1).getString("kind") == "group")
        assertTrue(threads.getJSONObject(0).getString("date").isNotBlank())
    }

    @Test
    fun `open thread returns summary capped recent messages images as placeholders and enforces membership`() = runBlocking {
        val alpha = agents.create("Alpha", "Alpha.", "Alpha job.")
        val beta = agents.create("Beta", "Beta.", "Beta job.")
        val thread = store.mainThread(alpha.id).id
        repeat(20) { index ->
            val content = "message-$index " + "z".repeat(1_000)
            if (index % 2 == 0) {
                store.saveMessage(thread, "user", content)
            } else {
                store.saveAgentMessage(thread, alpha.id, "assistant", content)
            }
        }
        val rows = store.messageRows(thread)
        assertTrue(store.commitSummary(thread, null, rows[9].id, 10, "Thread summary about the quiz"))
        store.saveMessage(thread, "user", "photo note", "/tmp/photo.jpg", "image/jpeg")

        val result = OpenThreadTool(store, agents).execute(
            JSONObject().put("thread_id", thread),
            context(alpha.id),
        )

        assertTrue(result.ok)
        assertEquals(thread, result.json.getLong("thread_id"))
        assertEquals("Thread summary about the quiz", result.json.getString("summary"))
        val messages = result.json.getJSONArray("messages")
        assertTrue(messages.length() in 1 until 21)
        assertTrue(result.json.getBoolean("truncated"))
        val last = messages.getJSONObject(messages.length() - 1)
        assertTrue(last.getString("content").contains("photo note"))
        assertTrue(last.getString("content").contains("[image]"))
        assertEquals("User", last.getString("speaker"))
        val first = messages.getJSONObject(0)
        assertTrue(first.getString("content").length <= 1_400)
        assertFalse(first.getString("content").contains("message-0 "))

        val denied = OpenThreadTool(store, agents).execute(
            JSONObject().put("thread_id", thread),
            context(beta.id),
        )
        assertFalse(denied.ok)
        assertTrue(denied.json.getString("error").contains("not accessible"))

        val group = store.createGroupThread(listOf(alpha.id, beta.id), "Team").id
        store.saveMessage(group, "user", "group hello")
        val allowed = OpenThreadTool(store, agents).execute(
            JSONObject().put("thread_id", group),
            context(beta.id),
        )
        assertTrue(allowed.ok)
        store.removeMember(group, beta.id)
        val revoked = OpenThreadTool(store, agents).execute(
            JSONObject().put("thread_id", group),
            context(beta.id),
        )
        assertFalse(revoked.ok)
        assertTrue(
            SearchHistoryTool(store).execute(
                JSONObject().put("query", "hello"),
                context(beta.id),
            ).json.getJSONArray("results").length() == 0,
        )
    }

    @Test
    fun `agent in a new thread recalls opens an older thread and answers from it`() = runBlocking {
        val alpha = agents.create("Alpha", "Studies quizzes.", "Track quiz topics.")
        val oldThread = store.newThread(alpha.id).id
        store.saveMessage(oldThread, "user", "The quiz covers photosynthesis and cellular respiration.")
        store.saveAgentMessage(oldThread, alpha.id, "assistant", "It covers photosynthesis and respiration.")
        val newThread = store.newThread(alpha.id).id
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "search_history",
                JSONObject().put("query", "quiz"),
                id = "call_1",
            ),
            ScriptedModel.Step.Tool(
                "open_thread",
                JSONObject().put("thread_id", oldThread),
                id = "call_2",
            ),
            ScriptedModel.Step.Answer("The quiz covers photosynthesis and cellular respiration."),
        )
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC),
            zone = ZoneOffset.UTC,
        )

        val result = runner.run(newThread, "what was that quiz about?")

        assertEquals(
            "The quiz covers photosynthesis and cellular respiration.",
            result.answers.single().content,
        )
        assertEquals(3, model.requests.size)
        val firstSystem = model.requests[0].messages.first().content
        assertTrue(firstSystem.contains("History recall"))
        assertTrue(firstSystem.contains("search_history"))
        val toolNames = (0 until model.requests[0].tools.length())
            .map { model.requests[0].tools.getJSONObject(it).getJSONObject("function").getString("name") }
        assertTrue(toolNames.containsAll(listOf("search_history", "list_threads", "open_thread")))
        val searchResult = JSONObject(model.requests[1].messages.last().content)
        assertTrue(searchResult.getJSONArray("results").length() > 0)
        val openResult = JSONObject(model.requests[2].messages.last().content)
        assertEquals(oldThread, openResult.getLong("thread_id"))
        val openedContent = openResult.getJSONArray("messages").toString()
        assertTrue(openedContent.contains("photosynthesis"))
        val newMessages = store.messages(newThread)
        assertEquals(listOf("user", "assistant"), newMessages.map { it.role })
        assertEquals(2, store.messages(oldThread).size)
        assertEquals(
            "The quiz covers photosynthesis and cellular respiration.",
            store.messages(oldThread)[0].content,
        )
    }
}
