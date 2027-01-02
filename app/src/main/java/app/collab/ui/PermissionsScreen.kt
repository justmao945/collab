package app.collab.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabViewModel
import app.collab.R
import app.collab.session.KeepAlivePermission
import app.collab.session.KeepAlivePermissions
import app.collab.session.PermissionGrantState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun PermissionsScreen(viewModel: CollabViewModel) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    var statuses by remember { mutableStateOf(KeepAlivePermissions.snapshot(context)) }
    var cameraRequested by rememberSaveable { mutableStateOf(false) }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        statuses = KeepAlivePermissions.snapshot(context)
    }

    // Craft-style 1s refresh picks up changes after returning from a system settings activity.
    LaunchedEffect(Unit) {
        while (isActive) {
            statuses = KeepAlivePermissions.snapshot(context)
            delay(1_000L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings_permissions_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_permissions),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            SettingsScrollContent(
                modifier = Modifier.align(Alignment.TopCenter),
                spacing = 12.dp,
            ) {
                SettingsPageHint(text = stringResource(R.string.settings_permissions_hint))
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.ic_shield),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.keepalive_card_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Text(
                            text = stringResource(R.string.keepalive_card_body),
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                QuietCard {
                    Column(modifier = Modifier.padding(6.dp)) {
                        KeepAlivePermission.entries.forEachIndexed { index, permission ->
                            if (index > 0) Hairline(Modifier.padding(start = 16.dp, end = 14.dp))
                            PermissionRow(
                                permission = permission,
                                state = statuses[permission] ?: PermissionGrantState.DENIED,
                                onClick = {
                                    KeepAlivePermissions.open(
                                        context = context,
                                        permission = permission,
                                        activity = activity,
                                        requestRuntimePermission = { name ->
                                            if (name == Manifest.permission.CAMERA) cameraRequested = true
                                            runtimeLauncher.launch(name)
                                        },
                                        cameraAlreadyRequested = cameraRequested,
                                    )
                                    statuses = KeepAlivePermissions.snapshot(context)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    permission: KeepAlivePermission,
    state: PermissionGrantState,
    onClick: () -> Unit,
) {
    val accent = when (state) {
        PermissionGrantState.GRANTED -> LocalCollabColors.current.brandEnd
        PermissionGrantState.DENIED -> MaterialTheme.colorScheme.outline
        PermissionGrantState.SYSTEM_SETTINGS -> MaterialTheme.colorScheme.tertiary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .testTag("permission_${permission.id}")
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(accent)
                .testTag("permission_dot_${permission.id}"),
        )
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = stringResource(permission.titleRes),
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(permission.hintRes),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(state.labelRes),
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = when (state) {
                PermissionGrantState.GRANTED -> LocalCollabColors.current.brandEnd
                PermissionGrantState.DENIED -> MaterialTheme.colorScheme.onSurfaceVariant
                PermissionGrantState.SYSTEM_SETTINGS -> MaterialTheme.colorScheme.tertiary
            },
            maxLines = 1,
            modifier = Modifier
                .testTag("permission_state_${permission.id}")
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = LocalCollabColors.current.chevron,
            modifier = Modifier.size(18.dp),
        )
    }
}
