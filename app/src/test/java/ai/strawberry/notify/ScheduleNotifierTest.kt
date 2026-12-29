package ai.strawberry.notify

import ai.strawberry.MainActivity
import ai.strawberry.store.AgentStore
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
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
        manager.createNotificationChannel(
            NotificationChannel(
                "scheduled_updates",
                "Scheduled updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val notifier = ScheduleNotifier(app, AppPresence(), AgentStore(app))

        notifier.notify(42L, null, "University updates", "Quiz moved to Friday.", 7)

        val channel = manager.getNotificationChannel(ScheduleNotifier.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals("Scheduled updates", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertNull(manager.getNotificationChannel("scheduled_updates"))
        val posted = shadowOf(manager).getNotification(7)
        assertNotNull(posted)
        assertEquals("University updates", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Quiz moved to Friday.", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.PRIORITY_HIGH, posted.priority)
        val saved = shadowOf(posted.contentIntent).savedIntent
        assertEquals(42L, saved.getLongExtra(ScheduleNotifier.EXTRA_CHAT_ID, -1L))
        assertEquals(MainActivity::class.java.name, saved.component?.className)
        assertTrue(saved.flags and android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test
    fun `presence suppresses only the exact active chat`() {
        val presence = AppPresence()
        val notifier = ScheduleNotifier(app, presence, AgentStore(app))
        presence.setForeground(true)
        presence.setActiveChat(42L)

        notifier.notify(42L, null, "T", "quiet", 1)
        assertNull(shadowOf(manager).getNotification(1))

        notifier.notify(99L, null, "T", "other chat", 2)
        assertNotNull(shadowOf(manager).getNotification(2))
    }

    @Test
    fun `cancelAll clears posted scheduled notifications`() {
        val notifier = ScheduleNotifier(app, AppPresence(), AgentStore(app))
        notifier.notify(42L, null, "T", "body", 8)
        assertNotNull(shadowOf(manager).getNotification(8))

        notifier.cancelAll()

        assertNull(shadowOf(manager).getNotification(8))
    }

    @Test
    fun `denied permission skips notification without crashing`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifier = ScheduleNotifier(app, AppPresence(), AgentStore(app))

        notifier.notify(42L, null, "T", "body", 3)

        assertNull(shadowOf(manager).getNotification(3))
    }

    @Test
    fun `agent notification shows agent name subtext and avatar`() {
        val agents = AgentStore(app)
        val strawberry = agents.strawberry()
        val notifier = ScheduleNotifier(app, AppPresence(), agents)

        notifier.notify(42L, strawberry.id, "University updates", "Quiz moved to Friday.", 7)

        val posted = shadowOf(manager).getNotification(7)
        assertNotNull(posted)
        assertEquals("Strawberry", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(
            "University updates",
            posted.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString(),
        )
        assertEquals(
            "Quiz moved to Friday.",
            posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertNotNull(posted.getLargeIcon())
    }

    @Test
    fun `approval notification uses high importance channel and removes legacy channel`() {
        manager.createNotificationChannel(
            NotificationChannel(
                "approvals",
                "Approvals",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val agents = AgentStore(app)
        val strawberry = agents.strawberry()
        val notifier = ScheduleNotifier(app, AppPresence(), agents)

        notifier.notifyApproval(
            42L,
            9L,
            "Strawberry needs sign-in",
            "Finish sign-in in the browser.",
            strawberry.id,
        )

        val channel = manager.getNotificationChannel(ScheduleNotifier.APPROVAL_CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertNull(manager.getNotificationChannel("approvals"))
        val posted = shadowOf(manager).getNotification(0x40000000 + 9)
        assertNotNull(posted)
        assertEquals("Strawberry needs sign-in", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(
            "Finish sign-in in the browser.",
            posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertNotNull(posted.getLargeIcon())
        assertEquals(Notification.PRIORITY_HIGH, posted.priority)
    }
}
