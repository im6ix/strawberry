package ai.strawberry.schedule

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleRulesTest {

    @Test
    fun `invalid cron rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(
                ScheduleKind.RECURRING, "61 * * * *", null, "UTC", 1000L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(
                ScheduleKind.RECURRING, null, null, "UTC", 1000L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(
                ScheduleKind.RECURRING, "0 0 30 2 *", null, "UTC", 1000L,
            )
        }
    }

    @Test
    fun `one-time requires future runAt`() {
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(ScheduleKind.ONCE, null, null, "UTC", 1000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(ScheduleKind.ONCE, null, 1000L, "UTC", 1000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(ScheduleKind.ONCE, null, 999L, "UTC", 1000L)
        }
        assertEquals(2000L, ScheduleRules.requireNextRun(ScheduleKind.ONCE, null, 2000L, "UTC", 1000L))
    }

    @Test
    fun `invalid timezone rejected and valid zone works`() {
        assertEquals(ZoneId.of("Europe/Berlin"), ScheduleRules.zone("Europe/Berlin"))
        assertThrows(IllegalArgumentException::class.java) { ScheduleRules.zone("Mars/Olympus") }
        assertThrows(IllegalArgumentException::class.java) { ScheduleRules.zone("") }
        assertThrows(IllegalArgumentException::class.java) {
            ScheduleRules.requireNextRun(ScheduleKind.RECURRING, "0 9 * * *", null, "Not/AZone", 1000L)
        }
    }

    @Test
    fun `timezone and DST next run`() {
        val now = Instant.parse("2026-12-23T07:30:00Z") // 08:30 in Berlin
        val next = ScheduleRules.requireNextRun(
            ScheduleKind.RECURRING, "0 9 * * *", null, "Europe/Berlin", now.toEpochMilli(),
        )
        assertEquals(Instant.parse("2026-12-23T08:00:00Z").toEpochMilli(), next)

        val spring = ScheduleRules.requireNextRun(
            ScheduleKind.RECURRING,
            "30 2 * * *",
            null,
            "America/New_York",
            Instant.parse("2026-03-08T05:00:00Z").toEpochMilli(),
        )
        assertEquals(Instant.parse("2026-03-08T07:30:00Z").toEpochMilli(), spring)
    }

    @Test
    fun `url validation accepts http https with host only`() {
        assertEquals("https://u.example/path?x=1", ScheduleRules.parseUrl("https://u.example/path?x=1"))
        assertEquals("http://u.example", ScheduleRules.parseUrl("http://u.example"))
        assertNull(ScheduleRules.parseUrl(""))
        assertNull(ScheduleRules.parseUrl("ftp://u.example/file"))
        assertNull(ScheduleRules.parseUrl("u.example/path"))
        assertNull(ScheduleRules.parseUrl("https://"))
        assertNull(ScheduleRules.parseUrl("javascript:alert(1)"))
    }

    @Test
    fun `baseline observation json parsing`() {
        val json = JSONObject()
            .put("status", "verified")
            .put("sourceUrl", "https://u.example")
            .put("value", "q1")
            .put("summary", "Quiz 1")
        val parsed = ScheduleRules.parseObservationJson(json)
        assertEquals(ObservationStatus.VERIFIED, parsed!!.status)
        assertEquals("https://u.example", parsed.sourceUrl)
        assertEquals("q1", parsed.value)
        assertEquals("Quiz 1", parsed.summary)
        assertEquals(0L, parsed.checkedAt)
        assertNull(ScheduleRules.parseObservationJson(null))

        for (bad in listOf(
            JSONObject().put("status", "unavailable").put("sourceUrl", "https://u.example").put("value", "q1").put("summary", "x"),
            JSONObject().put("status", "verified").put("sourceUrl", "https://u.example").put("value", " ").put("summary", "x"),
            JSONObject().put("status", "verified").put("sourceUrl", "ftp://u.example").put("value", "q1").put("summary", "x"),
            JSONObject().put("status", "verified").put("sourceUrl", "https://u.example").put("value", "q1").put("summary", ""),
            JSONObject().put("status", "verified").put("sourceUrl", "https://u.example").put("summary", "x"),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                ScheduleRules.parseObservationJson(bad)
            }
        }
    }
}
