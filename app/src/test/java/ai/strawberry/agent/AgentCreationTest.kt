package ai.strawberry.agent

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentCreationTest {

    @Test
    fun `valid model JSON derives name description instructions and avatar`() {
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"name":"University","description":"Checks the portal.","instructions":"Check quizzes daily and report on Fridays.","avatarEmoji":"🎓","avatarColor":"#123456"}""",
            ),
        )
        val derived = kotlinx.coroutines.runBlocking {
            AgentDeriver(model, { "model-a" }).derive("Please watch my uni portal daily")
        }

        assertEquals("University", derived.name)
        assertEquals("Checks the portal.", derived.description)
        assertTrue(derived.instructions.contains("Fridays"))
        assertEquals("🎓", derived.avatarEmoji)
        assertEquals("#123456", derived.avatarColor)
        assertEquals("model-a", model.requests.single().model)
        assertEquals("Please watch my uni portal daily", model.requests.single().messages.last().content)
    }

    @Test
    fun `long creation request is clipped to the model context budget`() {
        ModelCatalog.update(listOf(ModelInfo("tiny", "Tiny", 1_000, vision = false)))
        try {
            val model = ScriptedModel(
                ScriptedModel.Step.Answer(
                    """{"name":"Planner","description":"Plans.","instructions":"Plan trips.","avatarEmoji":"🧭","avatarColor":"#123456"}""",
                ),
            )
            val derived = kotlinx.coroutines.runBlocking {
                AgentDeriver(model, { "tiny" }).derive("trip ".repeat(20_000))
            }

            assertEquals("Planner", derived.name)
            val request = model.requests.single()
            assertTrue(
                ContextBudget.estimateMessagesTokens(request.messages) <=
                    ContextBudget.usableWindow(1_000),
            )
            assertTrue(request.messages.last().content.contains("[truncated]"))
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `model failure or invalid response uses deterministic fallback`() {
        val failing = ScriptedModel(ScriptedModel.Step.Fail(RuntimeException("offline")))
        val fallback = kotlinx.coroutines.runBlocking {
            AgentDeriver(failing, { "model-a" }).derive("Check my university website daily")
        }
        assertTrue(fallback.name.isNotBlank())
        assertTrue(fallback.description.isNotBlank())
        assertTrue(fallback.instructions.contains("university"))
        assertTrue(fallback.avatarEmoji.isNotBlank())
        assertTrue(fallback.avatarColor.matches(Regex("#[0-9A-Fa-f]{6}")))
        assertTrue(fallback.modelId == null)

        val invalid = ScriptedModel(ScriptedModel.Step.Answer("I cannot do that"))
        val fromInvalid = kotlinx.coroutines.runBlocking {
            AgentDeriver(invalid, { "model-a" }).derive("Plan weekend trips")
        }
        assertEquals(AgentDeriver.fallback("Plan weekend trips"), fromInvalid)
        val again = kotlinx.coroutines.runBlocking {
            AgentDeriver(null, { "model-a" }).derive("Plan weekend trips")
        }
        assertEquals(fromInvalid, again)
        assertNotNull(fromInvalid.name)

        val longFallback = AgentDeriver.fallback("x".repeat(5000))
        assertTrue(longFallback.instructions.length <= 4000)
    }
}
