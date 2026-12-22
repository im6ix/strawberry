package ai.strawberry.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CronScheduleTest {

    @Test
    fun `parses lists ranges steps and sunday as zero or seven`() {
        assertEquals(
            Instant.parse("2026-12-23T09:15:00Z"),
            CronSchedule.parse("15 9 * * *").nextAfter(Instant.parse("2026-12-23T09:00:00Z"), ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-12-23T09:00:00Z"),
            CronSchedule.parse("0 9 * * 1,3,5").nextAfter(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC),
        )
        val sunday = CronSchedule.parse("0 9 * * 7").nextAfter(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC)
        assertEquals(Instant.parse("2026-12-27T09:00:00Z"), sunday)
        val every15 = CronSchedule.parse("*/15 * * * *").nextAfter(Instant.parse("2026-12-23T09:07:00Z"), ZoneOffset.UTC)
        assertEquals(Instant.parse("2026-12-23T09:15:00Z"), every15)
    }

    @Test
    fun `returns null for impossible dates and never loops`() {
        assertNull(CronSchedule.parse("0 0 30 2 *").nextAfter(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC))
        assertNull(CronSchedule.parse("0 0 31 2 *").nextAfter(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC))
    }

    @Test
    fun `handles DST gaps and folds correctly`() {
        val ny = ZoneId.of("America/New_York")
        val spring = CronSchedule.parse("30 2 * * *")
            .nextAfter(Instant.parse("2026-03-08T05:00:00Z"), ny) // 00:00 EST
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), spring) // 03:30 EDT (2:30 doesn't exist)
        val fall = CronSchedule.parse("30 1 * * *")
            .nextAfter(Instant.parse("2026-11-01T05:15:00Z"), ny) // after 01:30 EDT
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), fall) // next day 01:30 EST
    }

    @Test
    fun `rejects malformed expressions`() {
        for (bad in listOf("", "0 9 * *", "60 9 * * *", "0 24 * * *", "*/0 * * * *", "0 9 32 * *", "a b c d e")) {
            assertThrows(IllegalArgumentException::class.java) { CronSchedule.parse(bad) }
        }
    }

    @Test
    fun `strictly after and dom dow either rule`() {
        val sunday = LocalDate.of(2026, 12, 27)
        val everyTwo = CronSchedule.parse("*/15 * * * *")
        // 09:15 itself is excluded; next is 09:30.
        assertEquals(
            Instant.parse("2026-12-23T09:30:00Z"),
            everyTwo.nextAfter(Instant.parse("2026-12-23T09:15:00Z"), ZoneOffset.UTC),
        )
        // 15th of month OR Monday (2026-12-14 is Monday, 2026-12-15 is Tuesday).
        val domOrDow = CronSchedule.parse("0 9 15 * 1")
        assertEquals(
            Instant.parse("2026-12-15T09:00:00Z"),
            domOrDow.nextAfter(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-12-21T09:00:00Z"),
            domOrDow.nextAfter(Instant.parse("2026-12-16T00:00:00Z"), ZoneOffset.UTC),
        )
        assert(sunday.dayOfWeek.value == 7)
    }

    @Test
    fun `leap day and month boundaries`() {
        val leap = CronSchedule.parse("0 0 29 2 *")
        assertEquals(
            Instant.parse("2028-02-29T00:00:00Z"),
            leap.nextAfter(Instant.parse("2026-03-01T00:00:00Z"), ZoneOffset.UTC),
        )
        val monthEnd = CronSchedule.parse("59 23 31 * *")
        assertEquals(
            Instant.parse("2026-01-31T23:59:00Z"),
            monthEnd.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
        )
    }
}
