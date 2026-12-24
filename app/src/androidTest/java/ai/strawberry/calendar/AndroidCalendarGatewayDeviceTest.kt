package ai.strawberry.calendar

import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.tools.CalendarCreateEventTool
import ai.strawberry.tools.CalendarUpdateEventTool
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidCalendarGatewayDeviceTest {

    private lateinit var context: Context
    private lateinit var gateway: AndroidCalendarGateway
    private val createdCalendarIds = mutableListOf<Long>()
    private val createdEventIds = mutableListOf<Long>()
    private val runContext = RunContext(PageCache(), {})

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.READ_CALENDAR,
        )
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.WRITE_CALENDAR,
        )
        gateway = AndroidCalendarGateway(context)
    }

    @After
    fun tearDown() {
        createdEventIds.forEach { eventId ->
            runCatching { gateway.deleteEvent(eventId) }
        }
        val calendarsUri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "Strawberry")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, "LOCAL")
            .build()
        createdCalendarIds.forEach { calendarId ->
            runCatching {
                context.contentResolver.delete(
                    ContentUris.withAppendedId(calendarsUri, calendarId),
                    null,
                    null,
                )
            }
        }
    }

    @Test
    fun perEventColorPathAndCalendarMoveWorkThroughTheDeviceProvider() {
        val baseId = createCalendar("Strawberry Device Base ${uniqueSuffix()}", requireNotNull(CalendarColors.parse("blue")))
        assertTrue(gateway.hasReadPermission())
        assertTrue(gateway.hasWritePermission())
        assertTrue("expected this provider to preserve per-event colors", gateway.supportsEventColors())

        val start = System.currentTimeMillis() + 86_400_000L
        val createResult = runBlocking {
            CalendarCreateEventTool(gateway).execute(
                JSONObject()
                    .put("title", "Device color probe")
                    .put("start", start)
                    .put("end", start + 3_600_000L)
                    .put("calendarId", baseId)
                    .put("color", "red"),
                runContext,
            )
        }
        assertTrue(createResult.json.toString(), createResult.ok)
        assertEquals("event_color", createResult.json.getString("colorMechanism"))
        assertEquals("#D32F2F", createResult.json.getString("color"))
        val eventId = createResult.json.getLong("eventId")
        createdEventIds += eventId
        val created = gateway.getEvent(eventId)!!
        assertEquals(baseId, created.calendarId)
        assertEquals(CalendarColors.parse("red"), created.eventColor)

        val recolorResult = runBlocking {
            CalendarUpdateEventTool(gateway).execute(
                JSONObject().put("eventId", eventId).put("color", "green"),
                runContext,
            )
        }
        assertTrue(recolorResult.json.toString(), recolorResult.ok)
        assertEquals("event_color", recolorResult.json.getString("colorMechanism"))
        assertEquals(CalendarColors.parse("green"), gateway.getEvent(eventId)!!.eventColor)

        val secondId = createCalendar("Strawberry Device Move ${uniqueSuffix()}", requireNotNull(CalendarColors.parse("blue")))
        val moveResult = runBlocking {
            CalendarUpdateEventTool(gateway).execute(
                JSONObject().put("eventId", eventId).put("calendarId", secondId),
                runContext,
            )
        }
        assertTrue(moveResult.json.toString(), moveResult.ok)
        val movedId = moveResult.json.getLong("eventId")
        if (movedId != eventId) createdEventIds += movedId
        assertEquals(secondId, moveResult.json.getLong("calendarId"))
        val moved = gateway.getEvent(movedId)!!
        assertEquals(secondId, moved.calendarId)
        assertEquals(CalendarColors.parse("green"), moved.eventColor)
    }

    @Test
    fun colorGroupFallbackMovesEventsByDeleteAndReinsertOnTheDeviceProvider() {
        val baseId = createCalendar("Strawberry Device Fallback ${uniqueSuffix()}", requireNotNull(CalendarColors.parse("blue")))
        val fallbackGateway = ForcedFallbackCalendarGateway(gateway)
        val examsName = "Strawberry Exams ${uniqueSuffix()}"
        val quizzesName = "Strawberry Quizzes ${uniqueSuffix()}"
        val start = System.currentTimeMillis() + 86_400_000L

        val createResult = runBlocking {
            CalendarCreateEventTool(fallbackGateway).execute(
                JSONObject()
                    .put("title", "Math exam")
                    .put("start", start)
                    .put("end", start + 3_600_000L)
                    .put("calendarId", baseId)
                    .put("color", "red")
                    .put("colorGroup", examsName),
                runContext,
            )
        }
        assertTrue(createResult.json.toString(), createResult.ok)
        assertEquals("color_group_calendar", createResult.json.getString("colorMechanism"))
        val exams = gateway.listCalendars().single { it.displayName == examsName }
        createdCalendarIds += exams.id
        assertEquals(exams.id, createResult.json.getLong("calendarId"))
        assertEquals("#D32F2F", createResult.json.getString("calendarColor"))
        val eventId = createResult.json.getLong("eventId")
        createdEventIds += eventId
        val saved = gateway.getEvent(eventId)!!
        assertEquals(exams.id, saved.calendarId)
        assertNull(saved.eventColor)

        val moveResult = runBlocking {
            CalendarUpdateEventTool(fallbackGateway).execute(
                JSONObject()
                    .put("eventId", eventId)
                    .put("title", "Pop quiz")
                    .put("color", "green")
                    .put("colorGroup", quizzesName),
                runContext,
            )
        }
        assertTrue(moveResult.json.toString(), moveResult.ok)
        assertEquals("color_group_calendar", moveResult.json.getString("colorMechanism"))
        val quizzes = gateway.listCalendars().single { it.displayName == quizzesName }
        createdCalendarIds += quizzes.id
        val movedId = moveResult.json.getLong("eventId")
        createdEventIds += movedId
        assertNotEquals(eventId, movedId)
        assertEquals(quizzes.id, moveResult.json.getLong("calendarId"))
        assertEquals("#388E3C", moveResult.json.getString("calendarColor"))
        assertNull(gateway.getEvent(eventId))
        val moved = gateway.getEvent(movedId)!!
        assertEquals(quizzes.id, moved.calendarId)
        assertEquals("Pop quiz", moved.title)
        assertNull(moved.eventColor)
        assertEquals(CalendarColors.parse("green"), quizzes.color)
    }

    private fun createCalendar(name: String, color: Int): Long {
        val id = gateway.findOrCreateColorGroupCalendar(name, color)
        createdCalendarIds += id
        return id
    }

    private fun uniqueSuffix(): Long = System.nanoTime()

    /**
     * Simulates a provider that ignores per-event colors and calendar_id changes during update,
     * while delegating every write and read to the real Android CalendarContract gateway.
     */
    private class ForcedFallbackCalendarGateway(
        private val delegate: AndroidCalendarGateway,
    ) : CalendarGateway by delegate {
        override fun supportsEventColors(): Boolean = false

        override fun updateEvent(
            eventId: Long,
            calendarId: Long,
            input: CalendarEventInput,
            eventColor: Int?,
        ): Boolean {
            val existing = delegate.getEvent(eventId) ?: return false
            return delegate.updateEvent(eventId, existing.calendarId, input, eventColor)
        }
    }
}
