package ai.strawberry.schedule

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleStoreTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
    }

    @Test
    fun `create round trips baseline and persists across reopen`() {
        val store = ScheduleStore(app)
        val baseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", checkedAt = 100)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "Europe/Berlin", ScheduleMode.MONITOR, "model-a", 200, baseline, now = 100,
        )
        assertEquals(s, ScheduleStore(app).get(s.id))
        assertEquals(ObservationStatus.VERIFIED, ScheduleStore(app).get(s.id)!!.baseline!!.status)
        assertEquals("q1", s.baseline!!.value)
        assertEquals(1, s.revision)
        assertTrue(s.enabled)
        assertNull(s.completedAt)
    }

    @Test
    fun `unavailable never overwrites verified baseline and observations are one per run`() {
        val store = ScheduleStore(app)
        val baseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", checkedAt = 100)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "Europe/Berlin", ScheduleMode.MONITOR, "model-a", 200, baseline, now = 100,
        )
        val run1 = store.startRun(s.id, 1, 200, now = 200)
        assertEquals(RunStatus.RUNNING, run1.status)
        assertEquals(200, run1.startedAt)
        assertNull(run1.finishedAt)
        assertEquals(run1, store.activeRun(s.id))

        val changed = Observation(ObservationStatus.VERIFIED, "https://u.example", "q2", "Quiz 2", checkedAt = 250)
        assertTrue(store.recordObservation(run1.id, s.id, changed, now = 300))
        assertEquals(changed, store.getRun(run1.id)!!.observation)
        assertEquals(changed, store.get(s.id)!!.baseline)
        assertFalse(store.recordObservation(run1.id, s.id, changed, now = 301))
        assertEquals(changed, store.get(s.id)!!.baseline)

        store.finishRun(run1.id, RunStatus.SUCCEEDED, now = 350)
        assertNull(store.activeRun(s.id))
        val run2 = store.startRun(s.id, 1, 500, now = 400)
        val unavailable = Observation(ObservationStatus.UNAVAILABLE, "https://u.example", null, "Portal down", checkedAt = 450)
        assertTrue(store.recordObservation(run2.id, s.id, unavailable, now = 460))
        assertEquals(unavailable, store.getRun(run2.id)!!.observation)
        assertEquals(changed, store.get(s.id)!!.baseline)
        assertEquals(ObservationStatus.VERIFIED, store.get(s.id)!!.baseline!!.status)
    }

    @Test
    fun `advanceSchedule is revision guarded and skip runs are recorded`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "Europe/Berlin", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )

        assertNull(store.advanceSchedule(s.id, 2, 500, enabled = true, completedAt = null, now = 300))
        assertEquals(200L, store.get(s.id)!!.nextRunAt)

        val advanced = store.advanceSchedule(s.id, 1, 500, enabled = true, completedAt = null, now = 300)
        assertEquals(500L, advanced!!.nextRunAt)
        assertEquals(300L, advanced.updatedAt)

        val skipped = store.recordSkippedRun(s.id, 1, 500, now = 400)
        assertEquals(RunStatus.SKIPPED, skipped.status)
        assertEquals(400L, skipped.finishedAt)
        assertNull(store.activeRun(s.id))

        val run = store.startRun(s.id, 1, 500, now = 400)
        val done = store.finishRun(run.id, RunStatus.SUCCEEDED, now = 500)
        assertEquals(RunStatus.SUCCEEDED, done.status)
        assertEquals(500L, done.finishedAt)
        assertNull(store.activeRun(s.id))

        val completed = store.advanceSchedule(s.id, 1, null, enabled = false, completedAt = 500, now = 500)
        assertFalse(completed!!.enabled)
        assertEquals(500L, completed.completedAt)
        assertNull(completed.nextRunAt)
    }

    @Test
    fun `observation from an old revision records on the run but cannot replace newer baseline`() {
        val store = ScheduleStore(app)
        val baseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", checkedAt = 100)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.MONITOR, "model-a", 200, baseline, now = 100,
        )
        val run = store.startRun(s.id, 1, 200, now = 200)
        val newerBaseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q2", "Quiz 2", checkedAt = 250)
        store.update(store.get(s.id)!!.copy(revision = 2, baseline = newerBaseline, updatedAt = 300))

        val stale = Observation(ObservationStatus.VERIFIED, "https://u.example", "q3", "Quiz 3", checkedAt = 350)
        assertTrue(store.recordObservation(run.id, s.id, stale, now = 360))

        assertEquals(stale, store.getRun(run.id)!!.observation)
        assertEquals(newerBaseline, store.get(s.id)!!.baseline)
    }

    @Test
    fun `older parked run observation cannot replace newer same-revision baseline`() {
        val store = ScheduleStore(app)
        val baseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", checkedAt = 100)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.MONITOR, "model-a", 200, baseline, now = 100,
        )
        val oldRun = store.startRun(s.id, s.revision, 200, now = 200)
        store.finishRun(oldRun.id, RunStatus.PARKED, now = 250)
        val newRun = store.startRun(s.id, s.revision, 600, now = 600)
        val newer = Observation(ObservationStatus.VERIFIED, "https://u.example", "q2", "Quiz 2", checkedAt = 620)
        assertTrue(store.recordObservation(newRun.id, s.id, newer, now = 620))
        store.finishRun(newRun.id, RunStatus.SUCCEEDED, now = 630)

        val older = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1-old", "Quiz 1 old", checkedAt = 800)
        assertTrue(store.recordObservation(oldRun.id, s.id, older, now = 800))

        assertEquals(older, store.getRun(oldRun.id)!!.observation)
        assertEquals(newer, store.getRun(newRun.id)!!.observation)
        assertEquals(newer, store.get(s.id)!!.baseline)
    }

    @Test
    fun `latest parked run can still record observation and baseline`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.MONITOR, "model-a", 200, null, now = 100,
        )
        val run = store.startRun(s.id, s.revision, 200, now = 200)
        store.finishRun(run.id, RunStatus.PARKED, now = 250)
        val obs = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", checkedAt = 300)
        assertTrue(store.recordObservation(run.id, s.id, obs, now = 300))
        assertEquals(obs, store.getRun(run.id)!!.observation)
        assertEquals(obs, store.get(s.id)!!.baseline)
    }

    @Test
    fun `clearAll removes schedules and runs`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.ONCE, null, 200,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        store.startRun(s.id, 1, 200, now = 200)
        store.clearAll()
        assertNull(store.get(s.id))
        assertTrue(store.runs(s.id).isEmpty())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `recoverInterruptedRuns cancels stale rows from another store instance`() {
        val current = ScheduleStore(app)
        val s = current.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        val previousProcess = ScheduleStore(app)
        val stale = previousProcess.startRun(s.id, s.revision, 200, now = 200)

        assertEquals(1, current.recoverInterruptedRuns(now = 300))

        val recovered = current.getRun(stale.id)!!
        assertEquals(RunStatus.CANCELLED, recovered.status)
        assertEquals(300L, recovered.finishedAt)
        assertNull(current.activeRun(s.id))
        assertEquals(0, current.recoverInterruptedRuns(now = 301))
    }

    @Test
    fun `recoverInterruptedRuns keeps a run live in the same store instance`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        val live = store.startRun(s.id, s.revision, 200, now = 200)

        assertEquals(0, store.recoverInterruptedRuns(now = 300))
        assertEquals(RunStatus.RUNNING, store.getRun(live.id)!!.status)
    }

    @Test
    fun `finishRunAndAdvance is revision guarded and updates run and schedule together`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        val run = store.startRun(s.id, s.revision, 200, now = 200)
        store.update(s.copy(revision = 2, nextRunAt = 999, updatedAt = 250))

        assertNull(
            store.finishRunAndAdvance(
                run.id, s.id, revision = 1, status = RunStatus.SUCCEEDED, messageId = 5L, now = 300,
            ),
        )
        assertEquals(RunStatus.RUNNING, store.getRun(run.id)!!.status)
        assertEquals(999L, store.get(s.id)!!.nextRunAt)

        val s2 = store.create(
            1, "Uni 2", "Check uni", ScheduleKind.RECURRING, "* * * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        val run2 = store.startRun(s2.id, s2.revision, 200, now = 200)
        val completion = store.finishRunAndAdvance(
            run2.id, s2.id, revision = 1, status = RunStatus.SUCCEEDED, messageId = 9L, now = 300_000L,
        )!!
        assertEquals(RunStatus.SUCCEEDED, completion.run.status)
        assertEquals(9L, completion.run.messageId)
        assertEquals(360_000L, completion.schedule.nextRunAt)
        assertTrue(completion.shouldEnqueueNext)
        assertEquals(360_000L, store.get(s2.id)!!.nextRunAt)
    }

    @Test
    fun `finishRun links message id and preserves observation`() {
        val store = ScheduleStore(app)
        val s = store.create(
            1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 200, null, now = 100,
        )
        val run = store.startRun(s.id, 1, 200, now = 200)
        val obs = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz", checkedAt = 210)
        assertTrue(store.recordObservation(run.id, s.id, obs, now = 220))
        val finished = store.finishRun(run.id, RunStatus.SUCCEEDED, error = null, messageId = 42L, now = 300)
        assertEquals(42L, finished.messageId)
        assertEquals(obs, finished.observation)
        assertEquals(finished, store.getRun(run.id))
        assertEquals(finished, store.latestRun(s.id))
        assertNotNull(store.runs(s.id).singleOrNull())
    }
}
