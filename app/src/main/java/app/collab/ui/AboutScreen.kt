package app.collab.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import app.collab.CollabApplication
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.shortNodeId
import app.collab.session.collectDiagnosticsReport
import kotlinx.coroutines.launch

/** About screen: app version/build, paired node versions, and a redacted diagnostics share. */
@Composable
fun AboutScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<String?>(null) }
    var building by remember { mutableStateOf(false) }
    val packageInfo = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
    }
    val versionName = packageInfo?.versionName.orEmpty().ifBlank { "?" }
    val versionCode = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
    val buildType = if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
        stringResource(R.string.about_build_debug)
    } else {
        stringResource(R.string.about_build_release)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("about_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.about_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuietCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AboutLine(
                            label = stringResource(R.string.about_version_label),
                            value = versionName,
                            valueTag = "about_version",
                        )
                        AboutLine(
                            label = stringResource(R.string.about_build_label),
                            value = "$versionCode · $buildType",
                            valueTag = "about_build",
                        )
                    }
                }
                QuietCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.about_nodes_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (state.pairedNodes.isEmpty()) {
                            Text(
                                text = stringResource(R.string.about_no_nodes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("about_no_nodes"),
                            )
                        } else {
                            state.pairedNodes.forEach { node ->
                                val displayName = node.nodeName.ifBlank { shortNodeId(node.nodeId) }
                                val version = state.nodeInfoByNode[node.nodeId]?.version
                                    ?.takeIf { it.isNotBlank() }
                                Column(
                                    modifier = Modifier.testTag("about_node_${node.nodeId}"),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = version?.let {
                                            stringResource(R.string.about_node_version, it)
                                        } ?: stringResource(R.string.about_node_version_unknown),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("about_node_version_${node.nodeId}"),
                                    )
                                }
                            }
                        }
                    }
                }
                CollabSecondaryButton(
                    text = stringResource(R.string.about_diagnostics_action),
                    onClick = {
                        if (building) return@CollabSecondaryButton
                        building = true
                        scope.launch {
                            val container = (context.applicationContext as? CollabApplication)?.container
                            if (container != null) {
                                report = collectDiagnosticsReport(context, state, container)
                            }
                            building = false
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("about_diagnostics_button"),
                )
            }
        }
    }
    val currentReport = report
    if (currentReport != null) {
        AlertDialog(
            onDismissRequest = { report = null },
            modifier = Modifier.testTag("diag_dialog"),
            title = { Text(stringResource(R.string.diag_report_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .testTag("diag_report"),
                ) {
                    Text(
                        text = currentReport,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { shareDiagnostics(context, currentReport) },
                    modifier = Modifier.testTag("diag_share_button"),
                ) {
                    Text(stringResource(R.string.diag_share))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { report = null },
                    modifier = Modifier.testTag("diag_close_button"),
                ) {
                    Text(stringResource(R.string.diag_close))
                }
            },
        )
    }
}

@Composable
private fun AboutLine(
    label: String,
    value: String,
    valueTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag(valueTag),
        )
    }
}

private fun shareDiagnostics(context: Context, report: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.diag_report_title))
        putExtra(Intent.EXTRA_TEXT, report)
    }
    val chooser = Intent.createChooser(send, context.getString(R.string.diag_share_chooser))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(chooser) }
}
