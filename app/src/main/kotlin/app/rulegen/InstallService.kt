package app.rulegen

import android.os.ParcelFileDescriptor
import kotlin.system.exitProcess

/** 由 Shizuku 在独立进程中以 shell（或 root）身份运行。 */
class InstallService : IInstallService.Stub() {
    override fun destroy() {
        exitProcess(0)
    }

    /** APK 内容经标准输入传给 pm，这样 shell 不需要读取应用的私有目录。 */
    override fun install(apk: ParcelFileDescriptor, size: Long): String = try {
        val process = ProcessBuilder("pm", "install", "-r", "-S", size.toString()).redirectErrorStream(true).start()
        ParcelFileDescriptor.AutoCloseInputStream(apk).use { input ->
            process.outputStream.use { input.copyTo(it) }
        }
        val output = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        output
    } catch (e: Exception) {
        "安装失败: ${e.message}"
    }
}
