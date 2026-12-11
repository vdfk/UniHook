package com.vdfk.unihook.hook.systemui

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method

internal object SystemUiWifiDisconnectFeature {
    private const val HOOK_ID = "systemui-wifi-disconnect"
    private const val DETAIL_ADAPTER_CLASS = "com.android.systemui.qs.tiles.MiuiWifiTile\$WifiDetailAdapter"
    private const val DETAIL_ITEM_CLASS = "com.android.systemui.qs.QSDetailContent\$Item"
    private const val WIFI_TILE_CLASS = "com.android.systemui.qs.tiles.MiuiWifiTile"
    private const val SLAVE_HELPER_CLASS = "com.android.systemui.controlcenter.policy.SlaveWifiHelper"
    private const val SLAVE_HELPER_COMPANION_CLASS = "com.android.systemui.controlcenter.policy.SlaveWifiHelper\$Companion"
    private const val SLAVE_WIFI_UTILS_CLASS = "com.miui.utils.SlaveWifiUtils"
    private const val WIFI_ENTRY_CLASS = "com.android.wifitrackerlib.WifiEntry"
    private const val STANDARD_WIFI_ENTRY_CLASS = "com.android.wifitrackerlib.StandardWifiEntry"
    private const val PASSPOINT_WIFI_ENTRY_CLASS = "com.android.wifitrackerlib.PasspointWifiEntry"
    private const val HOTSPOT_NETWORK_ENTRY_CLASS = "com.android.wifitrackerlib.HotspotNetworkEntry"
    private const val SLAVE_REFRESH_DELAY_MS = 350L

