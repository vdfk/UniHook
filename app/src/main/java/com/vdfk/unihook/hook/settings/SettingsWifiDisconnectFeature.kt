package com.vdfk.unihook.hook.settings

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.view.View
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

@SuppressLint("DiscouragedApi")
internal object SettingsWifiDisconnectFeature {
    private const val HOOK_ID = "settings-wifi-disconnect"
    private const val FRAGMENT_CLASS = "com.android.settings.wifi.MiuiWifiDetailFragment"
    private const val EASY_TETHER_FRAGMENT_CLASS = "com.android.settings.wifi.MiuiEasyTetherDetailFragment"
    private const val DETAIL_PREFERENCE_CLASS = "com.android.settings.wifi.MiuiWifiDetailPreference"
    private const val PREFERENCE_CLASS = "androidx.preference.Preference"
    private const val PREFERENCE_GROUP_CLASS = "androidx.preference.PreferenceGroup"
    private const val CLICK_LISTENER_CLASS = "androidx.preference.Preference\$OnPreferenceClickListener"
    private const val WIFI_ENTRY_CLASS = "com.android.wifitrackerlib.WifiEntry"
    private const val DISCONNECT_CALLBACK_CLASS = "com.android.wifitrackerlib.WifiEntry\$DisconnectCallback"
    private const val MIUIX_ALERT_BUILDER_CLASS = "miuix.appcompat.app.AlertDialog\$Builder"
    private const val MIUIX_HAPTIC_CONSTANTS_CLASS = "miuix.view.HapticFeedbackConstants"
    private const val MIUIX_SPRING_BACK_LAYOUT_CLASS = "miuix.springback.view.SpringBackLayout"

    private const val KEY_DISCONNECT = "wifi_detail_disconnect"
    private const val KEY_DELETE = "wifi_detail_delete"
    private const val TITLE_DISCONNECT = "断开连接"
    private const val DIALOG_MESSAGE = "将断开与此网络的连接，自动连接将在下次手动重连前禁用"
    private const val FALLBACK_RED_COLOR = 0xFFF22424.toInt()
    private const val PREFERENCE_DEFAULT_ORDER = Int.MAX_VALUE

