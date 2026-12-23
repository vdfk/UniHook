package com.vdfk.unihook.hook

import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.core.SafeModePolicy
import com.vdfk.unihook.hook.core.HookEnvironment
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import com.vdfk.unihook.hook.core.SafeModeGuard
import com.vdfk.unihook.hook.core.SystemServerSafeModeBridge
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

class UniHookModule : XposedModule() {
    private var processName = ""
    private val installed = mutableSetOf<String>()
    private val guardedPackages = mutableSetOf<String>()
    private val safeModeBlockedPackages = mutableSetOf<String>()
    private val environments = mutableMapOf<String, HookEnvironment>()
    private val installer by lazy { HookInstaller(this) }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    @Synchronized
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val logger = HookLogger(this, "SYSTEM_SERVER/android/$processName")
        try {
            val preferences = getRemotePreferences(HookApp.PREFERENCES)
            val guardContext = SystemServerSafeModeBridge.prepareForSystemServer(
                preferences = preferences,
                moduleVersion = SafeModePolicy.computeApkFingerprint(moduleApplicationInfo),
                logger = logger,
            )
            if (!guardContext.allowedToInstallHooks) return
            // Future system_server hooks will install here through HookRegistry.
            guardContext.onHooksInstalled()
        } catch (error: Throwable) {
            logger.error("System server initialization failed", error)
        }
    }

    @Synchronized
    override fun onPackageReady(param: PackageReadyParam) {
        val app = HookApp.forPackage(param.packageName) ?: return
        if (processName != param.packageName) return
        if (param.packageName in safeModeBlockedPackages) return

        val logger = HookLogger(this, "${app.name}/${param.packageName}/$processName")
        val environment = environments.getOrPut(param.packageName) {
            HookEnvironment(installer, logger, param.packageName, param.classLoader)
        }
        try {
            val preferences = getRemotePreferences(HookApp.PREFERENCES)
            val enabledFeatures = app.features.filter { feature ->
                val key = "${param.packageName}/${feature.key}"
                HookRegistry.isJavaHandled(feature) &&
                    key !in installed &&
                    preferences.getBoolean(feature.key, false)
            }
            if (enabledFeatures.isEmpty()) return

            var onDisarmReady: (() -> Unit)? = null
            if (SafeModePolicy.isProtected(param.packageName) && param.packageName !in guardedPackages) {
                val safeModeEnabled = preferences.getBoolean(
                    SafeModePolicy.KEY_SAFE_MODE_ENABLED,
                    SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
                )
                val remoteResetEpoch = preferences.getInt(
                    SafeModePolicy.resetEpochKeyFor(param.packageName),
                    0,
                )
                val guardDir = SafeModeGuard.resolveGuardDir(param.packageName, param.applicationInfo)
                if (guardDir != null) {
                    val guardFile = SafeModeGuard.guardFile(guardDir)
                    val traceFile = SafeModeGuard.crashTraceFile(guardDir)
                    val moduleVersion = SafeModePolicy.computeApkFingerprint(moduleApplicationInfo)
                    val targetVersion = SafeModePolicy.computeApkFingerprint(param.applicationInfo)
                    when (
                        val decision = SafeModeGuard.evaluateAndArm(
                            file = guardFile,
                            safeModeEnabled = safeModeEnabled,
                            remoteResetEpoch = remoteResetEpoch,
                            moduleVersion = moduleVersion,
                            targetVersion = targetVersion,
                            onIoError = { msg, err -> logger.error(msg, err) },
                        )
                    ) {
                        SafeModeGuard.Decision.ProceedUnprotected -> {
                            guardedPackages += param.packageName
                        }

                        is SafeModeGuard.Decision.ProceedArmed -> {
                            guardedPackages += param.packageName
                            SafeModeGuard.installCrashTraceRecorder(traceFile)
                            onDisarmReady = {
                                SafeModeGuard.scheduleDisarm(
                                    file = guardFile,
                                    traceFile = traceFile,
                                    remoteResetEpoch = remoteResetEpoch,
                                    moduleVersion = moduleVersion,
                                    targetVersion = targetVersion,
                                    logger = logger,
                                )
                            }
                        }

                        is SafeModeGuard.Decision.Tripped -> {
                            safeModeBlockedPackages += param.packageName
                            val lastCrash = SafeModeGuard.readLastCrashSummary(traceFile)
                            val reason = when {
                                decision.corruptGuard -> "安全模式状态异常，已自动暂停 Hook"
                                lastCrash.isNotEmpty() -> lastCrash
                                else -> "短时间内连续崩溃，已自动暂停 Hook"
                            }
                            logger.error(
                                "SafeMode tripped for ${param.packageName} " +
                                    "(unconfirmedBoots=${decision.unconfirmedBoots}); skipping all hooks",
                            )
                            SafeModeGuard.reportTripAsync(param.packageName, reason, remoteResetEpoch, logger)
                            return
                        }
                    }
                }
            }

            var installedAny = false
            for (feature in enabledFeatures) {
                val key = "${param.packageName}/${feature.key}"
                try {
                    HookRegistry.install(feature, environment)
                    installed += key
                    installedAny = true
                } catch (error: Throwable) {
                    logger.error("${feature.key} installation failed", error)
                }
            }
            if (installedAny) {
                onDisarmReady?.invoke()
            } else if (onDisarmReady != null) {
                // No hooks actually installed; disarm immediately so a non-fatal resolution failure
                // does not count toward a crash loop.
                val guardDir = SafeModeGuard.resolveGuardDir(param.packageName, param.applicationInfo)
                if (guardDir != null) {
                    SafeModeGuard.disarm(
                        file = SafeModeGuard.guardFile(guardDir),
                        remoteResetEpoch = preferences.getInt(SafeModePolicy.resetEpochKeyFor(param.packageName), 0),
                        moduleVersion = SafeModePolicy.computeApkFingerprint(moduleApplicationInfo),
                        targetVersion = SafeModePolicy.computeApkFingerprint(param.applicationInfo),
                        onIoError = { msg, err -> logger.error(msg, err) },
                    )
                }
            }
        } catch (error: Throwable) {
            logger.error("Feature installation failed", error)
        }
    }
}
