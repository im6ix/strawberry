package ai.strawberry.browse

import org.jsoup.Jsoup

sealed class ChallengeVerdict {
    data object Ok : ChallengeVerdict()
    data object EmptyShell : ChallengeVerdict()
    data class Challenge(val reason: String) : ChallengeVerdict()
}

class ChallengeDetector {

    fun inspect(html: String, status: Int): ChallengeVerdict {
        if (status == 403 || status == 503) return ChallengeVerdict.Challenge("HTTP $status")

        val lowerHtml = html.lowercase()
        MARKERS.firstOrNull { lowerHtml.contains(it.lowercase()) }?.let {
            return ChallengeVerdict.Challenge(it)
        }

        val doc = Jsoup.parse(html)
        val scriptCount = doc.select("script").size
        val bodyChars = doc.body().text().length
        if (scriptCount > MAX_SCRIPTS && bodyChars < MIN_BODY_TEXT_CHARS) {
            return ChallengeVerdict.EmptyShell
        }

        return ChallengeVerdict.Ok
    }

    private companion object {
        val MARKERS = listOf(
            "cf-chl",
            "turnstile",
            "Just a moment",
            "captcha",
            "g-recaptcha",
            "Attention Required",
            "Access denied",
        )
        const val MAX_SCRIPTS = 5
        const val MIN_BODY_TEXT_CHARS = 400
    }
}
