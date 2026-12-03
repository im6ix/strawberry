package ai.strawberry.browse

import ai.strawberry.browse.ChallengeVerdict.Challenge
import ai.strawberry.browse.ChallengeVerdict.EmptyShell
import ai.strawberry.browse.ChallengeVerdict.Ok
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChallengeDetectorTest {

    private val detector = ChallengeDetector()

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("challenges/$name")) { "missing fixture $name" }.readText()

    @Test
    fun `cloudflare wait page is challenge`() {
        val verdict = detector.inspect(fixture("cloudflare_wait.html"), 200)

        assertTrue("expected Challenge, was $verdict", verdict is Challenge)
        assertTrue((verdict as Challenge).reason.isNotBlank())
    }

    @Test
    fun `recaptcha page is challenge`() {
        val verdict = detector.inspect(fixture("recaptcha.html"), 200)

        assertTrue("expected Challenge, was $verdict", verdict is Challenge)
    }

    @Test
    fun `403 and 503 statuses are challenges`() {
        for (status in listOf(403, 503)) {
            val verdict = detector.inspect(fixture("normal_article.html"), status)

            assertTrue("status $status expected Challenge, was $verdict", verdict is Challenge)
            assertTrue((verdict as Challenge).reason.contains(status.toString()))
        }
    }

    @Test
    fun `all markers are detected case-insensitively`() {
        for (marker in MARKERS) {
            val verdict = detector.inspect("<html><body><p>${marker.uppercase()}</p></body></html>", 200)

            assertTrue("marker $marker expected Challenge, was $verdict", verdict is Challenge)
        }
    }

    @Test
    fun `empty js shell is empty shell`() {
        val verdict = detector.inspect(fixture("js_shell.html"), 200)

        assertEquals(EmptyShell, verdict)
    }

    @Test
    fun `normal article is ok`() {
        val verdict = detector.inspect(fixture("normal_article.html"), 200)

        assertEquals(Ok, verdict)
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
    }
}
