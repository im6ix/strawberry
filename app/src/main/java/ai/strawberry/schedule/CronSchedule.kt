package ai.strawberry.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Standard 5-field cron schedule (minute hour day-of-month month day-of-week) evaluated in an
 * explicit IANA timezone. Field matching uses bit sets and next-run search is bounded to 8 years
 * so impossible dates return null instead of looping forever.
 */
class CronSchedule private constructor(
    val expression: String,
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val daysOfMonth: Set<Int>,
    private val months: Set<Int>,
    private val daysOfWeek: Set<Int>,
    private val domWildcard: Boolean,
    private val dowWildcard: Boolean,
) {

    /**
     * Next instant strictly after [after] whose local wall time matches, or null when no
     * occurrence exists within [SEARCH_YEARS]. Nonexistent wall times (spring-forward gaps)
     * resolve forward to the shifted instant; ambiguous wall times (fall-back folds) are skipped
     * so each matching local date yields at most one occurrence.
     */
    fun nextAfter(after: Instant, zone: ZoneId): Instant? {
        val startDate = after.atZone(zone).toLocalDate()
        val endDate = startDate.plusYears(SEARCH_YEARS.toLong())
        val sortedHours = hours.sorted()
        val sortedMinutes = minutes.sorted()
        var date = startDate
        while (!date.isAfter(endDate)) {
            if (matchesDate(date)) {
                for (hour in sortedHours) {
                    for (minute in sortedMinutes) {
                        val local = LocalDateTime.of(date, LocalTime.of(hour, minute))
                        val validOffsets = zone.rules.getValidOffsets(local)
                        // Overlap: the same wall time exists twice; skip it entirely.
                        if (validOffsets.size == 2) continue
                        val instant = local.atZone(zone).toInstant()
                        if (instant.isAfter(after)) return instant
                    }
                }
            }
            date = date.plusDays(1)
        }
        return null
    }

    private fun matchesDate(date: LocalDate): Boolean {
        if (date.monthValue !in months) return false
        val domMatch = date.dayOfMonth in daysOfMonth
        val dowMatch = (date.dayOfWeek.value % 7) in daysOfWeek
        return when {
            domWildcard && dowWildcard -> true
            domWildcard -> dowMatch
            dowWildcard -> domMatch
            else -> domMatch || dowMatch
        }
    }

    companion object {
        private const val SEARCH_YEARS = 8

        fun parse(expression: String): CronSchedule {
            val fields = expression.trim().split(Regex("\\s+"))
            require(fields.size == 5 && expression.isNotBlank()) {
                "cron expression must have 5 fields: minute hour day-of-month month day-of-week"
            }
            val minutes = parseField(fields[0], 0, 59, "minute")
            val hours = parseField(fields[1], 0, 23, "hour")
            val daysOfMonth = parseField(fields[2], 1, 31, "day-of-month")
            val months = parseField(fields[3], 1, 12, "month")
            val daysOfWeek = parseField(fields[4], 0, 7, "day-of-week", isDayOfWeek = true)
            require(daysOfWeek.isNotEmpty()) { "day-of-week has no values" }
            return CronSchedule(
                expression = expression,
                minutes = minutes,
                hours = hours,
                daysOfMonth = daysOfMonth,
                months = months,
                daysOfWeek = daysOfWeek,
                domWildcard = fields[2] == "*",
                dowWildcard = fields[4] == "*",
            )
        }

        private fun parseField(
            field: String,
            min: Int,
            max: Int,
            name: String,
            isDayOfWeek: Boolean = false,
        ): Set<Int> {
            require(field.isNotEmpty()) { "$name field is empty" }
            val values = sortedSetOf<Int>()
            for (part in field.split(",")) {
                require(part.isNotEmpty()) { "empty list item in $name" }
                val slashParts = part.split("/")
                require(slashParts.size <= 2) { "malformed step in $name: $part" }
                val base = slashParts[0]
                val step = if (slashParts.size == 2) {
                    parseNumber(slashParts[1], name).also { require(it > 0) { "step must be positive in $name" } }
                } else {
                    1
                }
                val range = when {
                    base == "*" -> min..max
                    '-' in base -> {
                        val bounds = base.split("-")
                        require(bounds.size == 2 && bounds[0].isNotEmpty() && bounds[1].isNotEmpty()) {
                            "malformed range in $name: $part"
                        }
                        val start = parseNumber(bounds[0], name)
                        val end = parseNumber(bounds[1], name)
                        require(start in min..max && end in min..max) { "$name value out of range: $part" }
                        require(start <= end) { "reversed range in $name: $part" }
                        start..end
                    }
                    else -> {
                        val value = parseNumber(base, name)
                        require(value in min..max) { "$name value out of range: $part" }
                        if (slashParts.size == 2) value..max else value..value
                    }
                }
                var value = range.first
                while (value <= range.last) {
                    values += if (isDayOfWeek && value == 7) 0 else value
                    value += step
                }
            }
            require(values.isNotEmpty()) { "$name has no values" }
            return values
        }

        private fun parseNumber(text: String, name: String): Int {
            require(text.isNotEmpty() && text.all { it.isDigit() }) { "invalid $name value: $text" }
            return text.toIntOrNull() ?: throw IllegalArgumentException("invalid $name value: $text")
        }
    }
}
