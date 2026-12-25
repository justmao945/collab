package app.omp.collab.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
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
import app.omp.collab.CollabEntry

/**
 * 单 WebView 控制器：负责加载、隔离旧回调、错误归类与安全策略。
 * 不保存页面状态到 Bundle；Activity 重建后由 ViewModel 恢复条目，再按条目 URL 重新加载。
 */
class CollabWebController(
    private val context: Context,
    private val onPageTitle: (entryId: String, title: String) -> Unit,
) {

    var webView by mutableStateOf(createWebView())
        private set

    // 渲染进程异常重建 WebView 时递增，供 Compose 以 key 重新挂载。
    var webViewInstance by mutableIntStateOf(0)
        private set

    var loadState by mutableStateOf<WebLoadState>(WebLoadState.Idle)
        private set

    // 当前已发起加载的条目 id；仅在条目 id 变化或显式刷新/重试时加载。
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

    // 离开 WEB 页面：只 detach，不销毁；清空跨会话导航历史。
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

        // 切换条目：停止旧加载、清空旧历史，再装载原始 URL 字符串。
        runCatching { wv.stopLoading() }
        runCatching { wv.clearHistory() }
        wv.webViewClient = createClient(entry.id, currentGeneration)
        wv.webChromeClient = createChromeClient(entry.id, currentGeneration)

        if (!isHttpsUrl(entry.url)) {
            loadState = WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = "已阻止不安全的链接（仅支持 HTTPS）",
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
                // 阻止 http/file/content/intent/javascript 等非 HTTPS 导航。
                if (request.isForMainFrame) {
                    reportError(
                        entryId,
                        clientGeneration,
                        WebLoadState.Error(
                            kind = WebErrorKind.BLOCKED,
                            message = "已阻止不安全的链接（仅支持 HTTPS）",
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
                // 只代表主文档加载完成，不代表房间/会话有效；不覆盖已报告的错误。
                if (loadState is WebLoadState.Loading) {
                    loadState = WebLoadState.Loaded
                    // 有效新页面完成后再清空 back list，旧会话历史不残留，且不影响当前页。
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
                            message = "页面加载失败（HTTP $statusCode）",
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
                // 任何证书/TLS 错误一律取消，绝不 proceed；先取消再判断是否为旧回调。
                handler?.cancel()
                if (!isActive(entryId, clientGeneration)) return
                reportError(
                    entryId,
                    clientGeneration,
                    WebLoadState.Error(
                        kind = WebErrorKind.TLS,
                        message = "无法建立安全连接（证书或 TLS 错误）",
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
            message = "页面渲染进程异常，请重试",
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
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true

            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            settings.setJavaScriptCanOpenWindowsAutomatically(false)

            // Safe Browsing 在支持的新版 WebView 上启用；旧实现忽略失败。
            runCatching { settings.setSafeBrowsingEnabled(true) }

            // 不注册任何 JavascriptInterface/JS bridge，不清理 Cookie/WebStorage。
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
    }

    private fun mapNetworkError(errorCode: Int): WebLoadState.Error {
        return when (errorCode) {
            WebViewClient.ERROR_HOST_LOOKUP -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "无法解析服务器地址",
            )

            WebViewClient.ERROR_TIMEOUT -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "连接服务器超时",
            )

            WebViewClient.ERROR_CONNECT -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "无法连接到服务器",
            )

            WebViewClient.ERROR_PROXY_AUTHENTICATION -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "代理服务器需要身份验证",
            )

            WebViewClient.ERROR_REDIRECT_LOOP -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "页面重定向次数过多",
            )

            WebViewClient.ERROR_UNSUPPORTED_SCHEME -> WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = "不支持的链接类型",
            )

            WebViewClient.ERROR_BAD_URL -> WebLoadState.Error(
                kind = WebErrorKind.BLOCKED,
                message = "链接格式无效",
            )

            WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> WebLoadState.Error(
                kind = WebErrorKind.TLS,
                message = "无法建立安全连接",
            )

            WebViewClient.ERROR_AUTHENTICATION -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "服务器身份验证失败",
            )

            else -> WebLoadState.Error(
                kind = WebErrorKind.NETWORK,
                message = "网络加载失败",
            )
        }
    }

    private fun isHttpsUrl(url: String): Boolean {
        return runCatching { android.net.Uri.parse(url).scheme.equals("https", ignoreCase = true) }
            .getOrDefault(false)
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
        val message: String,
    ) : WebLoadState
}
