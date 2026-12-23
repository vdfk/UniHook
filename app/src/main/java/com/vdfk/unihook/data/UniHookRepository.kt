package com.vdfk.unihook.data

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.vdfk.unihook.config.NativeConfigStore
import com.vdfk.unihook.config.SafeModeStatus
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.core.SafeModePolicy
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

enum class ColorSeed(val key: String, val label: String) {
    INDIGO("indigo", "靛蓝"),
    EMERALD("emerald", "翡翠"),
    CORAL("coral", "珊瑚"),
    AMBER("amber", "琥珀"),
    TEAL("teal", "岩青");

    companion object {
        fun fromKey(key: String?): ColorSeed = entries.firstOrNull { it.key == key } ?: INDIGO
    }
}

data class FrameworkInfo(
    val name: String,
    val version: String,
    val versionCode: Long,
    val apiVersion: Int,
)

data class UiPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val colorSeed: ColorSeed = ColorSeed.INDIGO,
    val floatingBottomBar: Boolean = true,
    val predictiveBack: Boolean = true,
    val swipeBack: Boolean = true,
    val hiddenIcon: Boolean = false,
)

enum class ActivationState {
    CHECKING,
    ACTIVE,
    INACTIVE;

    companion object {
        fun resolve(hasService: Boolean, initialCheckSettled: Boolean): ActivationState = when {
            hasService -> ACTIVE
            initialCheckSettled -> INACTIVE
            else -> CHECKING
        }
    }
}

data class ModuleState(
    val activation: ActivationState = ActivationState.CHECKING,
    val catalogLoaded: Boolean = false,
    val remoteAvailable: Boolean = false,
    val framework: FrameworkInfo? = null,
    val installed: List<InstalledApp> = emptyList(),
    val groups: List<AppGroup> = emptyList(),
    val scope: Set<String> = emptySet(),
    val features: Map<String, Boolean> = emptyMap(),
    val safeMode: SafeModeStatus = SafeModeStatus(),
    val ui: UiPreferences = UiPreferences(),
    val error: String? = null,
) {
    val connected: Boolean get() = activation == ActivationState.ACTIVE

    val scopedCount: Int
        get() = if (catalogLoaded) {
            groups.sumOf { it.targets.size }
        } else {
            scope.count { it in HookApp.supportedPackages }
        }
}

/** Owns the single framework listener and all confirmed scope/config state. */
class UniHookRepository(context: Context) {
    private val appContext = context.applicationContext
    private val local = appContext.createDeviceProtectedStorageContext()
        .getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val catalog = AppCatalog(appContext)
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceMutex = Mutex()
    private val catalogMutex = Mutex()
    private val serviceRefreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val catalogRefreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val initialCheckSettled = AtomicBoolean(false)
    private val mutable = MutableStateFlow(
        ModuleState(
            ui = readUi(),
            safeMode = NativeConfigStore.readSafeModeStatus(appContext),
        ),
    )
    val state = mutable.asStateFlow()

    @Volatile private var service: XposedService? = null
    @Volatile private var initialCheckJob: Job? = null
    private var connected = false

    fun connect() {
        check(!connected) { "Framework listener is already registered" }
        connected = true
        NativeConfigStore.addChangeListener {
            mutable.update { it.copy(safeMode = NativeConfigStore.readSafeModeStatus(appContext)) }
        }
        worker.launch {
            for (ignored in serviceRefreshRequests) {
                serviceMutex.withLock { refreshServiceLocked() }
            }
        }
        worker.launch {
            for (ignored in catalogRefreshRequests) {
                catalogMutex.withLock { refreshCatalogLocked() }
            }
        }
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                this@UniHookRepository.service = service
                initialCheckSettled.set(true)
                initialCheckJob?.cancel()
                requestServiceRefresh()
            }