    private val showingDialogs: MutableMap<Any, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    private class Binding(loader: ClassLoader) {
        val fragmentClass: Class<*> = Class.forName(FRAGMENT_CLASS, false, loader)
        val detailPreferenceClass: Class<*> = Class.forName(DETAIL_PREFERENCE_CLASS, false, loader)
        val preferenceClass: Class<*> = Class.forName(PREFERENCE_CLASS, false, loader)
        val preferenceGroupClass: Class<*> = Class.forName(PREFERENCE_GROUP_CLASS, false, loader)
        val clickListenerClass: Class<*> = Class.forName(CLICK_LISTENER_CLASS, false, loader)
        val wifiEntryClass: Class<*> = Class.forName(WIFI_ENTRY_CLASS, false, loader)
        val disconnectCallbackClass: Class<*>? = runCatching {
            Class.forName(DISCONNECT_CALLBACK_CLASS, false, loader)
        }.getOrNull()
        val miuixAlertBuilderClass: Class<*>? = runCatching {
            Class.forName(MIUIX_ALERT_BUILDER_CLASS, false, loader)
        }.getOrNull()
        val miuixHapticConstantsClass: Class<*>? = runCatching {
            Class.forName(MIUIX_HAPTIC_CONSTANTS_CLASS, false, loader)
        }.getOrNull()
        val miuixSpringBackLayoutClass: Class<*>? = runCatching {
            Class.forName(MIUIX_SPRING_BACK_LAYOUT_CLASS, false, loader)
        }.getOrNull()

        val initPreferenceMethod: Method = fragmentClass.getDeclaredMethod("initPreference").apply {
            isAccessible = true
        }
        val getListViewMethod: Method? = findMethod(fragmentClass, "getListView")
        val setScrollBarVisibleMethod: Method? = findMethod(
            fragmentClass,
            "setScrollBarVisible",
            Boolean::class.javaPrimitiveType!!,
        )
        val springBackEnableMethod: Method? = miuixSpringBackLayoutClass?.let {
            findMethod(it, "setSpringBackEnable", Boolean::class.javaPrimitiveType!!)
        }
        val springBackNestedScrollMethod: Method? = miuixSpringBackLayoutClass?.let {
            findMethod(it, "setNestedScrollingEnabled", Boolean::class.javaPrimitiveType!!)
        }
        val isConnectedOrConnectingMethod: Method? = findMethod(fragmentClass, "isConnectedOrConnecting", wifiEntryClass)
        val usePrimaryWifiInfoMethod: Method? = findMethod(fragmentClass, "usePrimaryWifiInfo")
        val setVisibilityMethod: Method? = findMethod(
            fragmentClass,
            "setVisibility",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        val getActivityMethod: Method = requireNotNull(findMethod(fragmentClass, "getActivity")) {
            "getActivity() not found on $FRAGMENT_CLASS"
        }
        val isAddedMethod: Method? = findMethod(fragmentClass, "isAdded")
        val finishMethod: Method? = findMethod(fragmentClass, "finish")

        val actionCategoryField: Field = requireNotNull(findField(fragmentClass, "mActionCategory")) {
            "mActionCategory not found on $FRAGMENT_CLASS"
        }
        val wifiEntryField: Field? = findField(fragmentClass, "mWifiEntry")
        val wifiManagerField: Field? = findField(fragmentClass, "mWifiManager")
        val selectWifiConfigField: Field? = findField(fragmentClass, "mSelectWifiConfig")
        val networkIdField: Field? = findField(fragmentClass, "mNetworkId")
        val isEasyTetherField: Field? = findField(fragmentClass, "mIsEasyTether")
        val isSlaveWifiField: Field? = findField(fragmentClass, "mIsSlaveWifi")
        val slaveWifiUtilsField: Field? = findField(fragmentClass, "mSlaveWifiUtils")
        val isDismissField: Field? = findField(fragmentClass, "mIsDismiss")
        val hapticField: Field? = findField(fragmentClass, "mHhapticFeedbackCompat")
        val reconnectHandlerField: Field? = findField(fragmentClass, "mReconnectHandler")
        val reconnectRunnableField: Field? = findField(fragmentClass, "mReconnectRunnable")

        val detailPreferenceCtor = detailPreferenceClass.getConstructor(Context::class.java).apply {
            isAccessible = true
        }
        val setTitleColorResMethod: Method? = findMethod(
            detailPreferenceClass,
            "setTitleColorRes",
            Int::class.javaPrimitiveType!!,
        )
        val setKeyMethod: Method = requireNotNull(findMethod(preferenceClass, "setKey", String::class.java))
        val getKeyMethod: Method = requireNotNull(findMethod(preferenceClass, "getKey"))
        val setTitleMethod: Method = requireNotNull(findMethod(preferenceClass, "setTitle", CharSequence::class.java))
        val getOrderMethod: Method = requireNotNull(findMethod(preferenceClass, "getOrder"))
        val setOrderMethod: Method = requireNotNull(findMethod(preferenceClass, "setOrder", Int::class.javaPrimitiveType!!))
        val setOnPreferenceClickListenerMethod: Method = requireNotNull(
            findMethod(preferenceClass, "setOnPreferenceClickListener", clickListenerClass),
        )

        val findPreferenceMethod: Method = requireNotNull(
            findMethod(preferenceGroupClass, "findPreference", CharSequence::class.java),
        )
        val getPreferenceCountMethod: Method = requireNotNull(findMethod(preferenceGroupClass, "getPreferenceCount"))
        val getPreferenceMethod: Method = requireNotNull(
            findMethod(preferenceGroupClass, "getPreference", Int::class.javaPrimitiveType!!),
        )
        val removePreferenceMethod: Method = requireNotNull(
            findMethod(preferenceGroupClass, "removePreference", preferenceClass),
        )
        val addPreferenceMethod: Method = requireNotNull(
            findMethod(preferenceGroupClass, "addPreference", preferenceClass),
        )

        val getConnectedStateMethod: Method? = findMethod(wifiEntryClass, "getConnectedState")
        val getWifiConfigurationMethod: Method? = findMethod(wifiEntryClass, "getWifiConfiguration")
        val canDisconnectMethod: Method? = findMethod(wifiEntryClass, "canDisconnect")
        val entryDisconnectMethod: Method? = disconnectCallbackClass?.let {
            findMethod(wifiEntryClass, "disconnect", it)
        }
    }

    fun install(installer: HookInstaller, logger: HookLogger, loader: ClassLoader) {
        val binding = Binding(loader)
        installer.install(HOOK_ID, binding.initPreferenceMethod, XposedInterface.PRIORITY_DEFAULT) { chain ->
            val result = chain.proceed()
            val fragment = chain.thisObject
            if (fragment != null) {
                try {
                    onAfterInitPreference(binding, fragment, logger)
                } catch (error: Throwable) {
                    logger.error("Failed to attach disconnect preference", error)
                }
            }
            result
        }
        logger.info("Hooked $FRAGMENT_CLASS#initPreference")
    }

    private fun onAfterInitPreference(binding: Binding, fragment: Any, logger: HookLogger) {
        if (isEasyTetherFragment(binding, fragment)) return

        disableInnerScrollContainer(binding, fragment)

        val actionCategory = binding.actionCategoryField.get(fragment) ?: return
        removeExistingDisconnectPreference(binding, actionCategory)

        val activity = binding.getActivityMethod.invoke(fragment) as? Activity ?: return
        val wifiEntry = binding.wifiEntryField?.get(fragment)
        if (!isConnectedOrConnecting(binding, fragment, wifiEntry)) return

        ensurePrefsContainerVisible(binding, fragment, activity)

        val disconnectPref = binding.detailPreferenceCtor.newInstance(activity)
        binding.setKeyMethod.invoke(disconnectPref, KEY_DISCONNECT)
        binding.setTitleMethod.invoke(disconnectPref, TITLE_DISCONNECT)
        binding.setTitleColorResMethod?.invoke(disconnectPref, resolveRedColor(activity))

        val clickListener = Proxy.newProxyInstance(
            binding.clickListenerClass.classLoader,
            arrayOf(binding.clickListenerClass),
        ) { _, method, _ ->
            if (method.name == "onPreferenceClick") {
                try {
                    showDisconnectDialog(binding, fragment, logger)
                } catch (error: Throwable) {
                    logger.error("Failed to show disconnect dialog", error)
                }
                true
            } else {
                false
            }
        }
        binding.setOnPreferenceClickListenerMethod.invoke(disconnectPref, clickListener)

        insertAboveDelete(binding, actionCategory, disconnectPref)
    }

    private fun disableInnerScrollContainer(binding: Binding, fragment: Any) {
        runCatching {
            binding.setScrollBarVisibleMethod?.invoke(fragment, false)
            val listView = binding.getListViewMethod?.invoke(fragment) as? View ?: return
            listView.isNestedScrollingEnabled = false
            listView.overScrollMode = View.OVER_SCROLL_NEVER
            val parent = listView.parent as? View ?: return
            val springClass = binding.miuixSpringBackLayoutClass
            if (springClass != null && springClass.isInstance(parent)) {
                parent.isEnabled = false
                binding.springBackEnableMethod?.invoke(parent, false)
                binding.springBackNestedScrollMethod?.invoke(parent, false)
                if (parent.scrollY != 0) {
                    parent.scrollTo(0, 0)
                }
            }
        }
    }

    private fun insertAboveDelete(binding: Binding, actionCategory: Any, disconnectPref: Any) {
        val count = (binding.getPreferenceCountMethod.invoke(actionCategory) as? Int) ?: 0
        val children = ArrayList<Any>(count)
        val keys = ArrayList<String?>(count)
        for (i in 0 until count) {
            val child = binding.getPreferenceMethod.invoke(actionCategory, i) ?: continue
            children += child
            keys += binding.getKeyMethod.invoke(child) as? String
        }

        val insertIndex = WifiDisconnectPlanner.insertionIndexBeforeDelete(keys, KEY_DELETE)
        if (insertIndex >= children.size) {
            binding.addPreferenceMethod.invoke(actionCategory, disconnectPref)
            return
        }

        val deletePref = children[insertIndex]
        val deleteOrder = (binding.getOrderMethod.invoke(deletePref) as? Int) ?: PREFERENCE_DEFAULT_ORDER
        val baseOrder = if (deleteOrder != PREFERENCE_DEFAULT_ORDER) deleteOrder else insertIndex

        val trailing = children.subList(insertIndex, children.size).toList()
        for (pref in trailing) {
            binding.removePreferenceMethod.invoke(actionCategory, pref)
        }

        binding.setOrderMethod.invoke(disconnectPref, baseOrder)
        binding.addPreferenceMethod.invoke(actionCategory, disconnectPref)

        trailing.forEachIndexed { offset, pref ->
            binding.setOrderMethod.invoke(pref, baseOrder + 1 + offset)
            binding.addPreferenceMethod.invoke(actionCategory, pref)
        }
    }

    private fun removeExistingDisconnectPreference(binding: Binding, actionCategory: Any) {
        val existing = binding.findPreferenceMethod.invoke(actionCategory, KEY_DISCONNECT)
        if (existing != null) {
            binding.removePreferenceMethod.invoke(actionCategory, existing)
        }
    }

    private fun showDisconnectDialog(binding: Binding, fragment: Any, logger: HookLogger) {
        val activity = binding.getActivityMethod.invoke(fragment) as? Activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        performLightHaptic(binding, fragment)
        if (!tryAcquireDialogLock(binding, fragment)) return

        val onConfirm = DialogInterface.OnClickListener { _, _ ->
            try {
                executeDisconnect(binding, fragment, activity, logger)
            } catch (error: Throwable) {
                logger.error("Failed to execute Wi-Fi disconnect", error)
            }
            finishFragment(binding, fragment)
        }
        val onDismiss = DialogInterface.OnDismissListener {
            releaseDialogLock(binding, fragment)
        }

        val shownWithMiuix = tryShowMiuixDialog(binding, activity, onConfirm, onDismiss, logger)
        if (!shownWithMiuix) {
            try {
                AlertDialog.Builder(activity)
                    .setTitle(TITLE_DISCONNECT)
                    .setMessage(DIALOG_MESSAGE)
                    .setPositiveButton(android.R.string.ok, onConfirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(onDismiss)
                    .show()
            } catch (error: Throwable) {
                releaseDialogLock(binding, fragment)
                throw error
            }
        }
    }

    private fun tryShowMiuixDialog(
        binding: Binding,
        activity: Activity,
        onConfirm: DialogInterface.OnClickListener,
        onDismiss: DialogInterface.OnDismissListener,
        logger: HookLogger,
    ): Boolean {
        val builderClass = binding.miuixAlertBuilderClass ?: return false
        return try {
            val themeId = activity.resources.getIdentifier(
                "AlertDialog.Theme.DayNight",
                "style",
                activity.packageName,
            )
            val builder = if (themeId != 0) {
                builderClass.getConstructor(Context::class.java, Int::class.javaPrimitiveType)
                    .newInstance(activity, themeId)
            } else {
                builderClass.getConstructor(Context::class.java).newInstance(activity)
            }
            builderClass.getMethod("setTitle", CharSequence::class.java)
                .invoke(builder, TITLE_DISCONNECT)
            builderClass.getMethod("setMessage", CharSequence::class.java)
                .invoke(builder, DIALOG_MESSAGE)
            builderClass.getMethod(
                "setPositiveButton",
                Int::class.javaPrimitiveType,
                DialogInterface.OnClickListener::class.java,
            ).invoke(builder, android.R.string.ok, onConfirm)
            builderClass.getMethod(
                "setNegativeButton",
                Int::class.javaPrimitiveType,
                DialogInterface.OnClickListener::class.java,
            ).invoke(builder, android.R.string.cancel, null)
            builderClass.getMethod(
                "setOnDismissListener",
                DialogInterface.OnDismissListener::class.java,
            ).invoke(builder, onDismiss)
            builderClass.getMethod("show").invoke(builder)
            true
        } catch (error: Throwable) {
            logger.error("MIUIX AlertDialog unavailable, falling back to framework dialog", error)
            false
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun executeDisconnect(
        binding: Binding,
        fragment: Any,
        activity: Activity,
        logger: HookLogger,
    ) {
        cancelPendingReconnect(binding, fragment)

        val wifiEntry = binding.wifiEntryField?.get(fragment)
        val connectedOrConnecting = isConnectedOrConnecting(binding, fragment, wifiEntry)
        val wifiManager = (binding.wifiManagerField?.get(fragment) as? WifiManager)
            ?: activity.applicationContext.getSystemService(WifiManager::class.java)
        val slaveWifiUtils = binding.slaveWifiUtilsField?.get(fragment)
        val isSlaveWifi = isSlaveWifiConnection(binding, fragment)

        val entryConfig = wifiEntry?.let { entry ->
            runCatching { binding.getWifiConfigurationMethod?.invoke(entry) as? WifiConfiguration }.getOrNull()
        }
        val selectedConfig = binding.selectWifiConfigField?.get(fragment) as? WifiConfiguration
        val fieldNetworkId = binding.networkIdField?.get(fragment) as? Int
        val slaveNetworkId = if (isSlaveWifi) readSlaveNetworkId(slaveWifiUtils) else null
        val targetNetworkId = if (isSlaveWifi) {
            WifiDisconnectPlanner.resolveNetworkId(
                slaveNetworkId,
                entryConfig?.networkId,
                selectedConfig?.networkId,
                fieldNetworkId,
            )
        } else {
            WifiDisconnectPlanner.resolveNetworkId(
                entryConfig?.networkId,
                selectedConfig?.networkId,
                fieldNetworkId,
            )
        }

        val primaryConnectedNetworkId = runCatching {
            wifiManager?.connectionInfo?.networkId
        }.getOrNull() ?: -1

        val canEntryDisconnect = wifiEntry != null &&
            binding.entryDisconnectMethod != null &&
            runCatching { binding.canDisconnectMethod?.invoke(wifiEntry) as? Boolean }.getOrNull() == true

        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = connectedOrConnecting,
                isSlaveWifi = isSlaveWifi,
                networkId = targetNetworkId,
                primaryConnectedNetworkId = primaryConnectedNetworkId,
                canEntryDisconnect = canEntryDisconnect,
            ),
        )
        if (!plan.shouldAct) {
            logger.info("Skip disconnect: target Wi-Fi is no longer connected")
            return
        }

        var disabled = false
        if (plan.disableNetworkId != null && wifiManager != null) {
            disabled = runCatching { wifiManager.disableNetwork(plan.disableNetworkId) }.getOrDefault(false)
        }

        if (plan.disconnectSlave) {
            val slaveDisconnected = disconnectSlaveWifi(slaveWifiUtils)
            logger.info("Disconnected slave Wi-Fi netId=${plan.disableNetworkId} disabled=$disabled slave=$slaveDisconnected")
            return
        }

        var disconnected = false
        if (plan.useWifiEntryDisconnect && wifiEntry != null && binding.entryDisconnectMethod != null) {
            disconnected = runCatching {
                binding.entryDisconnectMethod.invoke(wifiEntry, null)
                true
            }.getOrDefault(false)
        }
        if ((!disconnected || plan.useWifiManagerDisconnect) && wifiManager != null) {
            disconnected = runCatching { wifiManager.disconnect() }.getOrDefault(false)
        }
        logger.info("Disconnected primary Wi-Fi netId=${plan.disableNetworkId} disabled=$disabled disconnected=$disconnected")
    }

    private fun isEasyTetherFragment(binding: Binding, fragment: Any): Boolean {
        if (fragment.javaClass.name == EASY_TETHER_FRAGMENT_CLASS) return true
        return (binding.isEasyTetherField?.get(fragment) as? Boolean) == true
    }

    private fun isConnectedOrConnecting(binding: Binding, fragment: Any, wifiEntry: Any?): Boolean {
        val fragmentResult = binding.isConnectedOrConnectingMethod?.let { method ->
            runCatching { method.invoke(fragment, wifiEntry) as? Boolean }.getOrNull()
        } ?: false
        if (fragmentResult) return true
        val connectedState = wifiEntry?.let { entry ->
            runCatching { binding.getConnectedStateMethod?.invoke(entry) as? Int }.getOrNull()
        } ?: 0
        return connectedState != 0
    }

    private fun isSlaveWifiConnection(binding: Binding, fragment: Any): Boolean {
        val usePrimary = binding.usePrimaryWifiInfoMethod?.let { method ->
            runCatching { method.invoke(fragment) as? Boolean }.getOrNull()
        }
        if (usePrimary != null) return !usePrimary
        return (binding.isSlaveWifiField?.get(fragment) as? Boolean) == true
    }

    private fun readSlaveNetworkId(slaveWifiUtils: Any?): Int? {
        if (slaveWifiUtils == null) return null
        return runCatching {
            val method = findMethod(slaveWifiUtils.javaClass, "getWifiSlaveConnectionInfo") ?: return null
            val info = method.invoke(slaveWifiUtils) as? WifiInfo ?: return null
            info.networkId
        }.getOrNull()
    }

    private fun disconnectSlaveWifi(slaveWifiUtils: Any?): Boolean {
        if (slaveWifiUtils == null) return false
        return runCatching {
            val method = findMethod(slaveWifiUtils.javaClass, "disconnectSlaveWifi") ?: return false
            (method.invoke(slaveWifiUtils) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun ensurePrefsContainerVisible(binding: Binding, fragment: Any, activity: Activity) {
        val setVisibility = binding.setVisibilityMethod ?: return
        val containerId = activity.resources.getIdentifier("prefs_container", "id", activity.packageName)
        if (containerId != 0) {
            runCatching { setVisibility.invoke(fragment, containerId, View.VISIBLE) }
        }
    }

    private fun resolveRedColor(activity: Activity): Int {
        val res = activity.resources
        val pkg = activity.packageName
        val disconnectColorId = res.getIdentifier("wifi_detail_disconnect_color", "color", pkg)
        if (disconnectColorId != 0) return activity.getColor(disconnectColorId)
        val deleteColorId = res.getIdentifier("wifi_detail_delete_color", "color", pkg)
        if (deleteColorId != 0) return activity.getColor(deleteColorId)
        return FALLBACK_RED_COLOR
    }

    private fun performLightHaptic(binding: Binding, fragment: Any) {
        runCatching {
            val haptic = binding.hapticField?.get(fragment) ?: return
            val constants = binding.miuixHapticConstantsClass ?: return
            val tapLight = constants.getField("MIUI_TAP_LIGHT").getInt(null)
            findMethod(haptic.javaClass, "performHapticFeedback", Int::class.javaPrimitiveType!!)
                ?.invoke(haptic, tapLight)
        }
    }

    private fun tryAcquireDialogLock(binding: Binding, fragment: Any): Boolean {
        val field = binding.isDismissField
        if (field != null) {
            val isDismiss = (runCatching { field.getBoolean(fragment) }.getOrNull()) ?: true
            if (!isDismiss) return false
            runCatching { field.setBoolean(fragment, false) }
            return true
        }
        synchronized(showingDialogs) {
            if (showingDialogs[fragment] == true) return false
            showingDialogs[fragment] = true
            return true
        }
    }

    private fun releaseDialogLock(binding: Binding, fragment: Any) {
        val field = binding.isDismissField
        if (field != null) {
            runCatching { field.setBoolean(fragment, true) }
        }
        showingDialogs.remove(fragment)
    }

    private fun cancelPendingReconnect(binding: Binding, fragment: Any) {
        runCatching {
            val handler = binding.reconnectHandlerField?.get(fragment) as? Handler ?: return
            val runnable = binding.reconnectRunnableField?.get(fragment) as? Runnable ?: return
            handler.removeCallbacks(runnable)
        }
    }

    private fun finishFragment(binding: Binding, fragment: Any) {
        runCatching {
            val added = binding.isAddedMethod?.let { it.invoke(fragment) as? Boolean } ?: true
            if (added) {
                binding.finishMethod?.invoke(fragment)
            }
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
        return null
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
