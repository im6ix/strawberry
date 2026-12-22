package ai.strawberry.schedule

/** Builds the synthetic user prompt for a background scheduled run (never saved to chat). */
object BackgroundPrompt {

    fun build(schedule: Schedule): String {
        val mode = schedule.mode.name.lowercase()
        val baselineText = schedule.baseline?.let {
            "Previous verified observation:\n" +
                "- Source: ${it.sourceUrl}\n" +
                "- Value: ${it.value.orEmpty()}\n" +
                "- Summary: ${it.summary}"
        } ?: "Previous verified observation: none yet (no baseline)."

        val modeRules = when (schedule.mode) {
            ScheduleMode.MONITOR ->
                "- If nothing meaningful changed or the user's condition isn't met, reply exactly NO_REPLY so the run stays quiet.\n" +
                    "- An unavailable observation never counts as a change; only report a verified change.\n" +
                    "- If there is no verified baseline yet, check the source, record a baseline observation, and send a short baseline message."
            ScheduleMode.REPORT ->
                "- This is a report run: always send the requested update, even if there is nothing new."
        }

        return """Scheduled task: ${schedule.title}
Instruction: ${schedule.prompt}
Mode: $mode

$baselineText

Run rules:
- You are running in the background. The user sees only your final message in the chat, not your working notes.
- Write a short, human update; skip the preamble.
$modeRules
- If a page needs sign-in or a CAPTCHA, say briefly that it could not be checked and what the user can do next. Don't retry endlessly.
- Do not create, update, pause, or cancel schedules from inside a scheduled run."""
    }
}
