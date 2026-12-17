package com.vdfk.unihook.data

import android.content.Context
import android.os.Process
import com.vdfk.unihook.core.HookApp
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RootActions(context: Context, private val repository: UniHookRepository) {
    private val appContext = context.applicationContext

    suspend fun restart(packages: Set<String>, app: HookApp?): String {
        val eligible = repository.confirmedTargets(app)
        require(packages.isNotEmpty() && packages.all { it in eligible }) { "目标已离开作用域，请重新选择" }
        val failures = mutableListOf<String>()
        var stoppedCount = 0
        for (name in packages) {
            try {
                val output = execute(buildRestartCommand(name, user))
                if (output.contains(MARKER_STOPPED)) {
                    stoppedCount++
                }
            } catch (error: Exception) {
                failures += "$name：${error.message}"
            }
        }
        check(failures.isEmpty()) {
            if (stoppedCount > 0) {
                "已重启 $stoppedCount 个应用\n${failures.joinToString("\n")}"
            } else {
                failures.joinToString("\n")
            }
        }
        return if (stoppedCount > 0) "已重启目标应用" else "目标应用未运行，无需重启"
    }

    suspend fun openCrx(packageName: String) {
        require(packageName in repository.confirmedTargets(HookApp.EDGE)) { "此版本不在作用域中" }
        val component = "$packageName/${HookApp.CRX_ACTIVITY}"
        execute("am start -W --user $user -n ${quote(component)} --es install_by_crx_button_text ${quote("选择 .crx 文件")} --es install_by_crx_title ${quote("安装 CRX 扩展")}")
    }

    private val user get() = Process.myUid() / 100_000
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun execute(command: String): String = withContext(Dispatchers.IO) {
        val output = File.createTempFile("root-", ".log", appContext.cacheDir)
        try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).redirectOutput(output).start()
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("root 操作超时")
                }
                val message = output.bufferedReader().use { reader ->
                    val buffer = CharArray(8192)
                    val count = reader.read(buffer)
                    if (count > 0) String(buffer, 0, count).trim() else ""
                }
                check(process.exitValue() == 0 && !message.contains("Error:", true) && !message.contains("Exception", true)) {
                    message.ifBlank { "root 操作失败，请检查 root 授权" }
                }
                message
            } finally {
                process.destroy()
            }
        } finally {
            output.delete()
        }
    }

    internal companion object {
        const val MARKER_STOPPED = "__UNIHOOK_STOPPED__"
        const val MARKER_NOT_RUNNING = "__UNIHOOK_NOT_RUNNING__"
        private val PERSISTENT_PACKAGES = setOf("com.android.systemui", "com.miui.home")

        fun buildRestartCommand(packageName: String, userId: Int): String {
            val quoted = "'" + packageName.replace("'", "'\\''") + "'"
            return if (packageName in PERSISTENT_PACKAGES) {
                "if pidof $quoted >/dev/null 2>&1; then " +
                    "kill \$(pidof $quoted) && echo '$MARKER_STOPPED'; " +
                    "else echo '$MARKER_NOT_RUNNING'; fi"
            } else {
                "if pidof $quoted >/dev/null 2>&1; then " +
                    "am force-stop --user $userId $quoted && echo '$MARKER_STOPPED'; " +
                    "else echo '$MARKER_NOT_RUNNING'; fi"
            }
        }
    }
}
