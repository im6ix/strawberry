package ai.strawberry

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.settings.FakeKeyProvider
import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppContainerTest {

    private lateinit var scheduler: FakeScheduleScheduler
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
        scheduler = FakeScheduleScheduler()
        container = AppContainer(
            context = app,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduler,
            modelFactory = { _, _ -> ScriptedModel() },
        )
    }

    @Test
    fun `clearSchedules clears store and cancels all scheduler work`() {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container.notifier.notify(1L, "Uni", "Update", 11)
        assertEquals(
            1,
            org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.size,
        )
        container.scheduleStore.create(
            chatId = 1L,
            title = "Uni",
            prompt = "Check uni",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
        )
        assertTrue(container.scheduleStore.list().isNotEmpty())

        container.clearSchedules()

        assertTrue(container.scheduleStore.list().isEmpty())
        assertEquals(1, scheduler.cancelAllCount)
        assertTrue(
            org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.isEmpty(),
        )
    }

    @Test
    fun `foreground schedule tools are the five management tools`() {
        assertEquals(
            setOf(
                "schedule_create",
                "schedule_list",
                "schedule_update",
                "schedule_pause",
                "schedule_cancel",
            ),
            container.foregroundScheduleTools().map { it.name }.toSet(),
        )
    }
}
