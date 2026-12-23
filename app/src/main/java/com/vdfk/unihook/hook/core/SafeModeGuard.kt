package com.vdfk.unihook.hook.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import com.vdfk.unihook.config.NativeConfigStore
import com.vdfk.unihook.core.SafeModePolicy
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-local Arm-before-Hook / Disarm-after-Stable crash loop sentinel.
 *
 * Uses an atomic fixed-size binary guard file (same 48-byte little-endian layout as the C++
 * native guard in `core/safe_mode_guard.h`) so both Java and native processes share identical
 * crash-window, version-reset, and reset-epoch semantics without requiring `system_server` or root.
 */
internal object SafeModeGuard {
    private const val MAGIC = SafeModePolicy.GUARD_MAGIC
    private const val FORMAT_VERSION = SafeModePolicy.GUARD_FORMAT_VERSION
    private const val FLAG_SAFE_MODE_ACTIVE = SafeModePolicy.GUARD_FLAG_SAFE_MODE_ACTIVE
    private const val FLAG_EPOCH_ANCHORED = SafeModePolicy.GUARD_FLAG_EPOCH_ANCHORED
    private const val RECORD_BYTES = SafeModePolicy.GUARD_RECORD_BYTES
    private const val MAX_TRACE_BYTES = 512
    private const val MAX_TRACE_READ_BYTES = MAX_TRACE_BYTES * 4

    private val crashRecorderInstalled = AtomicBoolean(false)
    @Volatile private var crashRecordingActive = false
    @Volatile private var activeTraceFile: File? = null

    data class GuardRecord(
        val resetEpoch: Int = 0,
        val safeModeActive: Boolean = false,
        val epochAnchored: Boolean = false,
        val windowStartMs: Long = 0L,
        val unconfirmedBoots: Int = 0,
        val moduleVersion: Long = 0L,
        val targetVersion: Long = 0L,
    )

    sealed interface Decision {
        data object ProceedUnprotected : Decision
        data class ProceedArmed(val unconfirmedBoots: Int) : Decision
        data class Tripped(
            val newlyTripped: Boolean,
            val unconfirmedBoots: Int,
            val corruptGuard: Boolean = false,
        ) : Decision
    }

    fun resolveGuardDir(packageName: String, appInfo: ApplicationInfo?): File? {
        if (packageName == SafeModePolicy.SYSTEM_SERVER_PACKAGE) {
            return File("/data/system/unihook_safemode")
        }
        val baseDir = appInfo?.deviceProtectedDataDir?.takeIf { it.isNotBlank() }
            ?: appInfo?.dataDir?.takeIf { it.isNotBlank() }
            ?: return null
        return File(baseDir, "cache")
    }

    fun guardFile(dir: File): File = File(dir, SafeModePolicy.GUARD_FILE_NAME)

    fun crashTraceFile(dir: File): File = File(dir, SafeModePolicy.CRASH_TRACE_FILE_NAME)

