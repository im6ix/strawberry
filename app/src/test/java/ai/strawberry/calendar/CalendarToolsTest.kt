package ai.strawberry.calendar

import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.Capability
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.PolicyGate
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.RunInfo
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.net.ChatMessage
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import ai.strawberry.tools.CalendarCreateEventTool
import ai.strawberry.tools.CalendarDeleteEventTool
import ai.strawberry.tools.CalendarEventsTool
import ai.strawberry.tools.CalendarListTool
import ai.strawberry.tools.CalendarUpdateEventTool
import ai.strawberry.tools.calendarTools
import android.Manifest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class FakeCalendarGateway(
    var supportsColors: Boolean = true,
) : CalendarGateway {

    val calendars = mutableListOf(
        CalendarInfo(
            id = 1L,
            displayName = "Personal",
            accountName = "me@example.com",
            accountType = "com.google",
            ownerAccount = "me@example.com",
            color = CalendarColors.parse("blue"),
            accessLevel = 700,
            visible = true,
            writable = true,
        ),
    )
    val events = linkedMapOf<Long, CalendarEvent>()
    var nextEventId = 100L
    var nextCalendarId = 200L
    var honorsCalendarMoves = true
    var readGranted = true
    var writeGranted = true
    var grantOnRequest = false
    val requests = mutableListOf<Pair<Boolean, Boolean>>()
    val colorGroupCalls = mutableListOf<Pair<String, Int>>()

    override fun hasReadPermission(): Boolean = readGranted
    override fun hasWritePermission(): Boolean = writeGranted
    override suspend fun requestPermissions(read: Boolean, write: Boolean): Boolean {
        requests += read to write
        if (grantOnRequest) {
            if (read) readGranted = true
            if (write) writeGranted = true
        }
        return (!read || readGranted) && (!write || writeGranted)
    }

    override fun listCalendars(): List<CalendarInfo> = calendars.toList()

    override fun listEvents(
        calendarId: Long?,
        startMillis: Long,
        endMillis: Long,
        query: String?,
    ): List<CalendarEvent> = events.values.filter { event ->
        (calendarId == null || event.calendarId == calendarId) &&
            event.startMillis < endMillis && event.endMillis > startMillis &&
            (query.isNullOrBlank() || listOfNotNull(event.title, event.location, event.description)
                .any { it.contains(query, ignoreCase = true) })
    }

    override fun getEvent(eventId: Long): CalendarEvent? = events[eventId]

    override fun insertEvent(calendarId: Long, input: CalendarEventInput, eventColor: Int?): Long {
        val id = nextEventId++
        val calendar = calendars.firstOrNull { it.id == calendarId }
        events[id] = CalendarEvent(
            id = id,
            calendarId = calendarId,
            calendarName = calendar?.displayName,
            title = input.title,
            startMillis = input.startMillis,
            endMillis = input.endMillis,
            allDay = input.allDay,
            location = input.location,
            description = input.description,
            eventColor = if (supportsColors) eventColor else null,
            calendarColor = calendar?.color,
            timeZone = input.timeZone,
        )
        return id
    }

    override fun updateEvent(
        eventId: Long,
        calendarId: Long,
        input: CalendarEventInput,
        eventColor: Int?,
    ): Boolean {
        val existing = events[eventId] ?: return false
        val effectiveCalendarId = if (honorsCalendarMoves) calendarId else existing.calendarId
        val calendar = calendars.firstOrNull { it.id == effectiveCalendarId }
        events[eventId] = existing.copy(
            calendarId = effectiveCalendarId,
            calendarName = calendar?.displayName,
            title = input.title,
            startMillis = input.startMillis,
            endMillis = input.endMillis,
            allDay = input.allDay,
            location = input.location,
            description = input.description,
            eventColor = if (supportsColors) eventColor else null,
            calendarColor = calendar?.color,
            timeZone = input.timeZone,
        )
        return true
    }

    override fun deleteEvent(eventId: Long): Boolean = events.remove(eventId) != null

    override fun supportsEventColors(): Boolean = supportsColors

    override fun findOrCreateColorGroupCalendar(name: String, color: Int): Long {
        colorGroupCalls += name to color
        val existing = calendars.firstOrNull {
            it.writable &&
                it.accountName == "Strawberry" &&
                it.accountType == "LOCAL" &&
                it.displayName.equals(name, ignoreCase = true)
        }
        if (existing != null) {
            val index = calendars.indexOf(existing)
            calendars[index] = existing.copy(color = color)
            return existing.id
        }
        val id = nextCalendarId++
        calendars += CalendarInfo(
            id = id,
            displayName = name,
            accountName = "Strawberry",
            accountType = "LOCAL",
            ownerAccount = "Strawberry",
            color = color,
            accessLevel = 700,
            visible = true,
            writable = true,
        )
        return id
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CalendarToolsTest {

    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, utc)

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().deleteDatabase("strawberry.db")
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
    }

    private fun call(
        tool: ai.strawberry.agent.Tool,
        args: JSONObject = JSONObject(),
        runInfo: RunInfo = RunInfo(chatId = 1L, threadId = 1L),
    ): JSONObject {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(tool.name, args),
            ScriptedModel.Step.Answer("done"),
        )
        val loop = AgentLoop(
            model,
            ToolRegistry(PolicyGate.wrap(listOf(tool))),
            systemPrompt = "test",
            runInfo = { runInfo },
        )
        runBlocking { loop.run("model-a", ChatMessage("user", "go"), emptyList()) {} }
        val toolMessage = model.requests.last().messages.last()
        assertEquals("tool", toolMessage.role)
        return JSONObject(toolMessage.content)
    }

    @Test
    fun `calendar tools declare read and write capabilities`() {
        val fake = FakeCalendarGateway()
        assertEquals(Capability.CALENDAR_READ, CalendarListTool(fake).capability)
        assertEquals(Capability.CALENDAR_READ, CalendarEventsTool(fake).capability)
        assertEquals(Capability.CALENDAR_WRITE, CalendarCreateEventTool(fake).capability)
        assertEquals(Capability.CALENDAR_WRITE, CalendarUpdateEventTool(fake).capability)
        assertEquals(Capability.CALENDAR_WRITE, CalendarDeleteEventTool(fake).capability)
        assertEquals(Capability.CALENDAR_READ, PolicyGate.capabilityForToolName("calendar_events"))
        assertEquals(Capability.CALENDAR_WRITE, PolicyGate.capabilityForToolName("calendar_create_event"))
        assertEquals(5, calendarTools(fake, clock, utc).size)
    }

    @Test
    fun `runtime permission request flow grants when user allows and fails clearly when denied`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val permissions = AndroidCalendarPermissions(app)
        assertFalse(permissions.hasRead())
        val requested = mutableListOf<List<String>>()
        permissions.requester = object : CalendarPermissionRequester {
            override suspend fun request(permissions: List<String>): Boolean {
                requested += permissions
                shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                return true
            }
        }
        assertTrue(permissions.request(read = true, write = true))
        assertTrue(permissions.hasRead())
        assertTrue(permissions.hasWrite())
        assertEquals(listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), requested.single())

        val fake = FakeCalendarGateway().apply { readGranted = false }
        val denied = call(CalendarListTool(fake))
        assertTrue(denied.has("error"))
        assertTrue(denied.getString("error").contains("permission", ignoreCase = true))
        assertEquals(listOf(true to false), fake.requests)

        fake.grantOnRequest = true
        val allowed = call(CalendarListTool(fake))
        assertFalse(allowed.has("error"))
        assertEquals(1, allowed.getInt("count"))
    }

    @Test
    fun `create event uses per-event color when provider supports it`() {
        val fake = FakeCalendarGateway(supportsColors = true)
        val args = JSONObject()
            .put("title", "Math exam")
            .put("start", "2026-12-24T09:00:00Z")
            .put("end", "2026-12-24T11:00:00Z")
            .put("color", "red")
            .put("colorGroup", "Exams")

        val result = call(CalendarCreateEventTool(fake, clock, utc), args)

        assertFalse(result.has("error"))
        assertTrue(result.getBoolean("created"))
        assertEquals("event_color", result.getString("colorMechanism"))
        assertEquals("#D32F2F", result.getString("color"))
        assertEquals(1L, result.getLong("calendarId"))
        assertTrue(fake.colorGroupCalls.isEmpty())
        assertEquals(CalendarColors.parse("red"), fake.events.values.single().eventColor)
    }

    @Test
    fun `create event falls back to dedicated color-group calendar and reports mechanism`() {
        val fake = FakeCalendarGateway(supportsColors = false)
        val args = JSONObject()
            .put("title", "Math exam")
            .put("start", "2026-12-24T09:00:00Z")
            .put("end", "2026-12-24T11:00:00Z")
            .put("color", "red")
            .put("colorGroup", "Exams")

        val result = call(CalendarCreateEventTool(fake, clock, utc), args)

        assertFalse(result.has("error"))
        assertTrue(result.getBoolean("created"))
        assertEquals("color_group_calendar", result.getString("colorMechanism"))
        assertEquals(listOf("Exams" to CalendarColors.parse("red")), fake.colorGroupCalls)
        val group = fake.calendars.single { it.displayName == "Exams" }
        assertEquals(group.id, result.getLong("calendarId"))
        assertEquals("#D32F2F", result.getString("calendarColor"))
        assertTrue(result.getString("colorNote").contains("Exams"))
        val saved = fake.events.values.single()
        assertEquals(group.id, saved.calendarId)
        assertNull(saved.eventColor)
    }

    @Test
    fun `update event preserves fields and moves it to color-group calendar on fallback`() {
        val fake = FakeCalendarGateway(supportsColors = false)
        val eventId = fake.insertEvent(
            1L,
            CalendarEventInput(
                title = "Quiz",
                startMillis = fixedInstant.toEpochMilli(),
                endMillis = fixedInstant.toEpochMilli() + 3_600_000L,
            ),
            null,
        )
        val args = JSONObject()
            .put("eventId", eventId)
            .put("title", "Pop quiz")
            .put("color", "green")
            .put("colorGroup", "Quizzes")

        val result = call(CalendarUpdateEventTool(fake, clock, utc), args)

        assertFalse(result.has("error"))
        assertTrue(result.getBoolean("updated"))
        assertEquals("color_group_calendar", result.getString("colorMechanism"))
        val group = fake.calendars.single { it.displayName == "Quizzes" }
        assertEquals(group.id, result.getLong("calendarId"))
        val saved = fake.events.getValue(eventId)
        assertEquals("Pop quiz", saved.title)
        assertEquals(group.id, saved.calendarId)
        assertEquals(CalendarColors.parse("green"), fake.calendars.single { it.id == group.id }.color)
    }

    @Test
    fun `update event falls back to delete and reinsert when provider ignores calendar id changes`() {
        val fake = FakeCalendarGateway(supportsColors = false).apply { honorsCalendarMoves = false }
        val originalId = fake.insertEvent(
            1L,
            CalendarEventInput(
                title = "Quiz",
                startMillis = fixedInstant.toEpochMilli(),
                endMillis = fixedInstant.toEpochMilli() + 3_600_000L,
            ),
            null,
        )
        val args = JSONObject()
            .put("eventId", originalId)
            .put("title", "Pop quiz")
            .put("color", "green")
            .put("colorGroup", "Quizzes")

        val result = call(CalendarUpdateEventTool(fake, clock, utc), args)

        assertFalse(result.has("error"))
        assertTrue(result.getBoolean("updated"))
        assertEquals("color_group_calendar", result.getString("colorMechanism"))
        val group = fake.calendars.single { it.displayName == "Quizzes" }
        val movedId = result.getLong("eventId")
        assertTrue(movedId != originalId)
        assertEquals(originalId, result.getLong("previousEventId"))
        assertEquals(group.id, result.getLong("calendarId"))
        assertEquals("#388E3C", result.getString("calendarColor"))
        assertNull(fake.events[originalId])
        val saved = fake.events.getValue(movedId)
        assertEquals("Pop quiz", saved.title)
        assertEquals(group.id, saved.calendarId)
        assertEquals(CalendarColors.parse("green"), fake.calendars.single { it.id == group.id }.color)
    }

    @Test
    fun `color group fallback does not repaint an existing calendar from another account`() {
        val fake = FakeCalendarGateway(supportsColors = false)
        val foreignColor = requireNotNull(CalendarColors.parse("green"))
        fake.calendars += CalendarInfo(
            id = 50L,
            displayName = "Exams",
            accountName = "me@example.com",
            accountType = "com.google",
            ownerAccount = "me@example.com",
            color = foreignColor,
            accessLevel = 700,
            visible = true,
            writable = true,
        )
        val args = JSONObject()
            .put("title", "Math exam")
            .put("start", "2026-12-24T09:00:00Z")
            .put("end", "2026-12-24T11:00:00Z")
            .put("calendarId", 1L)
            .put("color", "red")
            .put("colorGroup", "Exams")

        val result = call(CalendarCreateEventTool(fake, clock, utc), args)

        assertFalse(result.has("error"))
        assertEquals("color_group_calendar", result.getString("colorMechanism"))
        val groupId = result.getLong("calendarId")
        assertTrue(groupId != 50L)
        val foreign = fake.calendars.single { it.id == 50L }
        assertEquals(foreignColor, foreign.color)
        val group = fake.calendars.single { it.id == groupId }
        assertEquals("Exams", group.displayName)
        assertEquals("Strawberry", group.accountName)
        assertEquals(CalendarColors.parse("red"), group.color)
        assertEquals(group.id, fake.events.values.single().calendarId)
    }

    @Test
    fun `events list range and delete work`() {
        val fake = FakeCalendarGateway(supportsColors = true)
        val created = call(
            CalendarCreateEventTool(fake, clock, utc),
            JSONObject()
                .put("title", "Lecture")
                .put("start", "2026-12-23T10:00:00Z")
                .put("end", "2026-12-23T11:00:00Z")
                .put("location", "Room 4"),
        )
        assertFalse(created.has("error"))
        val eventId = created.getLong("eventId")

        val listed = call(
            CalendarEventsTool(fake, clock, utc),
            JSONObject().put("query", "room"),
        )
        assertFalse(listed.has("error"))
        assertEquals(1, listed.getInt("count"))
        assertEquals("Lecture", listed.getJSONArray("events").getJSONObject(0).getString("title"))

        val deleted = call(CalendarDeleteEventTool(fake), JSONObject().put("eventId", eventId))
        assertFalse(deleted.has("error"))
        assertTrue(deleted.getBoolean("deleted"))
        assertTrue(fake.events.isEmpty())
    }

    @Test
    fun `calendar write is gated by calendar_write approval and executes after Allow once`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val approvals = ApprovalStore(app)
        val agent = agents.create("Calendar", "Manages events.", "Add exams from memory.")
        val thread = store.mainThread(agent.id)
        val fake = FakeCalendarGateway(supportsColors = true)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "calendar_create_event",
                JSONObject()
                    .put("title", "Final exam")
                    .put("start", "2026-12-24T09:00:00Z")
                    .put("end", "2026-12-24T11:00:00Z")
                    .put("color", "red"),
                id = "call_cal",
            ),
            ScriptedModel.Step.Answer("Exam added."),
        )
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            toolFactory = { _, _, _ -> calendarTools(fake, clock, utc) },
            approvalStore = approvals,
            clock = clock,
            zone = ZoneOffset.UTC,
        )

        val parked = runner.run(thread.id, "add my exam to the calendar")

        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals("calendar_write", approval.capability)
        assertEquals(
            listOf("Allow once", "Always allow for Calendar", Approval.OPTION_CANCEL),
            approval.options,
        )
        assertTrue(fake.events.isEmpty())

        approvals.answer(approval.id, Approval.OPTION_ALLOW_ONCE, clock.millis())
        val resumed = runner.resumeApproval(approval.id)

        assertEquals("Exam added.", resumed.answers.single().content)
        assertEquals(1, fake.events.size)
        assertEquals("Final exam", fake.events.values.single().title)
        assertEquals(ApprovalStatus.ANSWERED, approvals.get(approval.id)!!.status)
    }
}
