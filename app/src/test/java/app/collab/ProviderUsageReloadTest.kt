package app.collab

import app.collab.provider.ProviderUsage
import app.collab.provider.ProviderUsageLimit
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderUsageReloadTest {
    @Test
    fun readyUsageStaysVisibleWhileBackgroundRefreshRuns() {
        val ready = ProviderUsageState.Ready(
            ProviderUsage(listOf(ProviderUsageLimit("rolling", "ok", 42.0))),
        )
        assertEquals(ready, providerUsageWhileReloading(ready))
        assertEquals(ProviderUsageState.Loading, providerUsageWhileReloading(null))
        assertEquals(
            ProviderUsageState.Loading,
            providerUsageWhileReloading(ProviderUsageState.Loading),
        )
        assertEquals(
            ProviderUsageState.Loading,
            providerUsageWhileReloading(ProviderUsageState.Error),
        )
        assertEquals(
            ProviderUsageState.Loading,
            providerUsageWhileReloading(ProviderUsageState.NotConfigured),
        )
    }
}
