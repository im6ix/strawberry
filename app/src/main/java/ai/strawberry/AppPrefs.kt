package ai.strawberry

import ai.strawberry.net.ModelCatalog
import ai.strawberry.ui.theme.ThemeMode
import android.content.SharedPreferences
import java.util.UUID

/** Non-secret preference keys and accessors shared by the activity and view models. */
object AppPrefs {
    const val FILE = "strawberry"
    const val DISPLAY_NAME = "display_name"
    const val DEFAULT_MODEL = "default_model"
    const val OPENCODE_SESSION = "opencode_session"
    const val NOTIFICATION_ASKED = "notification_asked"
    const val APPROVAL_TTL_HOURS = "approval_ttl_hours"
    const val THEME_MODE = "theme_mode"
    const val DEFAULT_APPROVAL_TTL_HOURS = 24L

    fun displayName(prefs: SharedPreferences): String =
        prefs.getString(DISPLAY_NAME, "").orEmpty()

    fun setDisplayName(prefs: SharedPreferences, name: String) {
        prefs.edit().putString(DISPLAY_NAME, name).apply()
    }

    fun defaultModel(prefs: SharedPreferences): String =
        prefs.getString(DEFAULT_MODEL, null) ?: ModelCatalog.defaultId

    fun setDefaultModel(prefs: SharedPreferences, id: String) {
        prefs.edit().putString(DEFAULT_MODEL, id).apply()
    }

    fun notificationPermissionAsked(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(NOTIFICATION_ASKED, false)

    fun setNotificationPermissionAsked(prefs: SharedPreferences) {
        prefs.edit().putBoolean(NOTIFICATION_ASKED, true).apply()
    }

    fun approvalTtlHours(prefs: SharedPreferences): Long {
        val stored = prefs.all[APPROVAL_TTL_HOURS]
        val hours = when (stored) {
            is Number -> stored.toLong()
            is String -> stored.trim().toLongOrNull()
            else -> null
        }
        return hours?.takeIf { it > 0L } ?: DEFAULT_APPROVAL_TTL_HOURS
    }

    fun approvalTtlMillis(prefs: SharedPreferences): Long =
        approvalTtlHours(prefs) * 60L * 60L * 1000L

    fun setApprovalTtlHours(prefs: SharedPreferences, hours: Long) {
        val clean = hours.takeIf { it > 0L } ?: DEFAULT_APPROVAL_TTL_HOURS
        prefs.edit().putLong(APPROVAL_TTL_HOURS, clean).apply()
    }

    fun themeMode(prefs: SharedPreferences): ThemeMode {
        val stored = prefs.getString(THEME_MODE, null) ?: return ThemeMode.Dark
        return ThemeMode.entries.firstOrNull { it.name.equals(stored, ignoreCase = true) } ?: ThemeMode.Dark
    }

    fun setThemeMode(prefs: SharedPreferences, mode: ThemeMode) {
        prefs.edit().putString(THEME_MODE, mode.name).apply()
    }

    /** Stable per-install session id; the zen gateway routes by it and 400s without it. */
    fun sessionId(prefs: SharedPreferences): String {
        prefs.getString(OPENCODE_SESSION, null)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(OPENCODE_SESSION, id).apply()
        return id
    }
}
