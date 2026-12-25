package app.collab.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import app.collab.CollabEntry
import app.collab.R
import app.collab.UiText

/**
 * Single WebView controller: handles loading, stale-callback isolation, error classification,
 * and security policy. Page state is not saved in the Bundle; the controller is owned by the
 * ViewModel (using applicationContext), so configuration changes such as rotation reuse the
 * same WebView without reloading the current page. Loads occur when switching to a different
 * entry, on explicit refresh/retry, when the renderer is recreated, or when a recreated process
 * restores an entry and reloads its URL.
 */
class CollabWebController(
    private val context: Context,
    private val onPageTitle: (entryId: String, title: String) -> Unit,
) {

    private var lastNightMode = isNightMode(context.resources.configuration)
    private val webViewContext = ThemedContext(context)

    var webView by mutableStateOf(createWebView())
        private set

    // Incremented when the renderer crashes and the WebView is recreated, so Compose can remount it by key.
    var webViewInstance by mutableIntStateOf(0)
        private set

    var loadState by mutableStateOf<WebLoadState>(WebLoadState.Idle)
        private set

    // ID of the entry currently requested for loading; loading happens only when the entry ID changes or on explicit refresh/retry.
    var loadedEntryId by mutableStateOf<String?>(null)
        private set

    private var generation = 0L
    private var destroyed = false

    fun showEntry(entry: CollabEntry) {
        if (destroyed) return
        if (loadedEntryId == entry.id) return
        load(entry)
    }

    fun reload(entry: CollabEntry) {
        if (destroyed) return
        load(entry)
    }

    // Leaving the WEB screen: detach only, do not destroy; clear navigation history between links.
    fun onHidden() {
        if (destroyed) return
        detachFromParent()
        runCatching { webView.clearHistory() }
    }

    fun onNoEntry() {
        if (destroyed) return
        generation++
        loadedEntryId = null
        loadState = WebLoadState.Idle
        val wv = webView
        runCatching { wv.stopLoading() }
        runCatching { wv.clearHistory() }
        detachFromParent()
    }

    fun detachFromParent() {
        if (destroyed) return
        val wv = webView
        (wv.parent as? ViewGroup)?.removeView(wv)
    }

    fun onResume() {
        if (destroyed) return
        runCatching { webView.onResume() }
    }

    fun onPause() {
        if (destroyed) return
        runCatching { webView.onPause() }
    }

    /**
     * Refreshes WebView dark-mode settings after a configuration change without recreating the
     * retained WebView. `prefers-color-scheme` is resolved by WebView from the context theme, so
     * the theme wrapper is invalidated only when the night mode actually changes.
     */
    fun onConfigurationChanged(configuration: Configuration) {
        if (destroyed) return
        val night = isNightMode(configuration)
        if (night == lastNightMode) return
        lastNightMode = night
        webViewContext.invalidateTheme()
        applyDarkMode(webView.settings, night)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        generation++
        loadedEntryId = null
        val wv = webView
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching { wv.stopLoading() }
        runCatching { wv.destroy() }
    }

    private fun load(entry: CollabEntry) {
        if (destroyed) return
        val wv = webView
        generation++
        val currentGeneration = generation
        loadedEntryId = entry.id
        loadState = WebLoadState.Loading

        // Switching entries: stop the old load, clear old history, then load the raw URL string.
        runCatching { wv.stopLoading() }
        runCatching { wv.clearHistory() }
        wv.webViewClient = createClient(entry.id, currentGeneration)
        wv.webChromeClient = createChromeClient(entry.id, currentGeneration)

        if (!isHttpsUrl(entry.url)) {
            loadState = WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = UiText(R.string.web_error_blocked_https),
            )
            return
        }
        wv.loadUrl(entry.url)
    }

    private fun isActive(entryId: String, clientGeneration: Long): Boolean {
        return !destroyed && clientGeneration == generation && loadedEntryId == entryId
    }

    private fun reportError(
        entryId: String,
        clientGeneration: Long,
        error: WebLoadState.Error,
    ) {
        if (!isActive(entryId, clientGeneration)) return
        loadState = error
    }

    private fun createClient(entryId: String, clientGeneration: Long): WebViewClient {
        return object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                if (request == null || !isActive(entryId, clientGeneration)) return true
                val scheme = request.url?.scheme
                if (scheme.equals("https", ignoreCase = true)) {
                    return false
                }
                // Block non-HTTPS navigation such as http, file, content, intent, and javascript.
                if (request.isForMainFrame) {
                    reportError(
                        entryId,
                        clientGeneration,
                        WebLoadState.Error(
                            kind = WebErrorKind.BLOCKED,
                            message = UiText(R.string.web_error_blocked_https),
                        ),
                    )
                }
                return true
            }

            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: Bitmap?,
            ) {
                if (!isActive(entryId, clientGeneration)) return
                if (loadState !is WebLoadState.Error) {
                    loadState = WebLoadState.Loading
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!isActive(entryId, clientGeneration)) return
                // Only means the main document finished loading, not that the destination page is valid; do not overwrite reported errors.
                if (loadState is WebLoadState.Loading) {
                    loadState = WebLoadState.Loaded
                    // After a valid new page finishes, clear the back list so old page history does not remain without affecting the current page.
                    runCatching { view?.clearHistory() }
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (!isActive(entryId, clientGeneration)) return
                if (request?.isForMainFrame != true) return
                val statusCode = errorResponse?.statusCode ?: 0
                if (statusCode >= 400) {
                    reportError(
                        entryId,
                        clientGeneration,
                        WebLoadState.Error(
                            kind = WebErrorKind.HTTP,
                            message = UiText(R.string.web_error_http, listOf(statusCode)),
                        ),
                    )
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (!isActive(entryId, clientGeneration)) return
                if (request?.isForMainFrame != true) return
                reportError(
                    entryId,
                    clientGeneration,
                    mapNetworkError(error?.errorCode ?: 0),
                )
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?,
            ) {
                // Always cancel any certificate/TLS error and never proceed; cancel first, then check whether it is a stale callback.
                handler?.cancel()
                if (!isActive(entryId, clientGeneration)) return
                reportError(
                    entryId,
                    clientGeneration,
                    WebLoadState.Error(
                        kind = WebErrorKind.TLS,
                        message = UiText(R.string.web_error_tls_certificate),
                    ),
                )
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (!isActive(entryId, clientGeneration)) return true
                handleRendererGone(entryId, clientGeneration)
                return true
            }
        }
    }

    private fun createChromeClient(entryId: String, clientGeneration: Long): WebChromeClient {
        return object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!isActive(entryId, clientGeneration)) return
                if (!title.isNullOrBlank()) {
                    onPageTitle(entryId, title)
                }
            }
        }
    }

    private fun handleRendererGone(entryId: String, clientGeneration: Long) {
        if (!isActive(entryId, clientGeneration)) return
        loadState = WebLoadState.Error(
            kind = WebErrorKind.RENDERER,
            message = UiText(R.string.web_error_renderer),
        )
        generation++
        loadedEntryId = null
        val old = webView
        (old.parent as? ViewGroup)?.removeView(old)
        runCatching { old.destroy() }
        webView = createWebView()
        webViewInstance++
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        // Use the app theme explicitly: the plain application context does not inherit the
        // manifest theme, so its isLightTheme attribute would stay light and WebView would
        // report prefers-color-scheme: light even in dark mode. The theme wrapper also keeps
        // the WebView independent of any Activity instance.
        return WebView(webViewContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true

            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            settings.setJavaScriptCanOpenWindowsAutomatically(false)

            // Enable Safe Browsing on supported newer WebView versions; older implementations ignore failures.
            runCatching { settings.setSafeBrowsingEnabled(true) }

            applyDarkMode(settings, lastNightMode)

            // Do not register any JavascriptInterface/JS bridge, and do not clear cookies/WebStorage.
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
    }

    private fun mapNetworkError(errorCode: Int): WebLoadState.Error {
        return when (errorCode) {
            WebViewClient.ERROR_HOST_LOOKUP -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_host_lookup),
            )

            WebViewClient.ERROR_TIMEOUT -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_timeout),
            )

            WebViewClient.ERROR_CONNECT -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_connect),
            )

            WebViewClient.ERROR_PROXY_AUTHENTICATION -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_proxy_auth),
            )

            WebViewClient.ERROR_REDIRECT_LOOP -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_redirect_loop),
            )

            WebViewClient.ERROR_UNSUPPORTED_SCHEME -> WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = UiText(R.string.web_error_unsupported_scheme),
            )

            WebViewClient.ERROR_BAD_URL -> WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = UiText(R.string.web_error_bad_url),
            )

            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> WebLoadState.Error(
                kind = WebErrorKind.TLS,
                message = UiText(R.string.web_error_ssl_handshake),
            )

            WebViewClient.ERROR_AUTHENTICATION -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_auth),
            )

            else -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = UiText(R.string.web_error_network),
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun applyDarkMode(settings: WebSettings, night: Boolean) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                // Current non-deprecated API; WebView only darkens pages that do not provide
                // their own dark theme and only when the content author allows algorithmic darkening.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, night)
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                // Older WebView darkening model; FORCE_DARK_AUTO follows the app's night mode.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                    WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_AUTO)
                }
            }
        }
    }

    private fun isHttpsUrl(url: String): Boolean {
        return runCatching { android.net.Uri.parse(url).scheme.equals("https", ignoreCase = true) }
            .getOrDefault(false)
    }

    private class ThemedContext(base: Context) : ContextWrapper(base) {
        private var themed: ContextThemeWrapper? = null

        override fun getTheme(): android.content.res.Resources.Theme {
            return (themed ?: ContextThemeWrapper(baseContext, R.style.Theme_Collab).also { themed = it }).theme
        }

        fun invalidateTheme() {
            themed = null
        }
    }

    private companion object {
        fun isNightMode(configuration: Configuration): Boolean {
            return (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }
}

enum class WebErrorKind {
    NETWORK,
    HTTP,
    TLS,
    BLOCKED,
    RENDERER,
}

sealed interface WebLoadState {
    data object Idle : WebLoadState
    data object Loading : WebLoadState
    data object Loaded : WebLoadState
    data class Error(
        val kind: WebErrorKind,
        val message: UiText,
    ) : WebLoadState
}