    private val debounceGate = DisconnectDebounceGate()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private class Binding(loader: ClassLoader) {
        val adapterClass: Class<*> = Class.forName(DETAIL_ADAPTER_CLASS, false, loader)
        val itemClass: Class<*> = Class.forName(DETAIL_ITEM_CLASS, false, loader)
        val wifiTileClass: Class<*> = Class.forName(WIFI_TILE_CLASS, false, loader)
        val wifiEntryClass: Class<*> = Class.forName(WIFI_ENTRY_CLASS, false, loader)
        val standardWifiEntryClass: Class<*>? = runCatching {
            Class.forName(STANDARD_WIFI_ENTRY_CLASS, false, loader)
        }.getOrNull()
        val passpointWifiEntryClass: Class<*>? = runCatching {
            Class.forName(PASSPOINT_WIFI_ENTRY_CLASS, false, loader)
        }.getOrNull()
        val hotspotNetworkEntryClass: Class<*>? = runCatching {
            Class.forName(HOTSPOT_NETWORK_ENTRY_CLASS, false, loader)
        }.getOrNull()
        val slaveHelperClass: Class<*>? = runCatching {
            Class.forName(SLAVE_HELPER_CLASS, false, loader)
        }.getOrNull()
        val slaveHelperCompanionClass: Class<*>? = runCatching {
            Class.forName(SLAVE_HELPER_COMPANION_CLASS, false, loader)
        }.getOrNull()
        val slaveWifiUtilsClass: Class<*>? = runCatching {
            Class.forName(SLAVE_WIFI_UTILS_CLASS, false, loader)
        }.getOrNull()

        val onDetailItemClickMethod: Method = adapterClass
            .getDeclaredMethod("onDetailItemClick", itemClass)
            .apply { isAccessible = true }
        val updateItemsMethod: Method? = findMethod(adapterClass, "updateItems")
        val adapterOuterTileField: Field = requireNotNull(findField(adapterClass, "this\$0")) {
            "this\$0 not found on $DETAIL_ADAPTER_CLASS"
        }

        val itemGetTagMethod: Method = requireNotNull(findMethod(itemClass, "getTag")) {
            "getTag() not found on $DETAIL_ITEM_CLASS"
        }

        val tileContextField: Field? = findField(wifiTileClass, "mContext")
        val tileSlaveHelperField: Field? = findField(wifiTileClass, "slaveWifiHelper")
        val tileHapticLazyField: Field? = findField(wifiTileClass, "hapticFeedBackLazy")

        val slaveEnabledField: Field? = slaveHelperClass?.let { findField(it, "slaveWifiEnabled") }
        val slaveConnectedField: Field? = slaveHelperClass?.let { findField(it, "slaveWifiConnected") }
        val slaveUtilsField: Field? = slaveHelperClass?.let { findField(it, "slaveWifiUtils") }
        val slaveConnInfoField: Field? = slaveHelperClass?.let { findField(it, "slaveWifiConnectionInfo") }
        val isCurrentSlaveWifiMethod: Method? = slaveHelperClass?.let {
            findMethod(it, "isCurrentSlaveWifi", Set::class.java)
        }
        val companionGetScanResultsMethod: Method? = slaveHelperCompanionClass?.let {
            findMethod(it, "access\$getScanResults", wifiEntryClass)
        }

        val slaveUtilsCheckValidMethod: Method? = slaveWifiUtilsClass?.let { findMethod(it, "checkIsVaild") }
        val slaveUtilsDisconnectField: Field? = slaveWifiUtilsClass?.let { findField(it, "method_disconnectSlaveWifi") }
        val slaveUtilsGetManagerMethod: Method? = slaveWifiUtilsClass?.let { findMethod(it, "getSlaveWifiManager") }
        val slaveUtilsGetConnInfoMethod: Method? = slaveWifiUtilsClass?.let { findMethod(it, "getWifiSlaveConnectionInfo") }

        val entryWifiManagerField: Field? = findField(wifiEntryClass, "mWifiManager")
        val entryWifiInfoField: Field? = findField(wifiEntryClass, "mWifiInfo")
        val entryGetConnectedStateMethod: Method = requireNotNull(findMethod(wifiEntryClass, "getConnectedState")) {
            "getConnectedState() not found on $WIFI_ENTRY_CLASS"
        }
        val entryGetWifiConfigurationMethod: Method? = findMethod(wifiEntryClass, "getWifiConfiguration")
        val entryIsSavedMethod: Method? = findMethod(wifiEntryClass, "isSaved")
        val entryIsSuggestionMethod: Method? = findMethod(wifiEntryClass, "isSuggestion")
        val entryGetSsidMethod: Method? = findMethod(wifiEntryClass, "getSsid")
        val entryGetKeyMethod: Method? = findMethod(wifiEntryClass, "getKey")

        val standardGetScanResultsMethod: Method? = standardWifiEntryClass?.let { findMethod(it, "getScanResults") }
        val passpointFqdnField: Field? = passpointWifiEntryClass?.let { findField(it, "mFqdn") }
        val hotspotSharedConnManagerField: Field? = hotspotNetworkEntryClass?.let {
            findField(it, "mSharedConnectivityManager")
        }
        val hotspotNetworkDataField: Field? = hotspotNetworkEntryClass?.let {
            findField(it, "mHotspotNetworkData")
        }

        val wifiDisableEphemeralMethod: Method? = findMethod(
            WifiManager::class.java,
            "disableEphemeralNetwork",
            String::class.java,
        )
        val wifiStopRestrictAutoJoinMethod: Method? = findMethod(
            WifiManager::class.java,
            "stopRestrictingAutoJoinToSubscriptionId",
        )
    }

