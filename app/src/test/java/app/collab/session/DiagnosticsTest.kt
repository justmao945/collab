package app.collab.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test
    fun reportContainsVersionSdkStatesAndPerNodeRoutingWithoutSecrets() {
        val secret = "super-secret-token-value-should-never-appear"
        val apiKey = "sk-abcdefghijklmnopqrstuvwxyz0123456789"
        val report = DiagnosticsReport.build(
            DiagnosticsInput(
                appVersion = "1.0",
                versionCode = 1L,
                buildType = "debug",
                sdkInt = 35,
                dbKeystoreOk = true,
                workManagerState = "periodic enqueued",
                nodes = listOf(
                    DiagnosticsNode(
                        nodeId = "node-1",
                        name = "Test Node",
                        version = "0.2.0",
                        lastPath = "lan",
                        endpoint = "lan: ws://192.168.1.20:7443",
                        lastError = "token=$secret key: $apiKey",
                    ),
                ),
            ),
        )
        assertTrue(report.contains("app: 1.0 (1) debug"))
        assertTrue(report.contains("android_sdk: 35"))
        assertTrue(report.contains("db_keystore: ok"))
        assertTrue(report.contains("work_manager: periodic enqueued"))
        assertTrue(report.contains("node: Test Node (node-1)"))
        assertTrue(report.contains("version: 0.2.0"))
        assertTrue(report.contains("last_path: lan"))
        assertTrue(report.contains("endpoint: lan: ws://192.168.1.20:7443"))
        assertFalse("secret token leaked", report.contains(secret))
        assertFalse("api key leaked", report.contains(apiKey))
        assertTrue(report.contains("last_error: token=[redacted] key=[redacted]"))
    }

    @Test
    fun redactionMasksLongOpaqueRunsAndCollapsesNewlines() {
        val opaque = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        val redacted = DiagnosticsReport.redactText("failed\nwith $opaque and Bearer abc.def-ghi")
        assertFalse(redacted.contains(opaque))
        assertFalse(redacted.contains("abc.def-ghi"))
        assertFalse(redacted.contains('\n'))
        assertTrue(redacted.length <= 241)
    }

    @Test
    fun failStatesAndMissingNodeMetadataRenderExplicitly() {
        val report = DiagnosticsReport.build(
            DiagnosticsInput(
                appVersion = "?",
                versionCode = 0L,
                buildType = "release",
                sdkInt = 26,
                dbKeystoreOk = false,
                workManagerState = "not scheduled",
                nodes = listOf(
                    DiagnosticsNode("node-2", "", null, null, null, null),
                ),
            ),
        )
        assertTrue(report.contains("db_keystore: fail"))
        assertTrue(report.contains("work_manager: not scheduled"))
        assertTrue(report.contains("version: unknown"))
        assertTrue(report.contains("last_path: none"))
        assertTrue(report.contains("endpoint: none"))
        assertTrue(report.contains("last_error: none"))
    }
}
