package app.rulegen

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.json.JSONTokener
import rulegen.CaptureRecord
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** WebView 与注入脚本之间的桥。除 callBlocking 外都在主线程调用。 */
@SuppressLint("SetJavaScriptEnabled")
class Browser(
    private val web: WebView,
    private val captureJs: String,
    private val onProgress: (Int) -> Unit,
    private val onUrl: (String) -> Unit,
    /** 在 WebView 的 JS 线程回调。 */
    private val onRecord: (CaptureRecord) -> Unit,
    /** 页面和内嵌框架请求的每个地址，在 WebView 的网络线程回调。 */
    private val onResource: (String) -> Unit,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val defaultUa: String = web.settings.userAgentString

    @Volatile var loading = false
        private set
    @Volatile var lastActivity = 0L
        private set
    /** 有新请求或页面跳转、还没重新识别过。 */
    @Volatile var dirty = false

    private inner class Bridge {
        @JavascriptInterface
        fun onEvent(json: String) {
            val record = runCatching {
                val o = JSONObject(json)
                val headers = HashMap<String, String>()
                o.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
                CaptureRecord(
                    o.optString("type"), o.optString("url"), o.optString("method", "GET"), headers,
                    o.optString("body"), if (o.has("status")) o.optInt("status") else null,
                    o.optString("response"), o.optString("page"),
                )
            }.getOrNull() ?: return
            touch()
            if (record.type != "nav") onRecord(record)
        }
    }

    init {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.addJavascriptInterface(Bridge(), "AndroidRG")
        val early = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (early) WebViewCompat.addDocumentStartJavaScript(web, captureJs, setOf("*"))
        web.webViewClient = object : WebViewClient() {
            // 拦下应用跳转链接（intent:// 等），避免变成错误页
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme !in setOf("http", "https")

            // 只旁观，返回 null 让请求照常进行
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                onResource(request.url.toString())
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loading = true
                touch()
                // 旧版 WebView 的退路：稍晚注入，可能漏掉最早的请求
                if (!early) view.evaluateJavascript(captureJs, null)
                url?.let(onUrl)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                loading = false
                touch()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                touch()
                url?.let(onUrl)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) = onProgress(newProgress)
        }
    }

    private fun touch() {
        lastActivity = System.currentTimeMillis()
        dirty = true
    }

    fun setDesktop(desktop: Boolean) {
        web.settings.userAgentString = if (desktop) DESKTOP_UA else defaultUa
        web.settings.useWideViewPort = desktop
        web.settings.loadWithOverviewMode = desktop
    }

    fun load(url: String) {
        loading = true
        touch()
        web.loadUrl(url)
    }

    val url: String get() = web.url.orEmpty()

    fun evaluate(fn: String, vararg args: String, result: (String) -> Unit = {}) {
        val joined = args.joinToString(",") { JSONObject.quote(it) }
        val js = "(function(){try{return String(__rg.$fn($joined))}catch(e){return 'error:'+e}})()"
        web.evaluateJavascript(js) { raw ->
            result(runCatching { JSONTokener(raw ?: "null").nextValue() as? String }.getOrNull().orEmpty())
        }
    }

    /** 只能在后台线程调用。 */
    fun callBlocking(fn: String, vararg args: String): String {
        var out = ""
        val latch = CountDownLatch(1)
        ui.post { evaluate(fn, *args) { out = it; latch.countDown() } }
        return if (latch.await(10, TimeUnit.SECONDS)) out else ""
    }

    private companion object {
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
