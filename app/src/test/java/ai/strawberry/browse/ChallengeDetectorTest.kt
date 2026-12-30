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
    fun `login form page is a challenge`() {
        val html = """
            <html><head><title>Sign in to Example</title></head><body>
            <h1>Sign in</h1>
            <form action="/login" method="post">
              <input type="email" name="email">
              <input type="password" name="password">
              <button type="submit">Log in</button>
            </form>
            </body></html>
        """.trimIndent()

        val verdict = detector.inspect(html, 200)

        assertTrue("expected Challenge, was $verdict", verdict is Challenge)
        assertTrue((verdict as Challenge).reason.contains("login"))
    }

    @Test
    fun `two factor verification step stays a challenge`() {
        val html = """
            <html><head><title>Two-factor authentication</title></head><body>
            <h1>Verify it's you</h1>
            <form action="/verify" method="post">
              <input type="text" name="otp" autocomplete="one-time-code">
              <button type="submit">Verify</button>
            </form>
            </body></html>
        """.trimIndent()

        val verdict = detector.inspect(html, 200)

        assertTrue("expected Challenge, was $verdict", verdict is Challenge)
    }

    @Test
    fun `change password form is still readable`() {
        val html = """
            <html><head><title>Account settings</title></head><body>
            <h1>Change password</h1>
            <form action="/account/password" method="post">
              <input type="password" name="current">
              <input type="password" name="next">
              <button type="submit">Update password</button>
            </form>
            <p>Use at least twelve characters.</p>
            </body></html>
        """.trimIndent()

        assertEquals(Ok, detector.inspect(html, 200))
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

    @Test
    fun `captcha word buried in script json on a readable page is ok`() {
        val html = """
            <html><head><title>Some Repo</title>
            <script type="application/json" id="client-env">
              {"featureFlags":["octocaptcha_origin_optimization","swp_forms_disable_octocaptcha"]}
            </script></head>
            <body><article><h1>Some Repo</h1>
            <p>Readme text that anyone can read without solving anything at all.</p>
            </article></body></html>
        """.trimIndent()

        assertEquals(Ok, detector.inspect(html, 200))
    }

    @Test
    fun `captcha widget without visible wording is a challenge`() {
        val html = """
            <html><body>
            <div class="g-recaptcha" data-sitekey="test-site-key"></div>
            <p>Continue</p>
            </body></html>
        """.trimIndent()

        val verdict = detector.inspect(html, 200)

        assertTrue("expected Challenge, was $verdict", verdict is Challenge)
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