    fun evaluateAndArm(
        file: File,
        safeModeEnabled: Boolean,
        remoteResetEpoch: Int,
        moduleVersion: Long,
        targetVersion: Long,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = SafeModePolicy.CRASH_WINDOW_MS,
        tripThreshold: Int = SafeModePolicy.TRIP_THRESHOLD,
        onIoError: ((String, Throwable) -> Unit)? = null,
    ): Decision {
        val maskedEpoch = remoteResetEpoch and SafeModePolicy.EPOCH_MASK
        if (!safeModeEnabled) {
            runCatching { file.delete() }
            return Decision.ProceedUnprotected
        }

        val existing = readRecord(file)
        if (existing is ReadResult.Unreadable) {
            // Storage/permission error reading guard file: fail-open with explicit diagnostic log
            // rather than silently breaking all hooks in the target process.
            onIoError?.invoke(
                "SafeMode guard unreadable at ${file.absolutePath}; proceeding unprotected",
                existing.error,
            )
            return Decision.ProceedUnprotected
        }

        if (existing is ReadResult.Corrupt) {
            // Fail-closed on corrupt guard state when writable so a damaged file never disables
            // protection. If we cannot replace it with an anchored record, unlink it and fail-open
            // with an explicit error log so the user is never permanently locked out of reset.
            val anchored = tryWriteRecord(
                file = file,
                record = GuardRecord(
                    resetEpoch = maskedEpoch,
                    safeModeActive = true,
                    epochAnchored = true,
                    windowStartMs = nowMs,
                    unconfirmedBoots = tripThreshold,
                    moduleVersion = moduleVersion,
                    targetVersion = targetVersion,
                ),
                onIoError = onIoError,
            )
            if (!anchored) {
                runCatching { file.delete() }
                onIoError?.invoke(
                    "SafeMode corrupt guard at ${file.absolutePath} could not be replaced; proceeding unprotected",
                    java.io.IOException("Failed to anchor corrupt SafeMode guard"),
                )
                return Decision.ProceedUnprotected
            }
            return Decision.Tripped(
                newlyTripped = true,
                unconfirmedBoots = tripThreshold,
                corruptGuard = true,
            )
        }

        val prev = (existing as? ReadResult.Valid)?.record
        val versionChanged = prev != null &&
            (prev.moduleVersion != moduleVersion || prev.targetVersion != targetVersion)
        val epochReset = prev != null &&
            prev.safeModeActive &&
            prev.epochAnchored &&
            prev.resetEpoch != maskedEpoch

        if (prev == null || versionChanged || epochReset) {
            val armed = GuardRecord(
                resetEpoch = maskedEpoch,
                safeModeActive = false,
                epochAnchored = false,
                windowStartMs = nowMs,
                unconfirmedBoots = 1,
                moduleVersion = moduleVersion,
                targetVersion = targetVersion,
            )
            if (!tryWriteRecord(file, armed, onIoError)) {
                return Decision.ProceedUnprotected
            }
            return Decision.ProceedArmed(unconfirmedBoots = 1)
        }

        if (prev.safeModeActive) {
            if (!prev.epochAnchored) {
                tryWriteRecord(
                    file = file,
                    record = prev.copy(
                        resetEpoch = maskedEpoch,
                        safeModeActive = true,
                        epochAnchored = true,
                    ),
                    onIoError = onIoError,
                )
            }
            return Decision.Tripped(
                newlyTripped = !prev.epochAnchored,
                unconfirmedBoots = prev.unconfirmedBoots,
            )
        }

        val hasActiveWindow = prev.unconfirmedBoots > 0 && prev.windowStartMs > 0L
        val elapsed = nowMs - prev.windowStartMs
        val withinWindow = hasActiveWindow && elapsed >= 0L && elapsed <= windowMs
        if (withinWindow && prev.unconfirmedBoots >= tripThreshold) {
            tryWriteRecord(
                file = file,
                record = prev.copy(
                    resetEpoch = maskedEpoch,
                    safeModeActive = true,
                    epochAnchored = true,
                ),
                onIoError = onIoError,
            )
            return Decision.Tripped(
                newlyTripped = true,
                unconfirmedBoots = prev.unconfirmedBoots,
            )
        }

        val nextBoots = if (withinWindow) prev.unconfirmedBoots + 1 else 1
        val nextWindowStart = if (withinWindow) prev.windowStartMs else nowMs
        val nextRecord = GuardRecord(
            resetEpoch = maskedEpoch,
            safeModeActive = false,
            epochAnchored = false,
            windowStartMs = nextWindowStart,
            unconfirmedBoots = nextBoots,
            moduleVersion = moduleVersion,
            targetVersion = targetVersion,
        )
        if (!tryWriteRecord(file, nextRecord, onIoError)) {
            return Decision.ProceedUnprotected
        }
        return Decision.ProceedArmed(unconfirmedBoots = nextBoots)
    }

    fun disarm(
        file: File,
        remoteResetEpoch: Int,
        moduleVersion: Long,
        targetVersion: Long,
        onIoError: ((String, Throwable) -> Unit)? = null,
    ): Boolean {
        return tryWriteRecord(
            file = file,
            record = GuardRecord(
                resetEpoch = remoteResetEpoch and SafeModePolicy.EPOCH_MASK,
                safeModeActive = false,
                epochAnchored = false,
                windowStartMs = 0L,
                unconfirmedBoots = 0,
                moduleVersion = moduleVersion,
                targetVersion = targetVersion,
            ),
            onIoError = onIoError,
        )
    }

