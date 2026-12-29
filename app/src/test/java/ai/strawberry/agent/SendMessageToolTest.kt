package ai.strawberry.agent

import kotlinx.coroutines.runBlocking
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
class SendMessageToolTest {

    @Test
    fun `send_message trims outer whitespace and preserves inner line breaks`() = runBlocking {
        val sent = mutableListOf<String>()
        val tool = SendMessageTool { text ->
            sent += text
            ToolResult(true, JSONObject().put("sent", true))
        }

        val result = tool.execute(
            JSONObject().put("text", "  TM271: 30 of 50,\nTM470: 49 of 50  "),
            RunContext(PageCache(), {}),
        )

        assertTrue(result.ok)
        assertEquals(listOf("TM271: 30 of 50,\nTM470: 49 of 50"), sent)
    }

    @Test
    fun `send_message rejects blank text without sending`() = runBlocking {
        var calls = 0
        val tool = SendMessageTool {
            calls++
            ToolResult(true, JSONObject())
        }

        val result = tool.execute(JSONObject().put("text", "   \n  "), RunContext(PageCache(), {}))

        assertFalse(result.ok)
        assertEquals(0, calls)
    }

    @Test
    fun `send_message schema exposes required text argument`() {
        val tool = SendMessageTool { ToolResult(true, JSONObject()) }
        val function = tool.schema().getJSONObject("function")

        assertEquals("send_message", tool.name)
        assertEquals("send_message", function.getString("name"))
        assertEquals(
            "text",
            function.getJSONObject("parameters").getJSONArray("required").getString(0),
        )
    }
}