    fun install(installer: HookInstaller, logger: HookLogger, loader: ClassLoader) {
        val binding = Binding(loader)
        installer.install(HOOK_ID, binding.onDetailItemClickMethod, XposedInterface.PRIORITY_DEFAULT) { chain ->
            val adapter = chain.thisObject
            val item = chain.args.firstOrNull()
            val handled = if (adapter != null && item != null) {
                try {
                    handleItemClickIfActive(binding, adapter, item, logger)
                } catch (error: Throwable) {
                    logger.error("Failed to intercept Wi-Fi detail click", error)
                    false
                }
            } else {
                false
            }
            if (handled) null else chain.proceed()
        }
        logger.info("Hooked $DETAIL_ADAPTER_CLASS#onDetailItemClick")
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun handleItemClickIfActive(
        binding: Binding,
        adapter: Any,
        item: Any,
        logger: HookLogger,
    ): Boolean {
        val tag = binding.itemGetTagMethod.invoke(item) ?: return false
        if (!binding.wifiEntryClass.isInstance(tag)) return false

        val connectedState = (binding.entryGetConnectedStateMethod.invoke(tag) as? Int)
            ?: SystemUiWifiDisconnectPlanner.CONNECTED_STATE_DISCONNECTED

        val tile = binding.adapterOuterTileField.get(adapter)
        val slaveHelper = tile?.let { binding.tileSlaveHelperField?.get(it) }
        val isSlaveConnected = isCurrentSlaveWifiEntry(binding, slaveHelper, tag)

        val isSaved = runCatching { binding.entryIsSavedMethod?.invoke(tag) as? Boolean }.getOrNull() == true
        val isSuggestion = runCatching { binding.entryIsSuggestionMethod?.invoke(tag) as? Boolean }.getOrNull() == true
        val entryKind = SystemUiWifiDisconnectPlanner.classifyEntry(tag.javaClass.name, isSaved, isSuggestion)

        val wifiManager = resolveWifiManager(binding, tag, tile)
        val entryConfig = runCatching {
            binding.entryGetWifiConfigurationMethod?.invoke(tag) as? WifiConfiguration
        }.getOrNull()
        val entryWifiInfo = binding.entryWifiInfoField?.get(tag) as? WifiInfo
        val primaryConnectedNetworkId = runCatching {
            wifiManager?.connectionInfo?.networkId
        }.getOrNull() ?: -1

        val primaryTargetNetId = SystemUiWifiDisconnectPlanner.resolveNetworkId(
            entryConfig?.networkId,
            entryWifiInfo?.networkId,
            if (connectedState == SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED) {
                primaryConnectedNetworkId
            } else {
                null
            },
        )
        val slaveUtils = slaveHelper?.let { binding.slaveUtilsField?.get(it) }
        val slaveTargetNetId = if (isSlaveConnected) {
            SystemUiWifiDisconnectPlanner.resolveNetworkId(
                readSlaveHelperNetworkId(binding, slaveHelper),
                readSlaveUtilsNetworkId(binding, slaveUtils),
                entryConfig?.networkId,
            )
        } else {
            -1
        }

        val ssid = runCatching { binding.entryGetSsidMethod?.invoke(tag) as? String }.getOrNull()
        val passpointFqdn = if (binding.passpointWifiEntryClass?.isInstance(tag) == true) {
            binding.passpointFqdnField?.get(tag) as? String
        } else {
            null
        }

        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = connectedState,
                isSlaveConnected = isSlaveConnected,
                entryKind = entryKind,
                networkId = primaryTargetNetId,
                slaveNetworkId = slaveTargetNetId,
                primaryConnectedNetworkId = primaryConnectedNetworkId,
                ssid = ssid,
                passpointFqdn = passpointFqdn,
            ),
        )
        if (!plan.shouldIntercept) return false

        val entryKey = resolveEntryDebounceKey(binding, tag, ssid)
        if (!debounceGate.shouldAllow(entryKey, SystemClock.elapsedRealtime())) {
            return true
        }

        performHapticFeedback(binding, tile)

        var disabled = false
        if (plan.disableNetworkId != null && wifiManager != null) {
            disabled = runCatching { wifiManager.disableNetwork(plan.disableNetworkId) }.getOrDefault(false)
        }

