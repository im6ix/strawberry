package ai.strawberry.schedule

import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPromptTest {

    private fun schedule(
        mode: ScheduleMode,
        baseline: Observation? = null,
        prompt: String = "Check the portal for new quizzes.",
        title: String = "University updates",
    ) = Schedule(
        id = 1,
        chatId = 2,
        title = title,
        prompt = prompt,
        kind = ScheduleKind.RECURRING,
        cron = "0 9 * * *",
        runAt = null,
        timeZone = "Europe/Berlin",
        mode = mode,
        modelId = "model-a",
        enabled = true,
        revision = 1,
        nextRunAt = 1000,
        createdAt = 100,
        updatedAt = 100,
        baseline = baseline,
    )

    @Test
    fun `monitor prompt includes title instruction mode baseline and quiet rules`() {
        val baseline = Observation(
            ObservationStatus.VERIFIED, "https://uni.example", "q1", "Your sister's quiz is on Friday.",
            checkedAt = 500,
        )
        val prompt = BackgroundPrompt.build(schedule(ScheduleMode.MONITOR, baseline))

        assertTrue(prompt.contains("Scheduled task: University updates"))
        assertTrue(prompt.contains("Check the portal for new quizzes."))
        assertTrue(prompt.contains("monitor"))
        assertTrue(prompt.contains("do not call send_message"))
        assertTrue(prompt.contains("Your sister's quiz is on Friday."))
        assertTrue(prompt.contains("https://uni.example"))
        assertTrue(prompt.contains("q1"))
        assertTrue(prompt.contains("sign-in"))
        assertTrue(prompt.contains("CAPTCHA"))
        assertTrue(prompt.contains("Do not create"))
        assertFalse(prompt.contains("always send the requested update"))
    }

    @Test
    fun `report prompt always delivers`() {
        val prompt = BackgroundPrompt.build(schedule(ScheduleMode.REPORT))
        assertTrue(prompt.contains("report"))
        assertTrue(prompt.contains("always send the requested update"))
        assertFalse(prompt.contains("do not call send_message"))
    }

    @Test
    fun `no-baseline prompt says none yet and keeps sign-in note`() {
        val prompt = BackgroundPrompt.build(schedule(ScheduleMode.MONITOR, baseline = null))
        assertTrue(prompt.contains("none yet"))
        assertTrue(prompt.contains("sign-in"))
        assertTrue(prompt.contains("CAPTCHA"))
        assertTrue(prompt.contains("baseline"))
    }
}
