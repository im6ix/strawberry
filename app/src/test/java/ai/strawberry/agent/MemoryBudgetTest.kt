package ai.strawberry.agent

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import ai.strawberry.net.ChatMessage
import ai.strawberry.memory.MemoryPrompt
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemoryBudgetTest {

    @Test
    fun `memory injection is bounded and cannot crowd out the current task`() {
        val usable = ContextBudget.usableWindow(1_000)
        val memoryLimit = ContextBudget.memoryTokenLimit(usable)
        val hugeMemory = MemoryPrompt.format(
            shared = List(200) { "Shared fact number $it " + "x".repeat(80) },
            own = List(200) { "Private rule number $it " + "y".repeat(80) },
            maxTokens = memoryLimit,
        )
        assertTrue(ContextBudget.estimateTextTokens(hugeMemory) <= memoryLimit + 32)

        val assembled = ContextAssembler().assemble(
            agentId = 1L,
            speakerNames = mapOf(1L to "Alpha"),
            baseSystemPrompt = "base system prompt",
            toolSchemas = JSONArray(),
            contextWindow = 1_000,
            summary = null,
            summaryThroughMessageId = null,
            historyMessages = emptyList(),
            turnText = "important current task",
            turnImages = emptyList(),
            memoryPrompt = hugeMemory,
        )
        assertTrue(assembled.estimatedInputTokens <= usable)
        assertTrue(assembled.turn.content == "important current task")
        assertTrue(assembled.systemPrompt.contains("base system prompt"))
        assertTrue(
            ContextBudget.estimateTextTokens(assembled.systemPrompt) <=
                ContextBudget.estimateTextTokens("base system prompt") + memoryLimit + 20,
        )
        assertTrue(assembled.systemPrompt.contains("[truncated]"))
    }

    @Test
    fun `memory prompt balances shared and own sections within the budget`() {
        val text = MemoryPrompt.format(
            shared = List(20) { "Shared entry $it " + "a".repeat(50) },
            own = List(20) { "Own entry $it " + "b".repeat(50) },
            maxTokens = 120,
        )
        assertTrue(ContextBudget.estimateTextTokens(text) <= 140)
        assertTrue(text.contains("Shared memory"))
        assertTrue(text.contains("Your own memory"))
    }
}