    fun scheduleDisarm(
        file: File,
        traceFile: File,
        remoteResetEpoch: Int,
        moduleVersion: Long,
        targetVersion: Long,
        logger: HookLogger,
        delayMs: Long = SafeModePolicy.HEALTHY_STABLE_DELAY_MS,
    ) {
        Thread(
            {
                try {
                    Thread.sleep(delayMs)
                    val disarmed = disarm(
                        file = file,
                        remoteResetEpoch = remoteResetEpoch,
                        moduleVersion = moduleVersion,
                        targetVersion = targetVersion,
                        onIoError = { msg, err -> logger.error(msg, err) },
                    )
                    if (disarmed) {
                        crashRecordingActive = false
                        runCatching { traceFile.delete() }
                        logger.info("SafeMode guard disarmed after ${delayMs}ms healthy uptime")
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (error: Throwable) {
                    logger.error("SafeMode guard disarm failed", error)
                }
            },
            "UniHook-SafeModeDisarm",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Installs a passive uncaught-exception observer that records a compact stack summary for
     * diagnostics before immediately delegating to the original handler.
     */
    fun installCrashTraceRecorder(traceFile: File) {
        activeTraceFile = traceFile
        crashRecordingActive = true
        if (!crashRecorderInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (crashRecordingActive) {
                runCatching {
                    val target = activeTraceFile ?: traceFile
                    val summary = formatCrashSummary(throwable)
                    writeTextAtomically(target, summary)
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrashSummary(traceFile: File): String {
        return runCatching {
            if (!traceFile.isFile) return@runCatching ""
            val bytes = readBoundedBytes(traceFile, MAX_TRACE_READ_BYTES)
            String(bytes, Charsets.UTF_8).trim().take(MAX_TRACE_BYTES)
        }.getOrDefault("")
    }

    /**
     * Reports a Safe Mode trip back to UniHook without installing any hooks in the target process.
     * Polls briefly for `ActivityThread.currentApplication()` on a daemon thread so the target
     * stays completely hook-free while in Safe Mode.
     */
    fun reportTripAsync(
        packageName: String,
        reason: String,
        trippedEpoch: Int,
        logger: HookLogger,
    ) {
        val maskedEpoch = trippedEpoch and SafeModePolicy.EPOCH_MASK
        Thread(
            {
                try {
                    val context = awaitApplicationContext() ?: run {
                        logger.error("Failed to obtain Application context to report SafeMode trip for $packageName")
                        return@Thread
                    }
                    val uri = Uri.parse("content://${NativeConfigStore.AUTHORITY}")
                    val extras = Bundle().apply {
                        putString(NativeConfigStore.EXTRA_REASON, reason)
                        putInt(NativeConfigStore.EXTRA_RESET_EPOCH, maskedEpoch)
                    }
                    val retryDelaysMs = longArrayOf(0L, 2_000L, 4_000L)
                    for ((index, delayMs) in retryDelaysMs.withIndex()) {
                        if (delayMs > 0L) Thread.sleep(delayMs)
                        val reply = runCatching {
                            context.contentResolver.call(
                                uri,
                                NativeConfigStore.METHOD_REPORT_SAFE_MODE,
                                packageName,
                                extras,
                            )
                        }.getOrNull()
                        if (reply?.getBoolean(NativeConfigStore.RESULT_RECORDED, false) == true ||
                            reply?.getBoolean(NativeConfigStore.RESULT_STALE, false) == true
                        ) {
                            return@Thread
                        }
                        if (index == retryDelaysMs.lastIndex) {
                            logger.error("SafeMode trip report was not acknowledged for $packageName")
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (error: Throwable) {
                    logger.error("Failed to report SafeMode trip for $packageName", error)
                }
            },
            "UniHook-SafeModeReport",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun awaitApplicationContext(): Context? {
        val currentAppMethod = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication")
        }.getOrNull() ?: return null
        for (attempt in 0 until 50) {
            val ctx = runCatching { currentAppMethod.invoke(null) as? Context }.getOrNull()
            if (ctx != null) return ctx
            Thread.sleep(200L)
        }
        return null
    }

    internal fun formatCrashSummary(throwable: Throwable): String {
        val header = buildString {
            append(throwable.javaClass.name)
            val msg = throwable.message?.trim()
            if (!msg.isNullOrEmpty()) {
                append(": ")
                append(msg.take(160))
            }
        }
        val frames = throwable.stackTrace.take(3).joinToString(" <- ") { frame ->
            "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
        }
        return if (frames.isEmpty()) header.take(MAX_TRACE_BYTES)
        else "$header ($frames)".take(MAX_TRACE_BYTES)
    }

    private sealed interface ReadResult {
        data object Missing : ReadResult
        data class Unreadable(val error: Throwable) : ReadResult
        data object Corrupt : ReadResult
        data class Valid(val record: GuardRecord) : ReadResult
    }

    private fun readRecord(file: File): ReadResult {
        val bytes = try {
            readBoundedBytes(file, RECORD_BYTES + 1)
        } catch (notFound: FileNotFoundException) {
            // FileInputStream throws FileNotFoundException for both ENOENT and EACCES on Linux/Android.
            // Distinguish missing file from unreadable existing file/directory via message & canRead().
            val message = notFound.message.orEmpty()
            return if (message.contains("EACCES", ignoreCase = true) ||
                message.contains("Permission denied", ignoreCase = true) ||
                (file.exists() && !file.canRead())
            ) {
                ReadResult.Unreadable(notFound)
            } else {
                ReadResult.Missing
            }
        } catch (error: Throwable) {
            return ReadResult.Unreadable(error)
        }

        if (bytes.size != RECORD_BYTES) return ReadResult.Corrupt
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buffer.int
        val version = buffer.int
        if (magic != MAGIC || version != FORMAT_VERSION) return ReadResult.Corrupt
        val resetEpoch = buffer.int and SafeModePolicy.EPOCH_MASK
        val flags = buffer.int
        val windowStartMs = buffer.long
        val unconfirmedBoots = buffer.int
        val reserved = buffer.int
        val moduleVersion = buffer.long
        val targetVersion = buffer.long
        if (reserved != 0 || unconfirmedBoots < 0) return ReadResult.Corrupt
        return ReadResult.Valid(
            GuardRecord(
                resetEpoch = resetEpoch,
                safeModeActive = (flags and FLAG_SAFE_MODE_ACTIVE) != 0,
                epochAnchored = (flags and FLAG_EPOCH_ANCHORED) != 0,
                windowStartMs = windowStartMs,
                unconfirmedBoots = unconfirmedBoots,
                moduleVersion = moduleVersion,
                targetVersion = targetVersion,
            ),
        )
    }

    private fun readBoundedBytes(file: File, maxBytes: Int): ByteArray {
        val buffer = ByteArray(maxBytes)
        var total = 0
        FileInputStream(file).use { input ->
            while (total < maxBytes) {
                val n = input.read(buffer, total, maxBytes - total)
                if (n < 0) break
                total += n
            }
        }
        return if (total == maxBytes) buffer else buffer.copyOf(total)
    }

    private fun tryWriteRecord(
        file: File,
        record: GuardRecord,
        onIoError: ((String, Throwable) -> Unit)?,
    ): Boolean {
        return try {
            writeRecord(file, record)
            true
        } catch (error: Throwable) {
            onIoError?.invoke("SafeMode guard write failed at ${file.absolutePath}", error)
            false
        }
    }

    private fun writeRecord(file: File, record: GuardRecord) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val buffer = ByteBuffer.allocate(RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(MAGIC)
        buffer.putInt(FORMAT_VERSION)
        buffer.putInt(record.resetEpoch and SafeModePolicy.EPOCH_MASK)
        val flags = (if (record.safeModeActive) FLAG_SAFE_MODE_ACTIVE else 0) or
            (if (record.epochAnchored) FLAG_EPOCH_ANCHORED else 0)
        buffer.putInt(flags)
        buffer.putLong(record.windowStartMs)
        buffer.putInt(record.unconfirmedBoots.coerceAtLeast(0))
        buffer.putInt(0)
        buffer.putLong(record.moduleVersion)
        buffer.putLong(record.targetVersion)
        writeBytesAtomically(file, buffer.array())
    }

    private fun writeTextAtomically(file: File, content: String) {
        writeBytesAtomically(file, content.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomically(file: File, bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(file)) {
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            tmp.delete()
        }
    }
}
