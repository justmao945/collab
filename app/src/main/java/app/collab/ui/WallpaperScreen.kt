package app.collab.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.WallpaperIds

@Composable
fun WallpaperScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.importWallpaper(uri)
    }
    fun launchPicker() {
        if (state.wallpaperImporting) return
        try {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: Exception) {
            viewModel.notifyWallpaperPickerError()
        }
    }
    val effectiveSelected = if (state.wallpaper == WallpaperIds.CUSTOM && !state.customWallpaperAvailable) {
        WallpaperIds.DEFAULT
    } else {
        state.wallpaper
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("settings_wallpaper_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.wallpaper_title),
            onBack = { viewModel.back() },
        )
        SettingsScrollContent(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .fillMaxWidth(),
        ) {
            SettingsPageHint(stringResource(R.string.wallpaper_hint))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wallpaper_grid"),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WallpaperTile(
                        wallpaperId = WallpaperIds.CUSTOM,
                        label = stringResource(R.string.wallpaper_image),
                        selected = effectiveSelected == WallpaperIds.CUSTOM,
                        hasImage = state.customWallpaperAvailable,
                        importing = state.wallpaperImporting,
                        onClick = {
                            if (state.customWallpaperAvailable && effectiveSelected != WallpaperIds.CUSTOM) {
                                viewModel.selectWallpaper(WallpaperIds.CUSTOM)
                            } else {
                                launchPicker()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    WallpaperTile(
                        wallpaperId = WallpaperIds.DEFAULT,
                        label = stringResource(R.string.wallpaper_default),
                        selected = effectiveSelected == WallpaperIds.DEFAULT,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.DEFAULT) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WallpaperTile(
                        wallpaperId = WallpaperIds.MIST,
                        label = stringResource(R.string.wallpaper_mist),
                        selected = effectiveSelected == WallpaperIds.MIST,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.MIST) },
                        modifier = Modifier.weight(1f),
                    )
                    WallpaperTile(
                        wallpaperId = WallpaperIds.SUNSET,
                        label = stringResource(R.string.wallpaper_sunset),
                        selected = effectiveSelected == WallpaperIds.SUNSET,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.SUNSET) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WallpaperTile(
                        wallpaperId = WallpaperIds.FOREST,
                        label = stringResource(R.string.wallpaper_forest),
                        selected = effectiveSelected == WallpaperIds.FOREST,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.FOREST) },
                        modifier = Modifier.weight(1f),
                    )
                    WallpaperTile(
                        wallpaperId = WallpaperIds.AURORA,
                        label = stringResource(R.string.wallpaper_aurora),
                        selected = effectiveSelected == WallpaperIds.AURORA,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.AURORA) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WallpaperTile(
                        wallpaperId = WallpaperIds.DRIFT,
                        label = stringResource(R.string.wallpaper_drift),
                        selected = effectiveSelected == WallpaperIds.DRIFT,
                        hasImage = false,
                        importing = false,
                        onClick = { viewModel.selectWallpaper(WallpaperIds.DRIFT) },
                        modifier = Modifier.weight(1f),
                    )
                    Box(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun wallpaperLabel(id: String): String = stringResource(
    when (WallpaperIds.normalize(id)) {
        WallpaperIds.MIST -> R.string.wallpaper_mist
        WallpaperIds.SUNSET -> R.string.wallpaper_sunset
        WallpaperIds.FOREST -> R.string.wallpaper_forest
        WallpaperIds.AURORA -> R.string.wallpaper_aurora
        WallpaperIds.DRIFT -> R.string.wallpaper_drift
        WallpaperIds.CUSTOM -> R.string.wallpaper_image
        else -> R.string.wallpaper_default
    },
)

@Composable
private fun WallpaperTile(
    wallpaperId: String,
    label: String,
    selected: Boolean,
    hasImage: Boolean,
    importing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(17.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .testTag("wallpaper_tile_$wallpaperId"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .clip(shape)
                .background(
                    if (wallpaperId == WallpaperIds.DEFAULT) {
                        MaterialTheme.colorScheme.surfaceVariant
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                )
                .border(
                    width = 2.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape = shape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (wallpaperId == WallpaperIds.CUSTOM && !hasImage) {
                Text(
                    text = "+",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("wallpaper_tile_add"),
                )
            } else if (wallpaperId == WallpaperIds.DEFAULT) {
                // Default preview stays intentionally quiet; selection is the clear action.
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface),
                )
            } else {
                WallpaperBackdrop(
                    wallpaperId = wallpaperId,
                    customAvailable = hasImage,
                    applyImageScrim = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (importing && wallpaperId == WallpaperIds.CUSTOM) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(26.dp)
                        .testTag("wallpaper_import_progress"),
                    strokeWidth = 2.dp,
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(9.dp)
                        .size(25.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface)
                        .testTag("wallpaper_selected_$wallpaperId"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "✓",
                        color = MaterialTheme.colorScheme.surface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            textAlign = TextAlign.Center,
        )
    }
}
