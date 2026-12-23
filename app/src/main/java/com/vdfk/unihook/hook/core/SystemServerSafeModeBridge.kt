package com.vdfk.unihook.hook.core

import android.content.SharedPreferences
import com.vdfk.unihook.core.SafeModePolicy

/**
 * Forward-looking Safe Mode integration point for future `system_server` hooks.
 *
 * Today `android` is NOT in `scope.list` and [SafeModePolicy.SafeModeTarget.SYSTEM_SERVER] is
 * inactive, so this bridge is a safe no-op. Once UniHook adds `system_server` features:
 * 1. Flip `SYSTEM_SERVER.active = true` in [SafeModePolicy] if `system_server` itself should be
 *    protected by the same Arm-before-Hook guard.
 * 2. Optionally install a lightweight `PackageWatchdog` / `AppErrors` advisor here that reports
 *    high-frequency crashes of [SafeModePolicy.activeTargets] through `NativeConfigProvider`
 *    (which already trusts `Process.SYSTEM_UID`).
 */
internal object SystemServerSafeModeBridge {
    data class GuardContext(
        val allowedToInstallHooks: Boolean,
        val onHooksInstalled: () -> Unit = {},
    )

    fun prepareForSystemServer(
        preferences: SharedPreferences,
        moduleVersion: Long,
        logger: HookLogger,
    ): GuardContext {
        if (!SafeModePolicy.isProtected(SafeModePolicy.SYSTEM_SERVER_PACKAGE)) {
            return GuardContext(allowedToInstallHooks = true)
        }

        val safeModeEnabled = preferences.getBoolean(
            SafeModePolicy.KEY_SAFE_MODE_ENABLED,
            SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
        )
        val remoteResetEpoch = preferences.getInt(
            SafeModePolicy.resetEpochKeyFor(SafeModePolicy.SYSTEM_SERVER_PACKAGE),
            0,
        )
        val guardDir = SafeModeGuard.resolveGuardDir(SafeModePolicy.SYSTEM_SERVER_PACKAGE, null)
            ?: return GuardContext(allowedToInstallHooks = true)
        val guardFile = SafeModeGuard.guardFile(guardDir)
        val traceFile = SafeModeGuard.crashTraceFile(guardDir)

        return when (
            val decision = SafeModeGuard.evaluateAndArm(
                file = guardFile,
                safeModeEnabled = safeModeEnabled,
                remoteResetEpoch = remoteResetEpoch,
                moduleVersion = moduleVersion,
                targetVersion = android.os.Build.VERSION.SDK_INT.toLong(),
                onIoError = { msg, err -> logger.error(msg, err) },
            )
        ) {
            SafeModeGuard.Decision.ProceedUnprotected -> GuardContext(allowedToInstallHooks = true)

            is SafeModeGuard.Decision.ProceedArmed -> {
                SafeModeGuard.installCrashTraceRecorder(traceFile)
                GuardContext(
                    allowedToInstallHooks = true,
                    onHooksInstalled = {
                        SafeModeGuard.scheduleDisarm(
                            file = guardFile,
                            traceFile = traceFile,
                            remoteResetEpoch = remoteResetEpoch,
                            moduleVersion = moduleVersion,
                            targetVersion = android.os.Build.VERSION.SDK_INT.toLong(),
                            logger = logger,
                        )
                    },
                )
            }

            is SafeModeGuard.Decision.Tripped -> {
                logger.error(
                    "SafeMode tripped for system_server (unconfirmedBoots=${decision.unconfirmedBoots}, " +
                        "corrupt=${decision.corruptGuard}); skipping all system_server hooks",
                )
                GuardContext(allowedToInstallHooks = false)
            }
        }
    }
}
