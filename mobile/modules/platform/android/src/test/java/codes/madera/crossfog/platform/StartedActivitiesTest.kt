package codes.madera.crossfog.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StartedActivitiesTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val told = mutableListOf<String>()
  private val activities = StartedActivities({ told += "front" }, { told += "left" })

  @Test
  fun theFirstStartIsTheFrontAndTheLastStopIsLeaving() {
    activities.started()
    assertEquals(listOf("front"), told)
    activities.stopped()
    assertEquals(listOf("front", "left"), told)
    activities.started()
    assertEquals(listOf("front", "left", "front"), told)
  }

  /** Android starts the second one before it stops the first, and the other way round on the way back. */
  @Test
  fun oneActivityOverAnotherIsNoNews() {
    activities.started()
    activities.started()
    activities.stopped()
    activities.started()
    activities.stopped()
    assertEquals(listOf("front"), told)
    activities.stopped()
    assertEquals(listOf("front", "left"), told)
  }

  /** The old one is stopped before the new one starts, and [PhoneListening] waits a second before it believes that. */
  @Test
  fun anActivityThatIsMadeAgainLeavesAndIsBack() {
    activities.started()
    activities.stopped()
    activities.started()
    assertEquals(listOf("front", "left", "front"), told)
  }

  /** What [PhoneListening] says shows which of its two calls came. Twice, or a destroyed one that counts would not show. */
  @Test
  fun ofAndroidsSevenCallbacksOnlyAStartAndAStopCount() = ListeningEnd(tmp.root).use { phone ->
    val callbacks: Application.ActivityLifecycleCallbacks = OnStartedActivities(phone.listening)
    val activity = Activity()
    val said = mutableListOf<String>()
    fun expect(vararg more: String, call: () -> Unit) {
      call()
      phone.settle()
      said += more
      assertEquals(said, phone.said())
    }
    repeat(2) {
      expect { callbacks.onActivityCreated(activity, null) }
      expect("off, not paired") { callbacks.onActivityStarted(activity) }
      expect { callbacks.onActivityResumed(activity) }
      expect { callbacks.onActivityPaused(activity) }
      expect { callbacks.onActivitySaveInstanceState(activity, Bundle()) }
      expect("off, left") { callbacks.onActivityStopped(activity) }
      expect { callbacks.onActivityDestroyed(activity) }
    }
  }
}
