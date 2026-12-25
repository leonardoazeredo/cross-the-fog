package codes.madera.crossfog.platform

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import expo.modules.core.interfaces.ApplicationLifecycleListener
import expo.modules.core.interfaces.Package

/**
 * Has the phone listen for its watch while the app is in front, from the app's start on: the module only comes with the page.
 *
 * Expo finds this class by the end of its file's name together with the import of its interface, and skips it without a
 * word when either is missing; `listeningPackage.test.ts` looks.
 */
class ListeningPackage : Package {
  override fun createApplicationLifecycleListeners(context: Context): List<ApplicationLifecycleListener> =
    listOf(object : ApplicationLifecycleListener {
      override fun onCreate(application: Application) = startGuarded(ProcessLink.log) {
        application.registerActivityLifecycleCallbacks(OnStartedActivities(ProcessLink.of(application).listening))
      }
    })
}

/** Runs [start] as the app starts, which it must do also when this throws. */
internal inline fun startGuarded(log: (String) -> Unit, start: () -> Unit) {
  try {
    start()
  } catch (t: Throwable) {
    try {
      log("listening: ${t.javaClass.simpleName}")
    } catch (e: Throwable) {
      // the start matters more than the line
    }
  }
}

/**
 * The app is in front while it has a started activity. A dialog over it, such as a permission's, only pauses the activity.
 * One that is made again is stopped first and so leaves for a moment, which [PhoneListening] waits out. Main thread only.
 */
internal class StartedActivities(private val cameToFront: () -> Unit, private val left: () -> Unit) {
  private var count = 0

  fun started() {
    if (++count == 1) cameToFront()
  }

  fun stopped() {
    if (--count == 0) left()
  }
}

internal class OnStartedActivities(listening: PhoneListening) : Application.ActivityLifecycleCallbacks {
  private val activities = StartedActivities(listening::cameToFront, listening::left)

  override fun onActivityStarted(activity: Activity) = activities.started()

  override fun onActivityStopped(activity: Activity) = activities.stopped()

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

  override fun onActivityResumed(activity: Activity) = Unit

  override fun onActivityPaused(activity: Activity) = Unit

  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

  override fun onActivityDestroyed(activity: Activity) = Unit
}
