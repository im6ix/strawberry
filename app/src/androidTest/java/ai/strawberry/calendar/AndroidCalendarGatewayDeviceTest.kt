package ai.strawberry.calendar

import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.tools.CalendarCreateEventTool
import ai.strawberry.tools.CalendarUpdateEventTool
import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
    private val createdCalendars = mutableListOf<CreatedCalendar>()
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
        createdCalendars.forEach { calendar ->
            runCatching {
                val calendarsUri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
                    .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                    .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, calendar.accountName)
                    .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, calendar.accountType)
                    .build()
                context.contentResolver.delete(
                    ContentUris.withAppendedId(calendarsUri, calendar.id),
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
        addCreatedCalendar(exams.id)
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
        addCreatedCalendar(quizzes.id)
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

    @Test
    fun colorGroupLookupNeverRepaintsForeignKeyCalendar() {
        val name = "Strawberry Exams ${uniqueSuffix()}"
        val green = requireNotNull(CalendarColors.parse("green"))
        val red = requireNotNull(CalendarColors.parse("red"))
        val foreignId = insertForeignCalendar(name, green, "me@example.com", "com.google")

        val createdId = gateway.findOrCreateColorGroupCalendar(name, red)
        addCreatedCalendar(createdId)

        assertNotEquals(foreignId, createdId)
        val foreign = gateway.listCalendars().single { it.id == foreignId }
        assertEquals(green, foreign.color)
        val created = gateway.listCalendars().single { it.id == createdId }
        assertEquals(name, created.displayName)
        assertEquals(red, created.color)
        assertEquals("Strawberry", created.accountName)

        val blue = requireNotNull(CalendarColors.parse("blue"))
        val reusedId = gateway.findOrCreateColorGroupCalendar(name, blue)
        assertEquals(createdId, reusedId)
        assertEquals(blue, gateway.listCalendars().single { it.id == createdId }.color)
        assertEquals(green, gateway.listCalendars().single { it.id == foreignId }.color)
    }

    @Test
    fun listEventsExpandsRecurringOccurrencesThroughInstances() {
        val name = "Strawberry Device Recur ${uniqueSuffix()}"
        val calendarId = createCalendar(name, requireNotNull(CalendarColors.parse("blue")))
        val firstStart = System.currentTimeMillis() + 86_400_000L
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, "Daily standup")
            put(CalendarContract.Events.DTSTART, firstStart)
            put(CalendarContract.Events.DTEND, firstStart + 1_800_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            put(CalendarContract.Events.RRULE, "FREQ=DAILY;COUNT=5")
        }
        val eventId = ContentUris.parseId(
            requireNotNull(context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)),
        )
        createdEventIds += eventId

        val events = gateway.listEvents(calendarId, firstStart, firstStart + 5L * 86_400_000L, null)
        assertEquals("expected five expanded occurrences, got ${events.map { it.startMillis }}", 5, events.size)
        assertTrue(events.all { it.id == eventId })
        assertEquals(5, events.map { it.startMillis }.toSet().size)
        assertTrue(events.map { it.startMillis }.sorted().zipWithNext().all { (a, b) -> b - a == 86_400_000L })

        val filtered = gateway.listEvents(calendarId, firstStart, firstStart + 5L * 86_400_000L, "standup")
        assertEquals(events.size, filtered.size)
        val other = gateway.listEvents(calendarId, firstStart, firstStart + 5L * 86_400_000L, "no-such-text")
        assertTrue(other.isEmpty())

        val before = gateway.listEvents(calendarId, firstStart - 86_400_000L, firstStart - 1L, null)
        assertTrue(before.none { it.id == eventId })
    }

    private fun createCalendar(name: String, color: Int): Long {
        val id = gateway.findOrCreateColorGroupCalendar(name, color)
        addCreatedCalendar(id)
        return id
    }

    private fun insertForeignCalendar(
        name: String,
        color: Int,
        accountName: String,
        accountType: String,
    ): Long {
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, accountName)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, accountType)
            put(CalendarContract.Calendars.NAME, name)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, name)
            put(CalendarContract.Calendars.CALENDAR_COLOR, color)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, accountName)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, "UTC")
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
        }
        val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, accountName)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, accountType)
            .build()
        val id = ContentUris.parseId(requireNotNull(context.contentResolver.insert(uri, values)))
        createdCalendars += CreatedCalendar(id, accountName, accountType)
        return id
    }

    private fun addCreatedCalendar(id: Long) {
        createdCalendars += CreatedCalendar(id, "Strawberry", "LOCAL")
    }

    private fun uniqueSuffix(): Long = System.nanoTime()

    private data class CreatedCalendar(
        val id: Long,
        val accountName: String,
        val accountType: String,
    )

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
