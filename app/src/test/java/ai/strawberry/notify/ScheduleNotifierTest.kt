package ai.strawberry.notify

import ai.strawberry.MainActivity
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleNotifierTest {

    private lateinit var app: Application
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `notify creates channel posts notification and deep links chat id`() {
        val notifier = ScheduleNotifier(app, AppPresence())

        notifier.notify(42L, "University updates", "Quiz moved to Friday.", 7)

        val channel = manager.getNotificationChannel(ScheduleNotifier.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals("Scheduled updates", channel.name.toString())
        val posted = shadowOf(manager).getNotification(7)
        assertNotNull(posted)
        assertEquals("University updates", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Quiz moved to Friday.", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val saved = shadowOf(posted.contentIntent).savedIntent
        assertEquals(42L, saved.getLongExtra(ScheduleNotifier.EXTRA_CHAT_ID, -1L))
        assertEquals(MainActivity::class.java.name, saved.component?.className)
        assertTrue(saved.flags and android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test
    fun `presence suppresses only the exact active chat`() {
        val presence = AppPresence()
        val notifier = ScheduleNotifier(app, presence)
        presence.setForeground(true)
        presence.setActiveChat(42L)

        notifier.notify(42L, "T", "quiet", 1)
        assertNull(shadowOf(manager).getNotification(1))

        notifier.notify(99L, "T", "other chat", 2)
        assertNotNull(shadowOf(manager).getNotification(2))
    }

    @Test
    fun `cancelAll clears posted scheduled notifications`() {
        val notifier = ScheduleNotifier(app, AppPresence())
        notifier.notify(42L, "T", "body", 8)
        assertNotNull(shadowOf(manager).getNotification(8))

        notifier.cancelAll()

        assertNull(shadowOf(manager).getNotification(8))
    }

    @Test
    fun `denied permission skips notification without crashing`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifier = ScheduleNotifier(app, AppPresence())

        notifier.notify(42L, "T", "body", 3)

        assertNull(shadowOf(manager).getNotification(3))
    }
}
