package app.rulegen

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.core.content.pm.PackageInfoCompat
import rikka.shizuku.Shizuku
import rulegen.UpdateCheck
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 从本仓库的 GitHub Releases 检查并下载新版本，通过 Shizuku 静默安装。
 * Shizuku 不可用时，打开浏览器手动下载。公开方法都在主线程调用。
 * 启动时的自动检查在 isBusy 返回 true（正在自动操作）时暂不安装，因为安装会结束应用进程。
 * 用户手动点“检查更新”时总是安装；规则已随时保存在历史里。
 */
class Updater(
    private val activity: Activity,
    private val isBusy: () -> Boolean,
    private val show: (String) -> Unit,
) {
    private var working = false
    private var requestedByUser = false
    private var pending: UpdateCheck.Release? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code != REQUEST_CODE) return@OnRequestPermissionResultListener
        val release = pending ?: return@OnRequestPermissionResultListener
        if (result == PackageManager.PERMISSION_GRANTED) downloadAndInstall(release)
        else finish("未获得 Shizuku 授权，点“检查更新”可重试")
    }

    init { Shizuku.addRequestPermissionResultListener(permissionListener) }

    fun dispose() { Shizuku.removeRequestPermissionResultListener(permissionListener) }

    /** manual：用户点按钮触发。只有手动触发时才会跳转浏览器。 */
    fun checkForUpdate(manual: Boolean) {
        // 等待授权时允许手动重试，避免授权弹窗没有回调时卡住
        if (working && !(manual && pending != null)) return
        working = true
        requestedByUser = manual
        pending = null
        show("正在检查更新……")
        thread {
            val result = runCatching { UpdateCheck.parse(open(LATEST_URL).inputStream.bufferedReader().use { it.readText() }) }
            activity.runOnUiThread {
                val release = result.getOrNull()
                val current = PackageInfoCompat.getLongVersionCode(
                    activity.packageManager.getPackageInfo(activity.packageName, 0),
                )
                when {
                    release == null -> finish("检查更新失败（网络问题，或还没有发布版本）")
                    release.versionCode <= current -> finish("已是最新版本（$current）")
                    else -> prepare(release, manual)
                }
            }
        }
    }

    private fun prepare(release: UpdateCheck.Release, manual: Boolean) {
        val ready = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)
        when {
            !ready -> {
                finish("发现新版本 ${release.versionCode}。Shizuku 未运行，点“检查更新”可到浏览器下载")
                if (manual) runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.apkUrl)))
                }
            }
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> downloadAndInstall(release)
            else -> {
                pending = release
                show("发现新版本 ${release.versionCode}，请允许 Shizuku 授权")
                Shizuku.requestPermission(REQUEST_CODE)
            }
        }
    }

    private fun downloadAndInstall(release: UpdateCheck.Release) {
        pending = null
        show("正在下载新版本 ${release.versionCode}……")
        thread {
            val file = File(activity.cacheDir, "update.apk")
            val result = runCatching {
                open(release.apkUrl).inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
                check(file.length() == release.size) { "下载不完整" }
            }
            activity.runOnUiThread {
                result.fold({ install(file) }, { finish("下载失败: ${it.message}") })
            }
        }
    }

    private fun install(file: File) {
        if (!requestedByUser && isBusy()) {
            finish("新版本已下载。点菜单里的“检查更新”即可安装")
            return
        }
        show("正在安装，完成后应用会关闭，请重新打开")
        val args = Shizuku.UserServiceArgs(ComponentName(activity.packageName, InstallService::class.java.name))
            .daemon(false)
            .processNameSuffix("installer")
            .tag("installer")
            .version(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val connection = this
                thread {
                    val result = runCatching {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                            IInstallService.Stub.asInterface(binder).install(it, file.length())
                        }
                    }.getOrElse { "安装失败: ${it.message}" }
                    activity.runOnUiThread {
                        runCatching { Shizuku.unbindUserService(args, connection, true) }
                        finish(result)
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {}
        }
        runCatching { Shizuku.bindUserService(args, connection) }
            .onFailure { finish("无法启动安装服务: ${it.message}") }
    }

    private fun finish(message: String) {
        working = false
        pending = null
        show(message)
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "anirule-updater")
        check(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
        return connection
    }

    private companion object {
        const val LATEST_URL = "https://api.github.com/repos/nlhaiuy/anirule/releases/latest"
        const val REQUEST_CODE = 1001
    }
}
