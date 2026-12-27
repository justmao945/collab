package app.collab.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.ProviderUsageState
import app.collab.R
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import app.collab.provider.ProviderWebBackend
import kotlinx.coroutines.delay

@Composable
fun ProviderDetailScreen(
    providerId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val provider = ProviderCatalog.find(providerId)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("provider_detail_screen"),
    ) {
        CollabBackBar(
            title = provider?.name ?: providerId,
            onBack = { viewModel.back() },
        )
        if (provider == null) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.error_not_found),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            ProviderDetailContent(
                provider = provider,
                state = state,
                viewModel = viewModel,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

@Composable
private fun ProviderDetailContent(
    provider: ProviderSpec,
    state: CollabUiState,
    viewModel: CollabViewModel,
    modifier: Modifier = Modifier,
) {
    val prefix = providerPrefix(provider.id)
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var keyInput by rememberSaveable(provider.id) { mutableStateOf("") }
    var reveal by rememberSaveable(provider.id) { mutableStateOf(false) }
    var loadedApplied by rememberSaveable(provider.id) { mutableStateOf(false) }
    ProtectRevealedSecret(reveal)
    var copied by remember { mutableStateOf(false) }
    val loadedKey = state.providerKeyLoaded[provider.id]
    val loadedReady = state.providerKeysLoadedReady
    LaunchedEffect(loadedReady, loadedKey) {
        if (loadedReady && !loadedApplied) {
            keyInput = loadedKey.orEmpty()
            loadedApplied = true
        }
    }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }
    val keyPresent = state.providerKeyPresent[provider.id] == true
    val savedKey = loadedKey.orEmpty()
    val trimmed = keyInput.trim()
    val dirty = loadedApplied && trimmed != savedKey.trim()
    val willClear = dirty && trimmed.isEmpty() && keyPresent
    val showAction = dirty || !keyPresent
    val saveEnabled = if (willClear) true else dirty && trimmed.isNotEmpty()
    val testing = state.keyTestRunning == provider.id
    val keyHint = stringResource(
        if (willClear) {
            R.string.provider_clear_saved_hint
        } else if (provider.id == ProviderCatalog.KIMI_CODE) {
            R.string.provider_key_hint_kimi
        } else {
            R.string.provider_key_hint_generic
        },
    )
    val saveLabel = if (willClear) {
        stringResource(R.string.provider_save_and_clear)
    } else if (keyPresent) {
        stringResource(R.string.action_save)
    } else {
        stringResource(R.string.provider_sign_in)
    }
    fun saveOrClear() {
        if (!saveEnabled) return
        if (willClear) {
            keyInput = ""
            reveal = false
            viewModel.clearApiKey(provider.id)
        } else {
            val clean = trimmed
            keyInput = clean
            viewModel.saveApiKey(provider.id, clean)
        }
    }
    Column(
        modifier = modifier
            .widthIn(max = 640.dp)
            .fillMaxSize()
            .bottomBarAndImePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        QuietCard(modifier = Modifier.testTag("provider_detail_${provider.id}")) {
            if (!loadedReady) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.provider_detail_key_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            CollabStatusPill(
                                text = stringResource(
                                    if (keyPresent) {
                                        R.string.provider_api_key_saved_state
                                    } else {
                                        R.string.provider_api_key_missing_state
                                    },
                                ),
                                containerColor = if (keyPresent) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                contentColor = if (keyPresent) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.testTag("${prefix}_key_status"),
                            )
                        }
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(provider.keyUrl)))
                                }
                            },
                            modifier = Modifier
                                .heightIn(min = 44.dp)
                                .testTag("${prefix}_console_link"),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    if (provider.id == ProviderCatalog.KIMI_CODE) {
                                        R.string.provider_get_plan_key
                                    } else {
                                        R.string.provider_get_key
                                    },
                                ) + " ↗",
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = CollabFieldShape,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        tonalElevation = 0.dp,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicTextField(
                                value = keyInput,
                                onValueChange = { keyInput = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("${prefix}_key_input"),
                                singleLine = true,
                                visualTransformation = if (reveal) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                textStyle = TextStyle(
                                    fontSize = 15.sp,
                                    lineHeight = 20.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(onDone = { saveOrClear() }),
                                decorationBox = { innerTextField ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 15.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        if (keyInput.isEmpty()) {
                                            Text(
                                                text = stringResource(R.string.provider_api_key_hint),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontSize = 15.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        innerTextField()
                                    }
                                },
                            )
                            if (keyInput.isNotEmpty()) {
                                KeyToolButton(
                                    description = stringResource(R.string.provider_copy_key),
                                    glyph = "⧉",
                                    onClick = {
                                        clipboard.setText(AnnotatedString(keyInput.trim()))
                                        copied = true
                                    },
                                    testTag = "${prefix}_copy_key",
                                )
                                KeyToolButton(
                                    description = stringResource(R.string.provider_clear_input),
                                    glyph = "×",
                                    onClick = { keyInput = "" },
                                    testTag = "${prefix}_clear_input",
                                )
                            }
                            IconButton(
                                onClick = { reveal = !reveal },
                                modifier = Modifier
                                    .size(44.dp)
                                    .testTag("${prefix}_toggle_reveal"),
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (reveal) {
                                            R.drawable.ic_visibility_off
                                        } else {
                                            R.drawable.ic_visibility
                                        },
                                    ),
                                    contentDescription = stringResource(
                                        if (reveal) R.string.provider_hide_key else R.string.provider_show_key,
                                    ),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                    if (copied) {
                        Text(
                            text = stringResource(R.string.provider_copied),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    Text(
                        text = keyHint,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = if (willClear) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    if (showAction) {
                        CollabPrimaryButton(
                            text = saveLabel,
                            onClick = { saveOrClear() },
                            enabled = saveEnabled,
                            destructive = willClear,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("${prefix}_save_button"),
                        )
                    }
                    CollabSecondaryButton(
                        text = stringResource(R.string.provider_test_action),
                        onClick = { viewModel.testApiKey(provider.id, keyInput) },
                        enabled = state.keyTestRunning == null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("${prefix}_test_button"),
                    )
                    if (testing) {
                        Row(
                            modifier = Modifier.heightIn(min = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.size(8.dp))
                            Text(
                                text = stringResource(R.string.provider_test_running),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        state.keyTestStatus[provider.id]?.let { status ->
                            BannerMessage(
                                text = status.asString(),
                                isError = status.resId != R.string.provider_test_success,
                            )
                        }
                    }
                }
            }
        }
        if (loadedReady) {
            val usageState = state.providerUsage[provider.id]
                ?: if (keyPresent) ProviderUsageState.Loading else ProviderUsageState.NotConfigured
            ProviderUsageCard(
                provider = provider,
                state = usageState,
                onRefresh = { viewModel.loadProviderUsage(provider.id) },
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun KeyToolButton(
    description: String,
    glyph: String,
    onClick: () -> Unit,
    testTag: String,
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = glyph,
            style = MaterialTheme.typography.titleMedium,
            fontSize = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
