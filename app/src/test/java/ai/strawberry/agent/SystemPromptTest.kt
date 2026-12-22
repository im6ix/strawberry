package ai.strawberry.agent

import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPromptTest {

    @Test
    fun `prompt is personal assistant with fixed time and human tone guidance`() {
        val text = SystemPrompt.text(ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]"))
        assertTrue(text.startsWith("You are Strawberry, a personal assistant that lives on the user's phone."))
        assertTrue(text.contains("Current local date and time: 2026-12-23 09:30 Wednesday"))
        assertTrue(text.contains("User's time zone: Europe/Berlin"))
        assertTrue(text.contains("Write like a thoughtful person texting"))
        assertTrue(text.contains("reply exactly NO_REPLY"))
        assertFalse(text.contains("capable browsing and research"))
        assertEquals(
            "You've reached the tool limit. Stop browsing and give the best concise answer you can from what you already have, with source URLs.",
            SystemPrompt.wrapUpNotice,
        )
    }
}