            override fun onServiceDied(service: XposedService) {
                if (this@UniHookRepository.service === service) {
                    this@UniHookRepository.service = null
                    initialCheckSettled.set(true)
                    initialCheckJob?.cancel()
                    requestServiceRefresh()
                }
            }
        })
        if (service == null && !initialCheckSettled.get()) {
            initialCheckJob = worker.launch {
                delay(INITIAL_CHECK_TIMEOUT_MS)
                if (service == null && initialCheckSettled.compareAndSet(false, true)) {
                    requestServiceRefresh()
                }
            }
        }
        requestServiceRefresh()
        requestCatalogRefresh()
    }

    fun refresh() {
        requestServiceRefresh()
        requestCatalogRefresh()
    }

    private fun requestServiceRefresh() {
        serviceRefreshRequests.trySend(Unit)
    }

    private fun requestCatalogRefresh() {
        catalogRefreshRequests.trySend(Unit)
    }

    private fun refreshServiceLocked() {
        // Read settled before service so a concurrent onServiceBind cannot yield (settled=true, active=null).
        val settled = initialCheckSettled.get()
        val active = service
        var scope = emptySet<String>()
        var features = emptyMap<String, Boolean>()
        var remote = false
        var framework: FrameworkInfo? = null
        var error: String? = null
        try {
            if (active != null) {
                framework = FrameworkInfo(
                    name = active.frameworkName,
                    version = active.frameworkVersion,
                    versionCode = active.frameworkVersionCode,
                    apiVersion = active.apiVersion,
                )
                scope = active.scope.toSet()
                remote = active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L
                if (remote) {
                    val preferences = active.getRemotePreferences(HookApp.PREFERENCES)
                    features = HookFeature.entries.associate { it.key to preferences.getBoolean(it.key, false) }
                    val localSafeMode = NativeConfigStore.isSafeModeEnabled(appContext)
                    val effectiveSafeMode = if (preferences.contains(SafeModePolicy.KEY_SAFE_MODE_ENABLED)) {
                        preferences.getBoolean(
                            SafeModePolicy.KEY_SAFE_MODE_ENABLED,
                            SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
                        )
                    } else {
                        preferences.edit()
                            .putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, localSafeMode)
                            .commit()
                        localSafeMode
                    }
                    val syncedEpochs = mutableMapOf<String, Int>()
                    for (target in SafeModePolicy.activeTargets) {
                        val key = target.resetEpochKey()
                        val localEpoch = NativeConfigStore.getResetEpoch(appContext, target.packageName)
                        val remoteEpoch = preferences.getInt(key, 0) and SafeModePolicy.EPOCH_MASK
                        if (localEpoch != remoteEpoch) {
                            preferences.edit().putInt(key, localEpoch).commit()
                        }
                        syncedEpochs[target.packageName] = localEpoch
                    }
                    NativeConfigStore.sync(
                        context = appContext,
                        features = features,
                        safeModeEnabled = effectiveSafeMode,
                        resetEpochs = syncedEpochs,
                    )
                } else {
                    error = "当前框架未提供远程配置，请更新 LSPosed"
                }
            }
        } catch (failure: Exception) {
            error = failure.message ?: "读取 LSPosed 状态失败"
        }
        val activation = ActivationState.resolve(
            hasService = active != null,
            initialCheckSettled = settled,
        )
        NativeConfigStore.pruneStaleTrippedTargets(appContext)
        mutable.update { current ->
            current.copy(
                activation = activation,
                remoteAvailable = remote,
                framework = framework,
                groups = catalog.groups(current.installed, scope),
                scope = scope,
                features = features,
                safeMode = NativeConfigStore.readSafeModeStatus(appContext),
                error = error,
            )
        }
    }

    private fun refreshCatalogLocked() {
        val installed = catalog.installed()
        val ui = readUi()
        mutable.update { current ->
            current.copy(
                catalogLoaded = true,
                installed = installed,
                groups = catalog.groups(installed, current.scope),
                ui = ui,
            )
        }
    }

    suspend fun setFeature(feature: HookFeature, enabled: Boolean) = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            val active = checkNotNull(service) { "尚未连接 LSPosed" }
            check(active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L) { "框架不支持远程配置" }
            val preferences = active.getRemotePreferences(HookApp.PREFERENCES)
            val previous = preferences.getBoolean(feature.key, false)
            if (!preferences.edit().putBoolean(feature.key, enabled).commit()) {
                // RemotePreferences changes its local cache before attempting the Binder write.
                preferences.edit().putBoolean(feature.key, previous).commit()
                val restored = HookFeature.entries.associate { it.key to preferences.getBoolean(it.key, false) }
                mutable.update { it.copy(features = restored) }
                error("保存功能开关失败，请检查 LSPosed 连接")
            }
            val updated = HookFeature.entries.associate { it.key to preferences.getBoolean(it.key, false) }
            NativeConfigStore.sync(appContext, updated)
            mutable.update { it.copy(features = updated) }
        }
    }

    suspend fun setSafeModeEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            val active = checkNotNull(service) { "尚未连接 LSPosed" }
            check(active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L) { "框架不支持远程配置" }
            val preferences = active.getRemotePreferences(HookApp.PREFERENCES)
            val previous = preferences.getBoolean(
                SafeModePolicy.KEY_SAFE_MODE_ENABLED,
                SafeModePolicy.DEFAULT_SAFE_MODE_ENABLED,
            )
            if (!preferences.edit().putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, enabled).commit()) {
                // RemotePreferences mutates its in-memory cache before the Binder write; restore it.
                preferences.edit().putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, previous).commit()
                error("保存安全模式开关失败，请检查 LSPosed 连接")
            }
            if (!NativeConfigStore.setSafeModeEnabled(appContext, enabled)) {
                preferences.edit().putBoolean(SafeModePolicy.KEY_SAFE_MODE_ENABLED, previous).commit()
                error("保存本地安全模式配置失败，请重试")
            }
            mutable.update { it.copy(safeMode = NativeConfigStore.readSafeModeStatus(appContext)) }
        }
    }

    suspend fun resetSafeMode(packageName: String) = withContext(Dispatchers.IO) {
        require(SafeModePolicy.isProtected(packageName)) { "未受安全模式保护的目标：$packageName" }
        serviceMutex.withLock {
            val currentEpoch = NativeConfigStore.getResetEpoch(appContext, packageName)
            val nextEpoch = SafeModePolicy.nextEpoch(currentEpoch)
            val active = service
            val hasRemote = active != null && (active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L)
            if (packageName == SafeModePolicy.SYSTEM_UI_PACKAGE) {
                check(hasRemote) { "尚未连接 LSPosed，无法同步系统界面的解除状态" }
            }
            var remotePreferences: android.content.SharedPreferences? = null
            var remotePreviousEpoch = currentEpoch
            if (active != null && (active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L)) {
                val preferences = active.getRemotePreferences(HookApp.PREFERENCES)
                val key = SafeModePolicy.resetEpochKeyFor(packageName)
                remotePreviousEpoch = preferences.getInt(key, currentEpoch)
                if (!preferences.edit().putInt(key, nextEpoch).commit()) {
                    // Restore RemotePreferences local cache before failing without touching NativeConfigStore.
                    preferences.edit().putInt(key, remotePreviousEpoch).commit()
                    error("同步安全模式解除状态失败，请检查 LSPosed 连接")
                }
                remotePreferences = preferences
            }
            if (!NativeConfigStore.clearTrippedWithEpoch(appContext, packageName, nextEpoch)) {
                remotePreferences?.edit()
                    ?.putInt(SafeModePolicy.resetEpochKeyFor(packageName), remotePreviousEpoch)
                    ?.commit()
                error("保存本地安全模式解除状态失败，请重试")
            }
            mutable.update { it.copy(safeMode = NativeConfigStore.readSafeModeStatus(appContext)) }
        }
    }

    suspend fun resetAllSafeMode() = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            val active = checkNotNull(service) { "尚未连接 LSPosed" }
            check(active.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L) { "框架不支持远程配置" }
            val preferences = active.getRemotePreferences(HookApp.PREFERENCES)
            val previousEpochs = mutableMapOf<String, Int>()
            val nextEpochs = mutableMapOf<String, Int>()
            val remoteEditor = preferences.edit()
            for (target in SafeModePolicy.activeTargets) {
                val key = target.resetEpochKey()
                val currentEpoch = NativeConfigStore.getResetEpoch(appContext, target.packageName)
                val nextEpoch = SafeModePolicy.nextEpoch(currentEpoch)
                previousEpochs[target.packageName] = preferences.getInt(key, currentEpoch)
                nextEpochs[target.packageName] = nextEpoch
                remoteEditor.putInt(key, nextEpoch)
            }
            if (!remoteEditor.commit()) {
                val rollback = preferences.edit()
                for ((pkg, prev) in previousEpochs) {
                    rollback.putInt(SafeModePolicy.resetEpochKeyFor(pkg), prev)
                }
                rollback.commit()
                error("同步安全模式重置状态失败，请检查 LSPosed 连接")
            }
            for ((pkg, nextEpoch) in nextEpochs) {
                if (!NativeConfigStore.clearTrippedWithEpoch(appContext, pkg, nextEpoch)) {
                    val rollback = preferences.edit()
                    for ((rollbackPkg, prev) in previousEpochs) {
                        rollback.putInt(SafeModePolicy.resetEpochKeyFor(rollbackPkg), prev)
                    }
                    rollback.commit()
                    error("保存本地安全模式重置状态失败，请重试")
                }
            }
            mutable.update { it.copy(safeMode = NativeConfigStore.readSafeModeStatus(appContext)) }
        }
    }

    suspend fun updateScope(selected: Set<String>) = withContext(Dispatchers.IO) {
        val active = checkNotNull(service) { "尚未连接 LSPosed" }
        val allowed = catalogMutex.withLock { catalog.installed() }.map { it.packageName }.toSet()
        require(selected.all { it in allowed && it in HookApp.supportedPackages })
        try {
            val existing = active.scope.toSet()
            val added = selected - existing
            if (added.isNotEmpty()) withTimeout(120_000) {
                suspendCancellableCoroutine { continuation ->
                    active.requestScope(added.toList(), object : XposedService.OnScopeEventListener {
                        override fun onScopeRequestApproved(approved: List<String>) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onScopeRequestFailed(message: String) {
                            if (continuation.isActive) continuation.resumeWithException(IllegalStateException(message))
                        }
                    })
                }
            }
            val afterAdd = active.scope.toSet()
            check(added.all { it in afterAdd }) {
                "部分新增作用域未获批准，已保留原有作用域"
            }
            val removed = existing.intersect(HookApp.supportedPackages) - selected
            if (removed.isNotEmpty()) active.removeScope(removed.toList())
            check(active.scope.toSet().intersect(allowed) == selected) {
                "部分作用域未获批准，列表已更新为 LSPosed 的实际结果"
            }
        } finally {
            serviceMutex.withLock { refreshServiceLocked() }
        }
    }

    fun setAppearance(
        themeMode: ThemeMode? = null,
        dynamicColor: Boolean? = null,
        colorSeed: ColorSeed? = null,
        floatingBottomBar: Boolean? = null,
        predictiveBack: Boolean? = null,
        swipeBack: Boolean? = null,
    ) {
        local.edit().apply {
            themeMode?.let { putString("theme_mode", it.key) }
            dynamicColor?.let { putBoolean("dynamic_color", it) }
            colorSeed?.let { putString("color_seed", it.key) }
            floatingBottomBar?.let { putBoolean("floating_bottom_bar", it) }
            predictiveBack?.let { putBoolean("predictive_back", it) }
            swipeBack?.let { putBoolean("swipe_back", it) }
        }.apply()
        mutable.update { it.copy(ui = readUi()) }
    }

    fun setHiddenIcon(hidden: Boolean) {
        appContext.packageManager.setComponentEnabledSetting(
            ComponentName(appContext, "com.vdfk.unihook.Launcher"),
            if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        mutable.update { it.copy(ui = readUi()) }
    }

    private fun readUi(): UiPreferences {
        val hidden = appContext.packageManager.getComponentEnabledSetting(
            ComponentName(appContext, "com.vdfk.unihook.Launcher"),
        ) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        return UiPreferences(
            themeMode = ThemeMode.fromKey(local.getString("theme_mode", null)),
            dynamicColor = local.getBoolean("dynamic_color", true),
            colorSeed = ColorSeed.fromKey(local.getString("color_seed", null)),
            floatingBottomBar = local.getBoolean("floating_bottom_bar", true),
            predictiveBack = local.getBoolean("predictive_back", true),
            swipeBack = local.getBoolean("swipe_back", true),
            hiddenIcon = hidden,
        )
    }

    suspend fun confirmedTargets(app: HookApp? = null): Set<String> = withContext(Dispatchers.IO) {
        val active = checkNotNull(service) { "尚未连接 LSPosed" }
        val scope = active.scope.toSet()
        val installed = catalogMutex.withLock { catalog.installed() }.map { it.packageName }.toSet()
        (app?.packages?.toSet() ?: HookApp.supportedPackages).intersect(scope).intersect(installed)
    }

    private companion object {
        const val INITIAL_CHECK_TIMEOUT_MS = 400L
    }
}
