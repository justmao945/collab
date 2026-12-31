package app.collab.session

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import app.collab.AppContainer
import app.collab.CollabUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DiagnosticsNode(
    val nodeId: String,
    val name: String,
    val version: String?,
    val lastPath: String?,
    val endpoint: String?,
    val lastError: String?,
)

data class DiagnosticsInput(
    val appVersion: String,
    val versionCode: Long,
    val buildType: String,
    val sdkInt: Int,
    val dbKeystoreOk: Boolean,
    val workManagerState: String,
    val nodes: List<DiagnosticsNode>,
)

/**
 * Redacted shareable diagnostics: app/build, SDK, DB keystore state, WorkManager state and per-node
 * routing/error metadata. Never includes tokens, keys, device ids, prompts or message content.
 */
object DiagnosticsReport {
    fun build(input: DiagnosticsInput): String = buildString {
        appendLine("Collab diagnostics")
        appendLine("app: ${redactText(input.appVersion)} (${input.versionCode}) ${redactText(input.buildType)}")
        appendLine("android_sdk: ${input.sdkInt}")
        appendLine("db_keystore: ${if (input.dbKeystoreOk) "ok" else "fail"}")
        appendLine("work_manager: ${redactText(input.workManagerState)}")
        appendLine("nodes: ${input.nodes.size}")
        for (node in input.nodes) {
            appendLine("node: ${redactText(node.name)} (${redactText(node.nodeId)})")
            appendLine("  version: ${node.version?.let(::redactText) ?: "unknown"}")
            appendLine("  last_path: ${node.lastPath?.let(::redactText) ?: "none"}")
            appendLine("  endpoint: ${node.endpoint?.let(::redactText) ?: "none"}")
            appendLine("  last_error: ${node.lastError?.let(::redactText) ?: "none"}")
        }
    }

    /**
     * Scrubs secret-shaped values: anything after token/key/secret/password labels and long
     * opaque base64/hex-ish runs. Error text is collapsed to a single bounded line.
     */
    fun redactText(raw: String): String {
        var text = raw.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        text = text.replace(
            Regex("(?i)\\b(token|key|secret|password|authorization|bearer|deviceid)\\b\\s*[:=]?\\s*[^\\s,;]+"),
            "$1=[redacted]",
        )
        text = text.replace(Regex("[A-Za-z0-9+/=_-]{32,}"), "[redacted]")
        return if (text.length > 240) text.take(240) + "…" else text
    }
}

/** Collects a redacted diagnostics report; call off the main thread (does WorkManager IO). */
suspend fun collectDiagnosticsReport(
    context: Context,
    state: CollabUiState,
    container: AppContainer,
): String {
    val packageInfo = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0)
    }.getOrNull()
    val versionName = packageInfo?.versionName.orEmpty().ifBlank { "?" }
    val versionCode = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
    val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    val workState = withContext(Dispatchers.IO) { BackgroundWork.workState(context) }
    val nodes = state.pairedNodes.map { node ->
        val endpoint = state.nodeRoutes[node.nodeId]
        DiagnosticsNode(
            nodeId = node.nodeId,
            name = node.nodeName,
            version = state.nodeInfoByNode[node.nodeId]?.version,
            lastPath = endpoint?.type,
            endpoint = endpoint?.let { "${it.type}: ${it.url}" },
            lastError = state.syncStatusByNode[node.nodeId]?.lastError,
        )
    }
    return DiagnosticsReport.build(
        DiagnosticsInput(
            appVersion = versionName,
            versionCode = versionCode,
            buildType = if (debuggable) "debug" else "release",
            sdkInt = Build.VERSION.SDK_INT,
            dbKeystoreOk = container.stores != null && container.database != null,
            workManagerState = workState,
            nodes = nodes,
        ),
    )
}
