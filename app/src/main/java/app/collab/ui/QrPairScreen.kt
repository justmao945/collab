package app.collab.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiText
import app.collab.net.QrPayloadParser
import app.collab.scanner.QrScannerController
import kotlinx.coroutines.delay

@Composable
fun PairScannerScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val context = LocalContext.current
    val hasCamera = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    var hasPermission by remember { mutableStateOf(hasCameraPermission(context)) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var autoRequested by rememberSaveable { mutableStateOf(false) }
    var showPaste by rememberSaveable { mutableStateOf(false) }
    var pasteText by rememberSaveable { mutableStateOf("") }
    var pasteInvalid by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        permissionDenied = !granted
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = hasCameraPermission(context)
                hasPermission = granted
                if (granted) permissionDenied = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (hasCamera && !hasPermission && !autoRequested) {
            autoRequested = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("pair_scanner_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.pair_scanner_title),
            onBack = { viewModel.back() },
        )
        BannerMessage(
            text = stringResource(R.string.pair_http_warning),
            isError = false,
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("pair_http_warning"),
        )
        val shownOrigin = state.pairingOrigin
            ?: state.pairedNodes.firstOrNull()?.endpoints?.joinToString(" · ") { "${it.type}: ${it.url}" }
        Text(
            text = if (shownOrigin != null) {
                stringResource(R.string.pair_http_origin_label, shownOrigin)
            } else {
                stringResource(R.string.pair_http_origin_hint)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .testTag("pair_http_origin"),
        )
        state.pairingError?.let { error ->
            BannerMessage(
                text = error.asString(),
                isError = true,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = {
                    showPaste = !showPaste
                    pasteInvalid = false
                },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("pair_paste_open"),
            ) {
                Text(
                    text = stringResource(
                        if (showPaste) R.string.pair_paste_close else R.string.pair_paste_open,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (showPaste) {
            PastePairingPanel(
                text = pasteText,
                invalid = pasteInvalid,
                pairing = state.pairing,
                onTextChange = {
                    pasteText = it
                    pasteInvalid = false
                },
                onSubmit = {
                    val raw = pasteText.trim()
                    val parseFailed = raw.isEmpty() || runCatching {
                        QrPayloadParser.parse(raw)
                    }.isFailure
                    if (parseFailed) {
                        pasteInvalid = true
                    } else {
                        pasteInvalid = false
                        viewModel.pairWithQr(raw)
                    }
                },
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            when {
                !hasCamera -> PairNotice(
                    title = stringResource(R.string.camera_not_found_title),
                    message = stringResource(R.string.camera_not_found_message),
                    primaryLabel = null,
                    onPrimary = null,
                    onBack = { viewModel.back() },
                )

                !hasPermission -> PairPermissionNotice(
                    denied = permissionDenied,
                    onRequest = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    onOpenSettings = { openAppSettings(context) },
                    onBack = { viewModel.back() },
                )

                else -> PairCameraContent(
                    pairing = state.pairing,
                    onScanned = { value ->
                        if (!state.pairing) viewModel.pairWithQr(value)
                    },
                    onBack = { viewModel.back() },
                )
            }
        }
    }
}

@Composable
private fun PairCameraContent(
    pairing: Boolean,
    onScanned: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val controller = remember { QrScannerController(context) }
    val latestOnScanned = rememberUpdatedState(onScanned)
    val latestPairing = rememberUpdatedState(pairing)

    var cameraError by remember { mutableStateOf<UiText?>(null) }
    var cameraReady by remember { mutableStateOf(false) }
    var retryKey by remember { mutableIntStateOf(0) }
    var scanKey by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner, retryKey) {
        cameraError = null
        cameraReady = false
        controller.start(
            lifecycleOwner = lifecycleOwner,
            previewView = previewView,
            onQrScanned = { value ->
                if (!latestPairing.value) {
                    latestOnScanned.value(value)
                    scanKey++
                }
            },
            onReady = { cameraReady = true },
            onError = { error -> cameraError = error },
        )
        onDispose { controller.stop() }
    }

    DisposableEffect(Unit) {
        onDispose { controller.close() }
    }

    LaunchedEffect(pairing, scanKey) {
        if (pairing) {
            controller.pauseAnalysis()
        } else if (scanKey > 0) {
            // After a pairing error or dismissal of progress, allow scanning again.
            delay(900)
            if (!latestPairing.value) controller.rearm()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )
        if (cameraError == null) {
            if (!cameraReady) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = Color.White,
                )
            }
            if (pairing) {
                Surface(
                    modifier = Modifier.align(Alignment.Center),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.pairing_in_progress),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.pair_scanner_instruction),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(24.dp)
                    .background(
                        color = Color.Black.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                PairNotice(
                    title = stringResource(R.string.camera_unavailable_title),
                    message = cameraError?.asString()
                        ?: stringResource(R.string.camera_start_failed_default),
                    primaryLabel = stringResource(R.string.action_retry),
                    onPrimary = { retryKey++ },
                    onBack = onBack,
                )
            }
        }
    }
}

@Composable
private fun PairPermissionNotice(
    denied: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.camera_permission_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(
                    if (denied) {
                        R.string.camera_permission_denied_message
                    } else {
                        R.string.camera_permission_message
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            CollabPrimaryButton(
                text = stringResource(
                    if (denied) {
                        R.string.action_request_permission
                    } else {
                        R.string.action_allow_camera
                    },
                ),
                onClick = onRequest,
                modifier = Modifier.fillMaxWidth(),
            )
            if (denied) {
                Spacer(Modifier.height(8.dp))
                CollabSecondaryButton(
                    text = stringResource(R.string.action_open_settings),
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onBack,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.action_back),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun PairNotice(
    title: String,
    message: String,
    primaryLabel: String?,
    onPrimary: (() -> Unit)?,
    onBack: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            if (primaryLabel != null && onPrimary != null) {
                CollabPrimaryButton(
                    text = primaryLabel,
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
            }
            CollabSecondaryButton(
                text = stringResource(R.string.action_back),
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun hasCameraPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.CAMERA,
    ) == PackageManager.PERMISSION_GRANTED
}

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
