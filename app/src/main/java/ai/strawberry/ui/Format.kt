package ai.strawberry.ui

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Compact relative label for the conversation list: now / 2m ago / 21:14 / Yesterday / Mon / Aug 3. */
fun relativeTime(time: Long, now: Long = System.currentTimeMillis()): String {
    val diff = now - time
    val nowCalendar = Calendar.getInstance().apply { timeInMillis = now }
    val timeCalendar = Calendar.getInstance().apply { timeInMillis = time }
    val yesterday = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, -1)
    }
    return when {
        diff < 60_000 -> "now"
        diff < 3_600_000 -> "${diff / 60_000}m ago"
        nowCalendar.isSameDayAs(timeCalendar) ->
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(time))
        yesterday.isSameDayAs(timeCalendar) -> "Yesterday"
        diff < 604_800_000 -> SimpleDateFormat("EEE", Locale.getDefault()).format(Date(time))
        else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(time))
    }
}

private fun Calendar.isSameDayAs(other: Calendar): Boolean =
    get(Calendar.ERA) == other.get(Calendar.ERA) &&
        get(Calendar.YEAR) == other.get(Calendar.YEAR) &&
        get(Calendar.DAY_OF_YEAR) == other.get(Calendar.DAY_OF_YEAR)

/** Clock label used by the in-chat separators, e.g. 8:19PM. */
fun clockTime(time: Long): String =
    SimpleDateFormat("h:mma", Locale.US).format(Date(time)).replace("AM", "AM").replace("PM", "PM")

/** Compact token counts: 999 / 12.4k / 1.05M. */
fun formatCount(value: Long): String = when {
    value < 1_000 -> value.toString()
    value < 1_000_000 -> String.format(Locale.US, "%.1fk", value / 1_000.0)
    else -> String.format(Locale.US, "%.2fM", value / 1_000_000.0)
}

/** Compact host label for a URL; blank values render as about:blank. */
fun hostOf(url: String): String {
    if (url.isBlank()) return "about:blank"
    return runCatching { java.net.URI(url).host }.getOrNull() ?: url
}

/** Strips the most common markdown markers for list previews. */
fun plainText(input: String): String {
    var s = input
    s = s.replace(Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
    s = s.replace("**", "").replace("__", "").replace("`", "").replace("~~", "")
    s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
    s = s.replace(Regex("\\s+"), " ")
    return s.trim()
}
