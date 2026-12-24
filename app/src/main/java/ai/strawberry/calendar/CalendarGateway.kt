package ai.strawberry.calendar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

/** Asks the foreground activity for Android runtime calendar permissions. */
interface CalendarPermissionRequester {
    suspend fun request(permissions: List<String>): Boolean
}

/** Runtime calendar permission access used by both foreground tools and background workers. */
interface CalendarPermissions {
    fun hasRead(): Boolean
    fun hasWrite(): Boolean
    suspend fun request(read: Boolean, write: Boolean): Boolean
}

class AndroidCalendarPermissions(context: Context) : CalendarPermissions {

    private val appContext = context.applicationContext

    /** Set by the foreground activity; null in background workers so tools fail with a clear message. */
    @Volatile
    var requester: CalendarPermissionRequester? = null

    override fun hasRead(): Boolean = granted(Manifest.permission.READ_CALENDAR)

    override fun hasWrite(): Boolean = granted(Manifest.permission.WRITE_CALENDAR)

    override suspend fun request(read: Boolean, write: Boolean): Boolean {
        val missing = buildList {
            if (read && !hasRead()) add(Manifest.permission.READ_CALENDAR)
            if (write && !hasWrite()) add(Manifest.permission.WRITE_CALENDAR)
        }
        if (missing.isEmpty()) return true
        val asker = requester ?: return false
        asker.request(missing)
        return (!read || hasRead()) && (!write || hasWrite())
    }

    private fun granted(permission: String): Boolean =
        appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}

data class CalendarInfo(
    val id: Long,
    val displayName: String,
    val accountName: String?,
    val accountType: String?,
    val ownerAccount: String?,
    val color: Int?,
    val accessLevel: Int,
    val visible: Boolean,
    val writable: Boolean,
)

data class CalendarEvent(
    val id: Long,
    val calendarId: Long,
    val calendarName: String?,
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    val location: String?,
    val description: String?,
    val eventColor: Int?,
    val calendarColor: Int?,
    val timeZone: String?,
)

data class CalendarEventInput(
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean = false,
    val location: String? = null,
    val description: String? = null,
    val timeZone: String? = null,
)

/**
 * Device calendar boundary. Implementations wrap Android CalendarContract; tests can supply
 * an in-memory fake. Per-event color support is queried so the tools can fall back to
 * dedicated color-group calendars when a provider ignores event colors.
 */
interface CalendarGateway {
    fun hasReadPermission(): Boolean
    fun hasWritePermission(): Boolean
    suspend fun requestPermissions(read: Boolean, write: Boolean): Boolean

    fun listCalendars(): List<CalendarInfo>
    fun listEvents(
        calendarId: Long?,
        startMillis: Long,
        endMillis: Long,
        query: String?,
    ): List<CalendarEvent>

    fun getEvent(eventId: Long): CalendarEvent?
    fun insertEvent(calendarId: Long, input: CalendarEventInput, eventColor: Int?): Long
    fun updateEvent(eventId: Long, calendarId: Long, input: CalendarEventInput, eventColor: Int?): Boolean
    fun deleteEvent(eventId: Long): Boolean

    /** True only when an on-device probe verified the provider stores and returns per-event colors. */
    fun supportsEventColors(): Boolean

    /** Finds a writable calendar with [name] and [color], creating one when needed. */
    fun findOrCreateColorGroupCalendar(name: String, color: Int): Long
}

/** Named/hex color helpers shared by the calendar tools. */
object CalendarColors {
    private val named: Map<String, Int> = mapOf(
        "red" to 0xFFD32F2F.toInt(),
        "darkred" to 0xFFB71C1C.toInt(),
        "orange" to 0xFFF57C00.toInt(),
        "yellow" to 0xFFFBC02D.toInt(),
        "green" to 0xFF388E3C.toInt(),
        "darkgreen" to 0xFF1B5E20.toInt(),
        "teal" to 0xFF00796B.toInt(),
        "cyan" to 0xFF0097A7.toInt(),
        "blue" to 0xFF1976D2.toInt(),
        "navy" to 0xFF0D47A1.toInt(),
        "purple" to 0xFF7B1FA2.toInt(),
        "pink" to 0xFFD81B60.toInt(),
        "magenta" to 0xFFC2185B.toInt(),
        "gray" to 0xFF757575.toInt(),
        "grey" to 0xFF757575.toInt(),
        "black" to 0xFF000000.toInt(),
        "white" to 0xFFFFFFFF.toInt(),
    )

    fun parse(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        named[text.lowercase()]?.let { return it }
        val hex = text.removePrefix("#")
        if (!hex.matches(Regex("[0-9A-Fa-f]{6,8}"))) return null
        val value = hex.toLongOrNull(16) ?: return null
        return when (hex.length) {
            6 -> (0xFF000000L or value).toInt()
            8 -> value.toInt()
            else -> null
        }
    }

    fun format(color: Int): String = "#%06X".format(color and 0xFFFFFF)

    fun label(color: Int): String =
        named.entries.firstOrNull { it.value == color }?.key
            ?.replaceFirstChar { it.uppercase() }
            ?: format(color)
}
