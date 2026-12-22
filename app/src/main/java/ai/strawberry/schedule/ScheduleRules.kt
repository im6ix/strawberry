package ai.strawberry.schedule

import java.net.URI
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

/** Validation and time helpers shared by the schedule tools. */
object ScheduleRules {

    /** An http(s) URL with a host; returns the input unchanged when valid, else null. */
    fun parseUrl(value: String): String? {
        if (value.isBlank()) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return value
    }

    /**
     * Parses a verified baseline observation object. Null input means no baseline. Throws
     * [IllegalArgumentException] on invalid fields; checkedAt is filled by the caller.
     */
    fun parseObservationJson(json: JSONObject?): Observation? {
        if (json == null) return null
        val status = requireString(json, "status")
        require(status.equals("verified", ignoreCase = true)) {
            "baseline observation status must be verified"
        }
        val sourceUrl = requireString(json, "sourceUrl")
        require(parseUrl(sourceUrl) != null) { "baseline observation sourceUrl must be an http(s) URL" }
        val value = requireString(json, "value")
        val summary = requireString(json, "summary")
        return Observation(ObservationStatus.VERIFIED, sourceUrl, value, summary, 0L)
    }

    /**
     * Validates timing fields and returns the next run epoch millis. Throws
     * [IllegalArgumentException] for invalid timing, timezone, or no upcoming occurrence.
     */
    fun requireNextRun(
        kind: ScheduleKind,
        cron: String?,
        runAt: Long?,
        timeZone: String,
        now: Long,
    ): Long? {
        val zone = zone(timeZone)
        return when (kind) {
            ScheduleKind.ONCE -> {
                require(runAt != null) { "runAt is required for a one-time schedule" }
                require(runAt > now) { "runAt must be in the future" }
                runAt
            }
            ScheduleKind.RECURRING -> {
                require(!cron.isNullOrBlank()) { "cron is required for a recurring schedule" }
                val parsed = try {
                    CronSchedule.parse(cron)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("invalid cron: ${e.message}", e)
                }
                val next = parsed.nextAfter(Instant.ofEpochMilli(now), zone)
                require(next != null) { "cron has no upcoming run" }
                next.toEpochMilli()
            }
        }
    }

    fun zone(id: String): ZoneId {
        require(id.isNotBlank()) { "timeZone must not be blank" }
        return try {
            ZoneId.of(id.trim())
        } catch (e: DateTimeException) {
            throw IllegalArgumentException("invalid timeZone: $id", e)
        }
    }

    private fun requireString(json: JSONObject, key: String): String {
        require(json.has(key) && !json.isNull(key)) { "$key is required" }
        val raw = json.opt(key)
        require(raw is String) { "$key must be a string" }
        val text = raw.trim()
        require(text.isNotEmpty()) { "$key must not be blank" }
        return text
    }
}
