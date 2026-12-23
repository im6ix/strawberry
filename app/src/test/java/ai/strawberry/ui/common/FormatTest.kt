package ai.strawberry.ui.common

import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class FormatTest {

    private lateinit var locale: Locale
    private lateinit var timeZone: TimeZone

    @Before
    fun pinLocaleAndZone() {
        locale = Locale.getDefault()
        timeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun restoreLocaleAndZone() {
        Locale.setDefault(locale)
        TimeZone.setDefault(timeZone)
    }

    private val now = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli()

    private fun ago(instant: String): Long = Instant.parse(instant).toEpochMilli()

    @Test
    fun `under a minute is now`() {
        assertEquals("now", relativeTime(now - 30_000, now))
    }

    @Test
    fun `minutes use short ago suffix`() {
        assertEquals("1m ago", relativeTime(now - 60_000, now))
        assertEquals("2m ago", relativeTime(now - 120_000, now))
        assertEquals("59m ago", relativeTime(now - 59 * 60_000, now))
    }

    @Test
    fun `same calendar day uses clock time`() {
        assertEquals("09:30", relativeTime(ago("2026-12-04T09:30:00Z"), now))
    }

    @Test
    fun `previous calendar day is yesterday`() {
        assertEquals("Yesterday", relativeTime(ago("2026-12-03T22:00:00Z"), now))
    }

    @Test
    fun `older within a week uses weekday`() {
        assertEquals("Tue", relativeTime(ago("2026-12-01T12:00:00Z"), now))
    }

    @Test
    fun `beyond a week uses month and day`() {
        assertEquals("Nov 20", relativeTime(ago("2026-11-20T12:00:00Z"), now))
    }
}
