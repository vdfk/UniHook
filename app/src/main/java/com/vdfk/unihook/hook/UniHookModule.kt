package com.vdfk.unihook.hook

import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import com.vdfk.unihook.hook.core.HookEnvironment
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class UniHookModule : XposedModule() {
    private var processName = ""
    private val installed = mutableSetOf<String>()
    private val environments = mutableMapOf<String, HookEnvironment>()
    private val installer by lazy { HookInstaller(this) }

    override fun onModuleLoaded(param: ModuleLoadedParam) { processName = param.processName }

    @Synchronized
    override fun onPackageReady(param: PackageReadyParam) {
        val app = HookApp.forPackage(param.packageName) ?: return
        if (processName != param.packageName) return
        val logger = HookLogger(this, "${app.name}/${param.packageName}/$processName")
        val environment = environments.getOrPut(param.packageName) {
            HookEnvironment(installer, logger, param.packageName, param.classLoader)
        }
        try {
            val preferences = getRemotePreferences(HookApp.PREFERENCES)
            for (feature in app.features) {
                val key = "${param.packageName}/${feature.key}"
                if (key in installed || !preferences.getBoolean(feature.key, false)) continue
                try {
                    HookRegistry.install(feature, environment)
                    installed += key
                } catch (error: Throwable) { logger.error("${feature.key} installation failed", error) }
            }
        } catch (error: Throwable) { logger.error("Feature installation failed", error) }
    }
}