        val primaryResult = executePrimaryDisconnect(binding, tag, wifiManager, plan, logger)
        val slaveResult = if (plan.disconnectSlave) {
            disconnectSlaveWifi(binding, slaveUtils).also { disconnected ->
                if (disconnected) {
                    scheduleAdapterRefresh(binding, adapter)
                }
            }
        } else {
            false
        }

        logger.info(
            "SystemUI Wi-Fi disconnect kind=$entryKind state=$connectedState " +
                "disableNetId=${plan.disableNetworkId} disabled=$disabled " +
                "primaryAction=${plan.primaryAction} primary=$primaryResult slave=$slaveResult",
        )
        return true
    }

    @Suppress("DEPRECATION")
    private fun executePrimaryDisconnect(
        binding: Binding,
        entry: Any,
        wifiManager: WifiManager?,
        plan: SystemUiWifiDisconnectPlan,
        logger: HookLogger,
    ): Boolean = when (plan.primaryAction) {
        PrimaryDisconnectAction.NONE -> false
        PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT -> {
            wifiManager != null && runCatching { wifiManager.disconnect() }.getOrDefault(false)
        }
        PrimaryDisconnectAction.DISABLE_EPHEMERAL_AND_DISCONNECT -> {
            if (wifiManager == null) {
                false
            } else {
                val key = plan.ephemeralKey
                if (key != null && binding.wifiDisableEphemeralMethod != null) {
                    runCatching { binding.wifiDisableEphemeralMethod.invoke(wifiManager, key) }
                        .onFailure { logger.error("disableEphemeralNetwork failed", it) }
                }
                runCatching { wifiManager.disconnect() }.getOrDefault(false)
            }
        }
        PrimaryDisconnectAction.HOTSPOT_NETWORK_DISCONNECT -> {
            val disconnected = disconnectHotspotNetwork(binding, entry)
            if (disconnected) {
                true
            } else {
                wifiManager != null && runCatching { wifiManager.disconnect() }.getOrDefault(false)
            }
        }
        PrimaryDisconnectAction.MERGED_CARRIER_STOP_RESTRICT -> {
            if (wifiManager == null) {
                false
            } else {
                val stopped = binding.wifiStopRestrictAutoJoinMethod?.let { method ->
                    runCatching {
                        method.invoke(wifiManager)
                        true
                    }.onFailure { logger.error("stopRestrictingAutoJoinToSubscriptionId failed", it) }
                        .getOrDefault(false)
                } ?: false
                runCatching { wifiManager.startScan() }
                stopped
            }
        }
    }

    private fun disconnectHotspotNetwork(binding: Binding, entry: Any): Boolean {
        if (binding.hotspotNetworkEntryClass?.isInstance(entry) != true) return false
        val manager = binding.hotspotSharedConnManagerField?.get(entry) ?: return false
        val hotspotData = binding.hotspotNetworkDataField?.get(entry) ?: return false
        val method = manager.javaClass.methods.firstOrNull {
            it.name == "disconnectHotspotNetwork" && it.parameterCount == 1
        } ?: return false
        return runCatching {
            method.invoke(manager, hotspotData)
            true
        }.getOrDefault(false)
    }

    private fun isCurrentSlaveWifiEntry(binding: Binding, slaveHelper: Any?, entry: Any): Boolean {
        if (slaveHelper == null) return false
        val enabled = runCatching { binding.slaveEnabledField?.getBoolean(slaveHelper) }.getOrNull() == true
        val connected = runCatching { binding.slaveConnectedField?.getBoolean(slaveHelper) }.getOrNull() == true
        if (!enabled || !connected) return false

        val scanResults = readEntryScanResults(binding, entry) ?: return false
        return runCatching {
            binding.isCurrentSlaveWifiMethod?.invoke(slaveHelper, scanResults) as? Boolean
        }.getOrNull() == true
    }

    private fun readEntryScanResults(binding: Binding, entry: Any): Set<*>? {
        binding.companionGetScanResultsMethod?.let { method ->
            val fromCompanion = runCatching { method.invoke(null, entry) as? Set<*> }.getOrNull()
            if (fromCompanion != null) return fromCompanion
        }
        if (binding.standardWifiEntryClass?.isInstance(entry) == true) {
            binding.standardGetScanResultsMethod?.let { method ->
                return runCatching { method.invoke(entry) as? Set<*> }.getOrNull()
            }
        }
        return null
    }

    private fun readSlaveHelperNetworkId(binding: Binding, slaveHelper: Any?): Int? {
        if (slaveHelper == null) return null
        val info = binding.slaveConnInfoField?.get(slaveHelper) as? WifiInfo ?: return null
        return info.networkId
    }

    private fun readSlaveUtilsNetworkId(binding: Binding, slaveUtils: Any?): Int? {
        if (slaveUtils == null) return null
        val info = runCatching {
            binding.slaveUtilsGetConnInfoMethod?.invoke(slaveUtils) as? WifiInfo
        }.getOrNull() ?: return null
        return info.networkId
    }

    private fun disconnectSlaveWifi(binding: Binding, slaveUtils: Any?): Boolean {
        if (slaveUtils == null) return false
        val valid = binding.slaveUtilsCheckValidMethod?.let { method ->
            runCatching { method.invoke(slaveUtils) as? Boolean }.getOrNull()
        } ?: true
        if (!valid) return false

        val manager = runCatching {
            binding.slaveUtilsGetManagerMethod?.invoke(slaveUtils)
        }.getOrNull() ?: return false

        val cachedMethod = binding.slaveUtilsDisconnectField?.get(slaveUtils) as? Method
        if (cachedMethod != null) {
            return runCatching {
                cachedMethod.isAccessible = true
                (cachedMethod.invoke(manager) as? Boolean) ?: true
            }.getOrDefault(false)
        }

        val fallbackMethod = findMethod(manager.javaClass, "disconnectSlaveWifi") ?: return false
        return runCatching {
            (fallbackMethod.invoke(manager) as? Boolean) ?: true
        }.getOrDefault(false)
    }

    private fun scheduleAdapterRefresh(binding: Binding, adapter: Any) {
        val updateMethod = binding.updateItemsMethod ?: return
        mainHandler.postDelayed({
            runCatching { updateMethod.invoke(adapter) }
        }, SLAVE_REFRESH_DELAY_MS)
    }

    private fun resolveWifiManager(binding: Binding, entry: Any, tile: Any?): WifiManager? {
        val fromEntry = binding.entryWifiManagerField?.get(entry) as? WifiManager
        if (fromEntry != null) return fromEntry
        val context = tile?.let { binding.tileContextField?.get(it) as? Context } ?: return null
        return context.applicationContext.getSystemService(WifiManager::class.java)
    }

    private fun resolveEntryDebounceKey(binding: Binding, entry: Any, ssid: String?): String {
        val key = runCatching { binding.entryGetKeyMethod?.invoke(entry) as? String }.getOrNull()
        if (!key.isNullOrEmpty()) return key
        if (!ssid.isNullOrEmpty()) return ssid
        return System.identityHashCode(entry).toString()
    }

    private fun performHapticFeedback(binding: Binding, tile: Any?) {
        if (tile == null) return
        runCatching {
            val lazy = binding.tileHapticLazyField?.get(tile) ?: return
            val getMethod = lazy.javaClass.getMethod("get")
            val haptic = getMethod.invoke(lazy) ?: return
            findMethod(haptic.javaClass, "meshNormal")?.invoke(haptic)
        }
    }

    private fun findMethod(start: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        var current: Class<*>? = start
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return start.interfaces.firstNotNullOfOrNull { iface ->
            runCatching { iface.getMethod(name, *parameterTypes).apply { isAccessible = true } }.getOrNull()
        }
    }

    private fun findField(start: Class<*>, name: String): Field? {
        var current: Class<*>? = start
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }
}
