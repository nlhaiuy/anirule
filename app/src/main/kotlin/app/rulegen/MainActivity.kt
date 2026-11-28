package app.rulegen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.PackageInfoCompat
import rulegen.Progress
import rulegen.Stage
import rulegen.StageState

/**
 * 主体是一个浏览器。点“自动生成”由应用操作网页；任何一步卡住时直接在网页里手动操作，
 * 识别会继续进行，下方实时显示三个阶段的进度。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var browser: Browser
    private lateinit var store: RuleStore
    private lateinit var address: EditText
    private lateinit var loadingBar: ProgressBar
    private lateinit var banner: TextView
    private lateinit var stages: TextView
    private lateinit var hint: TextView
    private lateinit var auto: Button
    private lateinit var copy: Button
    private lateinit var share: Button
    private var updater: Updater? = null
    @Volatile private var session: Session? = null
    private var status = ""
    private val log = ArrayDeque<String>()

    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private var keyword: String
        get() = prefs.getString("keyword", null) ?: KEYWORDS.first()
        set(value) { prefs.edit().putString("keyword", value).apply() }
    private var desktop: Boolean
        get() = prefs.getBoolean("desktop", true)
        set(value) { prefs.edit().putBoolean("desktop", value).apply() }

    private val hideBanner = Runnable { banner.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = RuleStore(this)
        buildViews()
        val captureJs = assets.open("capture.js").bufferedReader().use { it.readText() }
        browser = Browser(
            web, captureJs,
            onProgress = {
                loadingBar.progress = it
                loadingBar.visibility = if (it in 1..99) View.VISIBLE else View.INVISIBLE
            },
            onUrl = { if (!address.hasFocus() && it.startsWith("http")) address.setText(it) },
            onRecord = { session?.receive(it) },
        )
        browser.setDesktop(desktop)
        address.setText(prefs.getString("url", ""))
        render()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack()
                else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        // 安装更新会结束应用，识别进行到一半时先不装
        updater = Updater(this, isBusy = ::busy, show = ::showBanner).also { it.checkForUpdate(manual = false) }
    }

    private fun busy(): Boolean {
        val current = session ?: return false
        return current.autoRunning || (current.latest.rule != null && !current.latest.complete)
    }

    // ---------- 界面 ----------

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun button(label: String, action: (View) -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setOnClickListener(action)
    }

    private fun row(vararg views: Pair<View, Float>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for ((view, weight) in views) {
            addView(view, LinearLayout.LayoutParams(if (weight > 0) 0 else WRAP_CONTENT, WRAP_CONTENT, weight))
        }
    }

    private fun buildViews() {
        address = EditText(this).apply {
            hint = "输入网站网址"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSingleLine()
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_GO) open(autoStart = false)
                action == EditorInfo.IME_ACTION_GO
            }
        }
        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
        }
        banner = TextView(this).apply {
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
        }
        web = WebView(this)
        stages = TextView(this).apply { textSize = 16f }
        hint = TextView(this).apply {
            textSize = 13f
            maxLines = 4
            setPadding(0, dp(4), 0, dp(4))
        }
        auto = button("自动生成") {
            val current = session
            if (current != null && current.autoRunning) {
                current.stopAuto()
                status = "正在停止……"
                render()
            } else open(autoStart = true)
        }
        copy = button("复制规则") { exportText()?.let(::copyText) }
        share = button("分享") { exportText()?.let(::shareText) }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(stages)
            addView(hint)
            addView(row(auto to 2f, copy to 1.4f, share to 1f))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row(address to 1f, button("打开") { open(autoStart = false) } to 0f, button("菜单", ::showMenu) to 0f))
            addView(loadingBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))
            addView(banner)
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(panel)
        })
    }

    private fun showBanner(text: String) {
        banner.removeCallbacks(hideBanner)
        banner.text = text
        banner.visibility = View.VISIBLE
        if (text.startsWith("已是最新") || text.startsWith("检查更新失败")) banner.postDelayed(hideBanner, 5_000)
    }

    private fun mark(name: String, stage: Stage?) = when (stage?.state) {
        StageState.DONE -> "✅ $name"
        StageState.PROBLEM -> "⚠️ $name"
        StageState.NOT_NEEDED -> "➖ $name"
        else -> "⬜ $name"
    }

    private fun render() {
        val current = session
        val progress = current?.latest
        stages.text = listOf(
            mark("搜索", progress?.search), mark("详情", progress?.detail), mark("播放", progress?.play),
        ).joinToString("    ")
        val problem = progress?.let { p ->
            listOf(p.search, p.detail, p.play).firstOrNull { it.state == StageState.PROBLEM }?.detail
        }
        hint.text = listOfNotNull(
            status.ifEmpty { null },
            problem,
            if (progress == null) "输入网址后点“自动生成”；想自己操作就点“打开”"
            else progress.hint.takeUnless { current.autoRunning },
        ).joinToString("\n")
        auto.text = if (current?.autoRunning == true) "停止" else "自动生成"
        copy.isEnabled = progress?.rule != null
        share.isEnabled = progress?.rule != null
    }

    private fun note(text: String) {
        log.addLast(text)
        while (log.size > 40) log.removeFirst()
    }

    // ---------- 识别 ----------

    private fun normalized(input: String): String? {
        val text = input.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        val url = if (text.startsWith("http://") || text.startsWith("https://")) text else "https://$text"
        return url.takeIf { android.net.Uri.parse(it).host?.contains('.') == true }
    }

    /** 网址还是当前页面时沿用已有进度，否则开始识别新站点。 */
    private fun open(autoStart: Boolean) {
        val url = normalized(address.text.toString())
        if (url == null) {
            toast("请输入正确的网址")
            return
        }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        address.clearFocus()
        val current = session
        val same = current != null && (url == current.home || url == browser.url)
        val target = if (same && autoStart) current!! else newSession(url).also { browser.load(url) }
        if (autoStart) {
            status = ""
            target.startAuto()
        }
        render()
    }

    private fun newSession(url: String): Session {
        session?.close()
        status = ""
        log.clear()
        prefs.edit().putString("url", url).apply()
        lateinit var created: Session
        created = Session(
            url, keyword, browser,
            onChanged = { onProgress(created, it) },
            onStatus = { status = it; note(it); render() },
            onAutoEnd = { status = it.takeUnless { text -> text == created.latest.hint }.orEmpty(); note(it); render() },
        )
        session = created
        return created
    }

    private fun onProgress(from: Session, progress: Progress) {
        if (from !== session) return
        progress.rule?.let { rule ->
            runCatching { store.save(from.id, rule, progress.complete) }
                .onFailure { note("保存失败：${it.message}") }
        }
        note("搜索 ${progress.search.state} ${progress.search.detail} / 详情 ${progress.detail.state} ${progress.detail.detail} / 播放 ${progress.play.state}")
        // 用户接手完成了某一步时，之前的失败提示已经过时
        if (!from.autoRunning) status = ""
        render()
    }

    private fun restart() {
        val url = session?.home ?: normalized(address.text.toString()) ?: return
        address.setText(url)
        newSession(url)
        browser.load(url)
        render()
    }

    // ---------- 菜单 ----------

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            val items = listOf<Pair<String, () -> Unit>>(
                "历史规则" to ::showHistory,
                "重新开始识别" to ::restart,
                "测试关键词：$keyword" to ::chooseKeyword,
                (if (desktop) "切换到手机版网页" else "切换到电脑版网页") to {
                    desktop = !desktop
                    browser.setDesktop(desktop)
                    restart()
                },
                "复制诊断信息" to { copyText(diagnostics()) },
                "检查更新" to { updater?.checkForUpdate(manual = true); Unit },
            )
            items.forEachIndexed { index, (title, _) -> menu.add(0, index, index, title) }
            setOnMenuItemClickListener { items[it.itemId].second(); true }
        }.show()
    }

    private fun chooseKeyword() {
        val options = (KEYWORDS + "自己输入……").toTypedArray()
        AlertDialog.Builder(this).setTitle("选一个这个站点能搜到的番名")
            .setItems(options) { _, index ->
                if (index < KEYWORDS.size) useKeyword(KEYWORDS[index]) else {
                    val input = EditText(this).apply { setSingleLine() }
                    AlertDialog.Builder(this).setTitle("输入番名").setView(input)
                        .setPositiveButton("确定") { _, _ ->
                            input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(::useKeyword)
                        }
                        .setNegativeButton("取消", null).show()
                }
            }.show()
    }

    private fun useKeyword(value: String) {
        keyword = value
        if (session != null) restart()
    }

    private fun showHistory() {
        val items = store.list()
        if (items.isEmpty()) {
            toast("还没有生成过规则")
            return
        }
        AlertDialog.Builder(this).setTitle("历史规则")
            .setItems(items.map { it.title }.toTypedArray()) { _, index ->
                val item = items[index]
                AlertDialog.Builder(this).setTitle(item.title)
                    .setPositiveButton("复制") { _, _ -> copyText(item.file.readText()) }
                    .setNeutralButton("分享") { _, _ -> shareText(item.file.readText()) }
                    .setNegativeButton("删除") { _, _ -> item.file.delete() }
                    .show()
            }.show()
    }

    private fun diagnostics(): String {
        val version = PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(packageName, 0))
        return (listOf(
            "版本 $version，Android ${Build.VERSION.RELEASE}，${if (desktop) "电脑版" else "手机版"}网页",
            "站点 ${session?.home.orEmpty()}",
            "当前页面 ${browser.url}",
            "关键词 $keyword，模式 ${session?.latest?.mode}",
        ) + log).joinToString("\n")
    }

    // ---------- 导出 ----------

    private fun exportText(): String? = session?.latest?.rule?.let(store::export)

    private fun copyText(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("anirule", text))
        toast("已复制")
    }

    private fun shareText(text: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "分享"))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        session?.close()
        updater?.dispose()
        web.destroy()
        super.onDestroy()
    }

    private companion object {
        val KEYWORDS = listOf("葬送的芙莉莲", "孤独摇滚", "药屋少女的呢喃", "咒术回战", "鬼灭之刃")
    }
}
