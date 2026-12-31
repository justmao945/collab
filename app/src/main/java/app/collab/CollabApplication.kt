package app.collab

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.collab.session.BackgroundWork

class CollabApplication : Application(), Application.ActivityLifecycleCallbacks {
    lateinit var container: AppContainer
        private set

    private var resumedActivities = 0

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
        container = AppContainer(this)
        BackgroundWork.ensureScheduled(this)
    }

    override fun onActivityResumed(activity: Activity) {
        resumedActivities++
        container.setAppForeground(resumedActivities > 0)
    }

    override fun onActivityPaused(activity: Activity) {
        resumedActivities = (resumedActivities - 1).coerceAtLeast(0)
        container.setAppForeground(resumedActivities > 0)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
