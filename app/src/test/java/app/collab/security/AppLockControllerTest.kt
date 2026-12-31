package app.collab.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockControllerTest {
    private var now = 1_000L
    private val controller = AppLockController(clock = { now }, backgroundLockAfterMs = 60_000L)

    @Test
    fun disabledByDefaultNeverLocks() {
        controller.setEnabled(false)
        controller.onColdStart()
        assertFalse(controller.locked)
        controller.onBackground()
        now += 120_000L
        controller.onForeground()
        assertFalse(controller.locked)
    }

    @Test
    fun enabledLocksOnColdStartAndUnlockClearsIt() {
        controller.setEnabled(true)
        controller.onColdStart()
        assertTrue(controller.locked)
        controller.unlock()
        assertFalse(controller.locked)
    }

    @Test
    fun returningFromBackgroundRelocksOnlyAfterSixtySeconds() {
        controller.setEnabled(true)
        controller.onColdStart()
        controller.unlock()

        controller.onBackground()
        now += 59_000L
        controller.onForeground()
        assertFalse("short background does not relock", controller.locked)

        controller.onBackground()
        now += 60_001L
        controller.onForeground()
        assertTrue("long background relocks", controller.locked)

        controller.unlock()
        assertFalse(controller.locked)
    }

    @Test
    fun disablingAppLockClearsLock() {
        controller.setEnabled(true)
        controller.onColdStart()
        assertTrue(controller.locked)
        controller.setEnabled(false)
        assertFalse(controller.locked)
    }
}
