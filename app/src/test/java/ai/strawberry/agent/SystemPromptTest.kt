package ai.strawberry.agent

import ai.strawberry.store.Agent
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPromptTest {

    @Test
    fun `supervisor prompt covers specialist spawning and delegating to existing agents`() {
        val now = ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]")
        val strawberry = Agent(
            id = 1,
            name = "Strawberry",
            description = "Supervisor.",
            instructions = "Help the user.",
            avatarEmoji = "🍓",
            avatarColor = "#D95D6E",
            isSupervisor = true,
        )
        val calendar = Agent(
            id = 2,
            name = "Calendar",
            description = "Manages events.",
            instructions = "Track exams.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )

        val supervisorPrompt = SystemPrompt.forAgent(strawberry, listOf(calendar), now)
        assertTrue(supervisorPrompt.contains("supervisor"))
        assertTrue(supervisorPrompt.contains("Calendar"))
        assertTrue(supervisorPrompt.contains("spawn_agent"))
        assertTrue(supervisorPrompt.contains("delegate"))
        assertTrue(supervisorPrompt.contains("ongoing"))
        assertTrue(supervisorPrompt.contains("specialist"))
        assertTrue(supervisorPrompt.contains("Create/Cancel"))
        assertTrue(supervisorPrompt.contains("created and assigned"))

        val agentPrompt = SystemPrompt.forAgent(calendar, listOf(strawberry), now)
        assertTrue(agentPrompt.contains("spawn_agent"))
        assertTrue(agentPrompt.contains("approval"))
        val backgroundPrompt = SystemPrompt.forAgent(
            calendar,
            listOf(strawberry),
            now,
            delegationAvailable = false,
        )
        assertFalse(backgroundPrompt.contains("spawn_agent"))
    }

    @Test
    fun `prompt is personal assistant with fixed time and human tone guidance`() {
        val text = SystemPrompt.text(ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]"))
        assertTrue(text.startsWith("You are Strawberry, a personal assistant that lives on the user's phone."))
        assertTrue(text.contains("Current local date and time: 2026-12-23 09:30 Wednesday"))
        assertTrue(text.contains("User's time zone: Europe/Berlin"))
        assertTrue(text.contains("Text like a real person on their phone in lowercase casual style"))
        assertTrue(text.contains("Never use em dashes. Use commas, periods, or parentheses instead."))
        assertTrue(text.contains("Always send chat messages to the user with the send_message tool"))
        assertTrue(text.contains("do not call send_message"))
        assertEquals(
            "You've reached the tool limit. Stop browsing and send the best concise answer you can from what you already have with send_message, including source URLs.",
            SystemPrompt.wrapUpNotice,
        )
    }

    @Test
    fun `all rendered prompts contain no em dashes and forbid them`() {
        val now = ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]")
        val supervisor = Agent(
            id = 1,
            name = "Strawberry",
            description = "Supervisor.",
            instructions = "Help the user.",
            avatarEmoji = "🍓",
            avatarColor = "#D95D6E",
            isSupervisor = true,
        )
        val calendar = Agent(
            id = 2,
            name = "Calendar",
            description = "Manages events.",
            instructions = "Track exams.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )
        val prompts = listOf(
            SystemPrompt.text(now),
            SystemPrompt.forAgent(supervisor, listOf(calendar), now),
            SystemPrompt.forAgent(calendar, listOf(supervisor), now),
            SystemPrompt.forAgent(calendar, listOf(supervisor), now, delegationAvailable = false),
        )
        prompts.forEach { prompt ->
            assertFalse(prompt.contains('\u2014'))
            assertTrue(prompt.contains("Never use em dashes. Use commas, periods, or parentheses instead."))
        }
    }
}
