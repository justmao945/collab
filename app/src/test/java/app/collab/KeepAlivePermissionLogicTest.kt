package app.collab

import app.collab.session.KeepAlivePermission
import app.collab.session.PermissionGrantState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAlivePermissionLogicTest {
    @Test
    fun permissionOrderPutsKeepAliveSettingsFirstWithDistinctIds() {
        assertEquals(
            listOf("battery", "background", "notifications", "camera"),
            KeepAlivePermission.entries.map { it.id },
        )
        assertEquals(4, KeepAlivePermission.entries.map { it.id }.toSet().size)
        assertTrue(KeepAlivePermission.entries.all { it.titleRes != 0 && it.hintRes != 0 })
    }

    @Test
    fun triStateStatusesMapToTheirLabelResources() {
        assertEquals(R.string.permission_state_on, PermissionGrantState.GRANTED.labelRes)
        assertEquals(R.string.permission_state_off, PermissionGrantState.DENIED.labelRes)
        assertEquals(R.string.permission_state_settings, PermissionGrantState.SYSTEM_SETTINGS.labelRes)
    }
}
