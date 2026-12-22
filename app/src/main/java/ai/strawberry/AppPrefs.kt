package ai.strawberry

import ai.strawberry.net.ModelCatalog
import android.content.SharedPreferences
import java.util.UUID

/** Non-secret preference keys and accessors shared by the activity and view models. */
object AppPrefs {
    const val FILE = "strawberry"
    const val DISPLAY_NAME = "display_name"
    const val DEFAULT_MODEL = "default_model"
    const val OPENCODE_SESSION = "opencode_session"
    const val NOTIFICATION_ASKED = "notification_asked"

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

    /** Stable per-install session id; the zen gateway routes by it and 400s without it. */
    fun sessionId(prefs: SharedPreferences): String {
        prefs.getString(OPENCODE_SESSION, null)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(OPENCODE_SESSION, id).apply()
        return id
    }
}
