package ai.strawberry

import android.app.Application
import androidx.work.Configuration

/** Application-level shared graph for the activity, background workers, and notifications. */
class StrawberryApp : Application(), Configuration.Provider {

    lateinit var container: AppContainer

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        runCatching { container.approvalManager.expireOverdue() }
        container.scheduleApprovalCleanup()
        container.scheduleMemorySweep()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(container.workerFactory)
            .build()
}
