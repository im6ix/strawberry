package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.PendingToolCall
import ai.strawberry.store.StoredMessage
import ai.strawberry.store.StoredThreadMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContextAssemblerTest {

    private val toolSchemas = JSONArray().put(
        JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", "search_history")),
    )

    @Test
    fun `estimator applies safety margin and reserves output and tool space`() {
        assertEquals(1_150, ContextBudget.estimateTextTokens("x".repeat(4_000)))
        assertEquals(72_000, ContextBudget.usableWindow(100_000))
        assertEquals(
            1_000 + 1_150 + 4,
            ContextBudget.estimateMessageTokens(
                ChatMessage("user", "x".repeat(4_000), images = listOf("AAAA")),
            ),
        )
        assertEquals(
            "abcdefghi…",
            ContextBudget.clipChars("abcdefghijklmno", 10),
        )
    }

    @Test
    fun `estimator counts tool call arguments and ids`() {
        val plain = ChatMessage("assistant", "")
        val withArgs = ChatMessage(
            "assistant",
            "",
            toolCalls = listOf(PendingToolCall(0, "call_1", "visit", "x".repeat(4_000))),
        )

        assertTrue(
            ContextBudget.estimateMessageTokens(withArgs) -
                ContextBudget.estimateMessageTokens(plain) >= 1_150,
        )
    }

    @Test
    fun `fills verbatim tail newest first while staying inside the usable window`() {
        val rows = (1L..12L).map { id ->
            StoredThreadMessage(
                id = id,
                message = StoredMessage(
                    role = if (id % 2L == 0L) "assistant" else "user",
                    content = "m$id " + "x".repeat(400),
                    senderAgentId = if (id % 2L == 0L) 1L else null,
                ),
            )
        }

        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = mapOf(1L to "Alpha"),
            baseSystemPrompt = "system prompt",
            toolSchemas = toolSchemas,
            contextWindow = 1_000,
            summary = null,
            summaryThroughMessageId = null,
            historyMessages = rows,
            turnText = "current",
            turnImages = emptyList(),
        )

        assertTrue(assembled.estimatedInputTokens <= ContextBudget.usableWindow(1_000))
        assertTrue(assembled.history.isNotEmpty())
        assertTrue(assembled.history.size < rows.size)
        assertTrue(assembled.droppedHistoryMessages > 0)
        assertTrue(assembled.history.last().content.startsWith("m12 "))
        assertTrue(assembled.history.first().content.startsWith("m${13 - assembled.history.size} "))
        assertEquals("current", assembled.turn.content)
        assertEquals("system prompt", assembled.systemPrompt)
    }

    @Test
    fun `valid summary is included and summarized messages are excluded from tail`() {
        val rows = (1L..4L).map { id ->
            StoredThreadMessage(
                id = id,
                message = StoredMessage("user", when (id) {
                    1L -> "one"
                    2L -> "two"
                    3L -> "three"
                    else -> "four"
                }),
            )
        }

        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 128_000,
            summary = "Earlier decisions about the quiz",
            summaryThroughMessageId = 2L,
            historyMessages = rows,
            turnText = "what next?",
            turnImages = emptyList(),
        )

        assertTrue(assembled.systemPrompt.contains("base"))
        assertTrue(assembled.systemPrompt.contains("Earlier decisions about the quiz"))
        assertEquals(listOf("three", "four"), assembled.history.map { it.content })
        assertEquals(0, assembled.droppedHistoryMessages)
    }

    @Test
    fun `stale summary whose watermark is absent is ignored`() {
        val rows = (1L..3L).map { id ->
            StoredThreadMessage(id, StoredMessage("user", "m$id"))
        }
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 128_000,
            summary = "Should not be reused",
            summaryThroughMessageId = 999L,
            historyMessages = rows,
            turnText = "turn",
            turnImages = emptyList(),
        )

        assertFalse(assembled.systemPrompt.contains("Should not be reused"))
        assertEquals(listOf("m1", "m2", "m3"), assembled.history.map { it.content })
    }

    @Test
    fun `multi-agent history is speaker labeled and old images are placeholders`() {
        val rows = listOf(
            StoredThreadMessage(
                1L,
                StoredMessage(
                    role = "user",
                    content = "look at this",
                    attachmentPath = "/tmp/old.jpg",
                    attachmentMime = "image/jpeg",
                ),
            ),
            StoredThreadMessage(2L, StoredMessage("user", "", "/tmp/only.jpg", "image/jpeg")),
            StoredThreadMessage(
                3L,
                StoredMessage("assistant", "my earlier answer", senderAgentId = 1L),
            ),
            StoredThreadMessage(
                4L,
                StoredMessage("assistant", "their earlier answer", senderAgentId = 2L),
            ),
            StoredThreadMessage(5L, StoredMessage("system", "router notice")),
        )

        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = mapOf(1L to "Alpha", 2L to "Beta"),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 128_000,
            summary = null,
            summaryThroughMessageId = null,
            historyMessages = rows,
            turnText = "new turn",
            turnImages = listOf("CURRENT_IMAGE"),
        )

        assertEquals(
            listOf(
                ChatMessage("user", "look at this\n[image]"),
                ChatMessage("user", "[image]"),
                ChatMessage("assistant", "my earlier answer"),
                ChatMessage("user", "Beta: their earlier answer"),
                ChatMessage("user", "System notice: router notice"),
            ),
            assembled.history,
        )
        assertTrue(assembled.history.all { it.images.isEmpty() })
        assertEquals(ChatMessage("user", "new turn", images = listOf("CURRENT_IMAGE")), assembled.turn)
    }

    @Test
    fun `valid summary applies when history input contains only the tail rows`() {
        val rows = listOf(
            StoredThreadMessage(3L, StoredMessage("user", "after one")),
            StoredThreadMessage(4L, StoredMessage("assistant", "after two", senderAgentId = 1L)),
        )
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = mapOf(1L to "Alpha"),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 128_000,
            summary = "Older summarized state",
            summaryThroughMessageId = 2L,
            historyMessages = rows,
            turnText = "next",
            turnImages = emptyList(),
        )

        assertTrue(assembled.systemPrompt.contains("Older summarized state"))
        assertEquals(listOf("after one", "after two"), assembled.history.map { it.content })
    }

    @Test
    fun `oversized system prompt and current turn are clipped to fit the budget`() {
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "system ".repeat(4_000),
            toolSchemas = toolSchemas,
            contextWindow = 1_000,
            summary = null,
            summaryThroughMessageId = null,
            historyMessages = emptyList(),
            turnText = "question ".repeat(4_000),
            turnImages = emptyList(),
        )
        val usable = ContextBudget.usableWindow(1_000)

        assertTrue(assembled.estimatedInputTokens <= usable)
        assertEquals(
            assembled.estimatedInputTokens,
            ContextBudget.estimateMessageTokens(ChatMessage("system", assembled.systemPrompt)) +
                ContextBudget.estimateToolSchemasTokens(assembled.toolSchemas) +
                ContextBudget.estimateMessageTokens(assembled.turn) +
                ContextBudget.estimateMessagesTokens(assembled.history),
        )
        assertTrue(assembled.systemPrompt.contains("[truncated]"))
        assertTrue(assembled.turn.content.contains("[truncated]"))
        assertTrue(assembled.history.isEmpty())
    }

    @Test
    fun `oversized tool schemas are trimmed without overflowing the budget`() {
        val hugeTools = JSONArray()
            .put(toolSchemas.get(0))
            .put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "huge")
                            .put("description", "x".repeat(10_000)),
                    ),
            )
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "base",
            toolSchemas = hugeTools,
            contextWindow = 1_000,
            summary = null,
            summaryThroughMessageId = null,
            historyMessages = emptyList(),
            turnText = "turn",
            turnImages = emptyList(),
        )

        assertTrue(assembled.estimatedInputTokens <= ContextBudget.usableWindow(1_000))
        assertEquals(1, assembled.toolSchemas.length())
        assertTrue(assembled.toolSchemas.toString().contains("search_history"))
    }

    @Test
    fun `oversized summary still leaves room for recent verbatim tail`() {
        val rows = (1L..3L).map { id ->
            StoredThreadMessage(id, StoredMessage("user", "message $id"))
        }
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 1_000,
            summary = "detail ".repeat(1_000),
            summaryThroughMessageId = 1L,
            historyMessages = rows,
            turnText = "turn",
            turnImages = emptyList(),
        )

        assertTrue(assembled.estimatedInputTokens <= ContextBudget.usableWindow(1_000))
        assertTrue(assembled.systemPrompt.contains("Earlier conversation summary:"))
        assertEquals(listOf("message 2", "message 3"), assembled.history.map { it.content })
    }

    @Test
    fun `oversized summary is clipped so the input still fits the budget`() {
        val rows = listOf(StoredThreadMessage(2L, StoredMessage("user", "summarized")))
        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = emptyMap(),
            baseSystemPrompt = "base",
            toolSchemas = toolSchemas,
            contextWindow = 1_000,
            summary = "detail ".repeat(1_000),
            summaryThroughMessageId = 2L,
            historyMessages = rows,
            turnText = "turn",
            turnImages = emptyList(),
        )

        assertTrue(assembled.systemPrompt.contains("Earlier conversation summary:"))
        assertTrue(assembled.systemPrompt.contains("[truncated]"))
        assertTrue(assembled.estimatedInputTokens <= ContextBudget.usableWindow(1_000))
    }
}
