package com.vdfk.unihook.data

import android.content.Context
import android.os.Process
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.core.SafeModePolicy
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RootActions(context: Context, private val repository: UniHookRepository) {
    private val appContext = context.applicationContext

    suspend fun restart(packages: Set<String>, app: HookApp?): String {
        val eligible = repository.confirmedTargets(app)
        require(packages.isNotEmpty() && packages.all { it in eligible }) { "目标已离开作用域，请重新选择" }
        val trippedPackages = repository.state.value.safeMode.trippedTargets
            .mapTo(mutableSetOf()) { it.packageName }
        val failures = mutableListOf<String>()
        var stoppedCount = 0
        for (name in packages) {
            try {
                // Planned user restarts clear non-tripped guard counters so rapid consecutive
                // restarts do not falsely trip Safe Mode; tripped targets keep their guard intact.
                val clearGuard = SafeModePolicy.isProtected(name) && name !in trippedPackages
                val output = execute(buildRestartCommand(name, user, clearSafeModeGuard = clearGuard))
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

        fun buildRestartCommand(
            packageName: String,
            userId: Int,
            clearSafeModeGuard: Boolean = false,
        ): String {
            val quoted = "'" + packageName.replace("'", "'\\''") + "'"
            val guardCleanup = if (clearSafeModeGuard) {
                val guardName = SafeModePolicy.GUARD_FILE_NAME
                val safePkg = packageName.replace("'", "'\\''")
                val cacheGuard = "'/data/user_de/$userId/$safePkg/cache/$guardName'"
                val rootGuard = "'/data/user_de/$userId/$safePkg/$guardName'"
                val magic = SafeModePolicy.GUARD_MAGIC
                val version = SafeModePolicy.GUARD_FORMAT_VERSION
                val recordBytes = SafeModePolicy.GUARD_RECORD_BYTES
                val threshold = SafeModePolicy.TRIP_THRESHOLD
                // Verify the on-disk binary guard header before deleting so an in-flight or
                // failed async trip report can never let a manual restart erase an active,
                // threshold-reached, or corrupt Safe Mode sentinel.
                "for _g in $cacheGuard $rootGuard; do " +
                    "if [ -f \"\$_g\" ]; then " +
                    "_sz=\$(wc -c < \"\$_g\" 2>/dev/null | tr -d ' \\t\\r\\n'); " +
                    "if [ \"\$_sz\" = \"$recordBytes\" ]; then " +
                    "set -- \$(od -An -tu4 -N32 \"\$_g\" 2>/dev/null); " +
                    "if [ \"\$#\" -eq 8 ] && [ \"\$1\" = \"$magic\" ] && [ \"\$2\" = \"$version\" ] " +
                    "&& [ \"\$4\" = \"0\" ] && [ \"\$7\" -lt $threshold ] && [ \"\$8\" = \"0\" ] 2>/dev/null; then " +
                    "rm -f \"\$_g\"; " +
                    "fi; fi; fi; done; "
            } else {
                ""
            }
            return if (packageName in PERSISTENT_PACKAGES) {
                "if pidof $quoted >/dev/null 2>&1; then " +
                    "${guardCleanup}kill \$(pidof $quoted) && echo '$MARKER_STOPPED'; " +
                    "else echo '$MARKER_NOT_RUNNING'; fi"
            } else {
                "if pidof $quoted >/dev/null 2>&1; then " +
                    "${guardCleanup}am force-stop --user $userId $quoted && echo '$MARKER_STOPPED'; " +
                    "else echo '$MARKER_NOT_RUNNING'; fi"
            }
        }
    }
}
