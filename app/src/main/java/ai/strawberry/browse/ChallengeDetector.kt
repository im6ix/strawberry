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

        val doc = Jsoup.parse(html)
        // Visible text only: title plus body text. Jsoup text() skips script/style
        // data, so words buried in script JSON (e.g. GitHub "octocaptcha" feature
        // flags) no longer read as a challenge blocking an otherwise normal page.
        val visible = (doc.title() + " " + doc.body().text()).lowercase()
        MARKERS.firstOrNull { visible.contains(it.lowercase()) }?.let {
            return ChallengeVerdict.Challenge(it)
        }

        // A rendered captcha/turnstile widget with no explanatory text is still a challenge.
        val widget = doc.select(
            ".g-recaptcha, .cf-turnstile, [id*=cf-chl], iframe[src*=recaptcha], iframe[src*=turnstile]",
        )
        if (widget.isNotEmpty()) return ChallengeVerdict.Challenge("captcha widget")

        if (looksLikeLogin(doc)) return ChallengeVerdict.Challenge("login required")

        val scriptCount = doc.select("script").size
        val bodyChars = doc.body().text().length
        if (scriptCount > MAX_SCRIPTS && bodyChars < MIN_BODY_TEXT_CHARS) {
            return ChallengeVerdict.EmptyShell
        }

        return ChallengeVerdict.Ok
    }

    /** A password/one-time-code field plus sign-in wording, so a change-password form stays readable. */
    private fun looksLikeLogin(doc: org.jsoup.nodes.Document): Boolean {
        val secretField = doc.select("input").any { input ->
            if (input.hasAttr("hidden")) return@any false
            val type = input.attr("type").lowercase()
            val hint = (input.attr("name") + " " + input.attr("id") +
                " " + input.attr("autocomplete")).lowercase()
            type == "password" ||
                input.attr("autocomplete").equals("one-time-code", ignoreCase = true) ||
                hint.contains("otp") || hint.contains("one-time") || hint.contains("two-factor") ||
                hint.contains("2fa") || hint.contains("verification_code")
        }
        if (!secretField) return false
        val signals = buildString {
            append(doc.title())
            doc.select("h1, h2, h3, button, input[type=submit]").forEach {
                append(' ').append(it.text()).append(' ').append(it.attr("value"))
            }
            doc.select("form[action]").forEach { append(' ').append(it.attr("action")) }
        }.lowercase()
        return LOGIN_SIGNALS.any { signals.contains(it) }
    }

    private companion object {
        val LOGIN_SIGNALS = listOf(
            "sign in", "signin", "log in", "login", "authenticate", "authentication",
            "verify", "verification", "two-factor", "2fa", "one-time", "security code",
        )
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
