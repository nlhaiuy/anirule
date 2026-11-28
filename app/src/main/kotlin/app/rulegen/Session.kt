package app.rulegen

import android.os.Handler
import android.os.Looper
import rulegen.Analyzer
import rulegen.Autopilot
import rulegen.CaptureRecord
import rulegen.Pilot
import rulegen.Progress
import rulegen.SiteMeta
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 针对一个站点的一次识别。Analyzer 只在 worker 线程上访问；
 * 公开方法（receive 除外）在主线程调用，回调也在主线程。
 */
class Session(
    val home: String,
    val keyword: String,
    private val browser: Browser,
    private val onChanged: (Progress) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onAutoEnd: (String) -> Unit,
) {
    val id = System.currentTimeMillis()
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val analyzer = Analyzer(keyword)
    private var named = false

    @Volatile var latest: Progress = analyzer.snapshot()
        private set
    @Volatile private var closed = false

    // 以下两项只在 worker 线程访问：正在等待原始内容的页面
    private var rawUrl: String? = null
    private var rawSince = 0L

    private var lastScan = System.currentTimeMillis()
    private var scanning = false

    private var autoCancel: java.util.concurrent.atomic.AtomicBoolean? = null
    val autoRunning: Boolean get() = autoCancel != null

    private val ticker = object : Runnable {
        override fun run() {
            if (closed) return
            maybeScan()
            ui.postDelayed(this, 500)
        }
    }

    init { ui.post(ticker) }

    private fun work(block: () -> Unit) {
        if (closed) return
        runCatching {
            worker.execute {
                // 站点返回的内容千奇百怪，解析出错不能让应用崩溃
                runCatching { block(); publish() }
                    .onFailure { e -> ui.post { if (!closed) onStatus("识别出错：${e.message}") } }
            }
        }
    }

    private fun publish() {
        val next = analyzer.snapshot()
        if (next == latest) return
        latest = next
        ui.post { if (!closed) onChanged(next) }
    }

    @Volatile var resourceReport: List<String> = emptyList()
        private set

    fun resource(url: String) = work {
        analyzer.resource(url)
        resourceReport = analyzer.resourceReport()
    }

    fun receive(record: CaptureRecord) = work {
        val waiting = rawUrl
        if (waiting != null && record.type == "fetch" && record.method == "GET" && Analyzer.samePage(record.url, waiting)) {
            analyzer.raw(waiting, record.response.takeIf { record.status in 200..299 })
            rawUrl = null
            browser.dirty = true
        } else analyzer.add(record)
    }

    /** 页面稳定下来后识别一次；请求不停的页面也至少每 4 秒识别一次。 */
    private fun maybeScan() {
        val now = System.currentTimeMillis()
        val quiet = !browser.loading && now - browser.lastActivity > 900
        val due = (quiet && (browser.dirty || now - lastScan > 2_500)) || now - lastScan > 4_000
        val url = browser.url
        if (!due || scanning || !url.startsWith("http")) return
        lastScan = now
        scanning = true
        browser.dirty = false
        browser.evaluate("dom") { dom ->
            scanning = false
            if (browser.url == url) work { scan(url, dom) }
        }
    }

    private fun scan(url: String, dom: String) {
        if (dom.isEmpty() || dom.startsWith("error:")) return
        if (!named) {
            val meta = SiteMeta.extract(dom, url)
            analyzer.siteName = meta.name
            analyzer.iconUrl = meta.iconUrl
            named = true
        }
        val waiting = rawUrl
        if (waiting != null && System.currentTimeMillis() - rawSince > 10_000) {
            analyzer.raw(waiting, null)
            rawUrl = null
        }
        if (analyzer.needsRaw(url)) {
            if (rawUrl == null) {
                rawUrl = url
                rawSince = System.currentTimeMillis()
                ui.post { if (!closed && browser.url == url) browser.evaluate("rawFetch", url) }
            }
            return
        }
        analyzer.page(url, dom)
    }

    fun startAuto() {
        if (autoRunning) return
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        autoCancel = cancel
        thread {
            val message = runCatching { Autopilot.run(pilot(cancel), keyword) }
                .getOrElse { "自动操作出错：${it.message}" }
            ui.post {
                if (autoCancel === cancel) autoCancel = null
                if (!closed) onAutoEnd(message)
            }
        }
    }

    fun stopAuto() {
        autoCancel?.set(true)
    }

    private fun pilot(cancel: java.util.concurrent.atomic.AtomicBoolean) = object : Pilot {
        override fun cancelled() = cancel.get() || closed

        override fun call(fn: String, vararg args: String) = if (cancelled()) "" else browser.callBlocking(fn, *args)

        override fun openHome() {
            val started = CountDownLatch(1)
            ui.post {
                if (!cancelled() && !Analyzer.samePage(browser.url, home)) browser.load(home)
                started.countDown()
            }
            started.await(5, TimeUnit.SECONDS)
            val deadline = System.currentTimeMillis() + 20_000
            while (!cancelled() && System.currentTimeMillis() < deadline) {
                if (!browser.loading && System.currentTimeMillis() - browser.lastActivity > 1_200) return
                Thread.sleep(200)
            }
        }

        override fun await(timeoutMs: Long, until: (Progress) -> Boolean): Progress {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!cancelled() && !until(latest) && System.currentTimeMillis() < deadline) Thread.sleep(200)
            return latest
        }

        override fun status(text: String) {
            ui.post { if (!cancelled()) onStatus(text) }
        }
    }

    fun close() {
        stopAuto()
        closed = true
        ui.removeCallbacks(ticker)
        worker.shutdown()
    }
}
