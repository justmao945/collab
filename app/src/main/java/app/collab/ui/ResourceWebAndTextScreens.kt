package app.collab.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.RESOURCE_WEB_BASE_URL
import app.collab.model.RESOURCE_WEB_ORIGIN
import app.collab.model.ResourceItem
import app.collab.model.webSubresourcePathFor
import app.collab.resource.ResourceFileExporter
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun ResourceWebPreviewScreen(
    item: ResourceItem,
    viewModel: CollabViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var jsEnabled by remember(item.id) { mutableStateOf(false) }
    var showJsDialog by remember { mutableStateOf(false) }
    var pendingExternalUrl by remember { mutableStateOf<String?>(null) }
    var htmlText by remember(item.id) { mutableStateOf<String?>(null) }
    var loadFailed by remember(item.id) { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(item.id) {
        val text = withContext(Dispatchers.IO) {
            runCatching {
                val file = viewModel.container.resourceRepository?.localFile(item) ?: return@runCatching null
                val bytes = file.readBytes()
                if (item.mime.equals("image/svg+xml", ignoreCase = true)) {
                    "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head><body style=\"margin:0;display:flex;justify-content:center;align-items:center;background:#fff;\">${textWrapper(bytes)}</body></html>"
                } else {
                    String(bytes, Charsets.UTF_8)
                }
            }.getOrNull()
        }
        if (text != null) htmlText = text else loadFailed = true
    }

    DisposableEffect(item.id) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("resource_web_screen"),
    ) {
        CollabBackBar(
            title = item.name.ifBlank { item.relPath },
            onBack = { viewModel.back() },
            actions = {
                TextButton(
                    onClick = {
                        if (jsEnabled) jsEnabled = false else showJsDialog = true
                    },
                    modifier = Modifier.testTag("resource_web_js_toggle"),
                ) {
                    Text(
                        text = stringResource(if (jsEnabled) R.string.resource_js_on else R.string.resource_js_off),
                        fontSize = 12.sp,
                    )
                }
            },
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val html = htmlText
            when {
                html != null -> AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef = this
                            configureSandboxWebView(
                                webView = this,
                                item = item,
                                viewModel = viewModel,
                                onExternalUrl = { url -> scope.launch { pendingExternalUrl = url } },
                            )
                            settings.javaScriptEnabled = jsEnabled
                            loadDataWithBaseURL(RESOURCE_WEB_BASE_URL, html, "text/html", "utf-8", null)
                        }
                    },
                    update = { wv ->
                        val changed = wv.settings.javaScriptEnabled != jsEnabled
                        wv.settings.javaScriptEnabled = jsEnabled
                        if (changed) wv.loadDataWithBaseURL(RESOURCE_WEB_BASE_URL, html, "text/html", "utf-8", null)
                    },
                    modifier = Modifier.fillMaxSize().testTag("resource_web_view"),
                )
                loadFailed -> Text(
                    text = stringResource(R.string.resources_load_error),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 13.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
                else -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).size(26.dp),
                    strokeWidth = 2.dp,
                )
            }
        }
    }

    if (showJsDialog) {
        AlertDialog(
            onDismissRequest = { showJsDialog = false },
            title = { Text(stringResource(R.string.resource_js_enable_title)) },
            text = { Text(stringResource(R.string.resource_js_enable_message)) },
            confirmButton = {
                TextButton(
                    onClick = { showJsDialog = false; jsEnabled = true },
                    modifier = Modifier.testTag("resource_web_js_confirm"),
                ) { Text(stringResource(R.string.resource_action_open)) }
            },
            dismissButton = {
                TextButton(onClick = { showJsDialog = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    pendingExternalUrl?.let { url ->
        AlertDialog(
            onDismissRequest = { pendingExternalUrl = null },
            title = { Text(stringResource(R.string.resource_external_link_title)) },
            text = { Text(stringResource(R.string.resource_external_link_message, url)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingExternalUrl = null
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    },
                    modifier = Modifier.testTag("resource_external_link_confirm"),
                ) { Text(stringResource(R.string.resource_action_open)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingExternalUrl = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

private fun textWrapper(bytes: ByteArray): String =
    String(bytes, Charsets.UTF_8).let { raw ->
        val svgStart = raw.indexOf("<svg", ignoreCase = true)
        val svgEnd = raw.lastIndexOf("</svg>", ignoreCase = true)
        if (svgStart >= 0 && svgEnd > svgStart) raw.substring(svgStart, svgEnd + 6) else raw
    }

@SuppressLint("SetJavaScriptEnabled")
private fun configureSandboxWebView(
    webView: WebView,
    item: ResourceItem,
    viewModel: CollabViewModel,
    onExternalUrl: (String) -> Unit,
) {
    val settings = webView.settings
    settings.javaScriptEnabled = false
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.domStorageEnabled = false
    @Suppress("DEPRECATION")
    run {
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
    }
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true

    webView.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val uri = request.url
            if (uri.host != "collab-artifact.local") {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            val subPath = webSubresourcePathFor(uri.path) ?: return notFoundResponse()
            val repo = viewModel.container.resourceRepository ?: return notFoundResponse()
            val data = runCatching {
                runBlocking { withTimeoutOrNull(15_000L) { repo.subresource(item, subPath) } }
            }.getOrNull() ?: return notFoundResponse()
            val (mime, charset) = splitMime(data.mime)
            val headers = mapOf("Access-Control-Allow-Origin" to RESOURCE_WEB_ORIGIN)
            return WebResourceResponse(mime, charset, 200, "OK", headers, ByteArrayInputStream(data.bytes))
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            if (uri.host == "collab-artifact.local") return false
            val scheme = uri.scheme.orEmpty().lowercase()
            if (scheme == "http" || scheme == "https") {
                onExternalUrl(uri.toString())
            }
            return true
        }

        private fun notFoundResponse() = WebResourceResponse(
            "text/plain",
            "utf-8",
            404,
            "Not Found",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}

private fun splitMime(raw: String): Pair<String, String?> {
    val parts = raw.split(';').map { it.trim() }
    val mime = parts.firstOrNull().orEmpty().ifBlank { "application/octet-stream" }
    val charset = parts.drop(1).firstOrNull { it.startsWith("charset=", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.ifBlank { null }
    return mime to charset
}

@Composable
fun ResourceTextPreviewScreen(
    item: ResourceItem,
    viewModel: CollabViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var content by remember(item.id) { mutableStateOf<String?>(null) }
    var failed by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(item.id) {
        val text = withContext(Dispatchers.IO) {
            runCatching {
                val file = viewModel.container.resourceRepository?.localFile(item) ?: return@runCatching null
                val maxBytes = 1 * 1024 * 1024
                val out = java.io.ByteArrayOutputStream()
                file.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (total < maxBytes) {
                        val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }.getOrNull()
        }
        if (text != null) content = text else failed = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("resource_text_screen"),
    ) {
        CollabBackBar(
            title = item.name.ifBlank { item.relPath },
            onBack = { viewModel.back() },
            actions = {
                TextButton(
                    onClick = {
                        scope.launch {
                            runCatching {
                                val file = withContext(Dispatchers.IO) {
                                    viewModel.container.resourceRepository?.localFile(item)
                                }
                                if (file != null) {
                                    ResourceFileExporter.saveToDownloads(context, file, item.name, item.mime)
                                }
                            }
                        }
                    },
                    modifier = Modifier.testTag("resource_text_save"),
                ) { Text(stringResource(R.string.resource_save_downloads), fontSize = 12.sp) }
            },
        )
        val text = content
        when {
            text != null -> SelectionContainer {
                Text(
                    text = text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .testTag("resource_text_content"),
                )
            }
            failed -> Text(
                text = stringResource(R.string.resources_load_error),
                color = MaterialTheme.colorScheme.error,
                fontSize = 13.sp,
                modifier = Modifier.padding(24.dp),
            )
            else -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.dp)
            }
        }
    }
}
