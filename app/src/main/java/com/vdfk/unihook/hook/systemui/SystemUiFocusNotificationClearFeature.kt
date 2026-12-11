package com.vdfk.unihook.hook.systemui

import android.app.Notification
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.Executor

internal object SystemUiFocusNotificationClearFeature {
    private const val HOOK_ENTRY_CLEARABLE_ID = "systemui-focus-notification-entry-clearable"
    private const val HOOK_DISMISS_ALL_ID = "systemui-focus-notification-dismiss-all"

    private const val NOTIFICATION_ENTRY_CLASS =
        "com.android.systemui.statusbar.notification.collection.NotificationEntry"
    private const val DISMISS_STATE_CLASS =
        "com.android.systemui.statusbar.notification.collection.NotificationEntry\$DismissState"
    private const val EXPANDED_NOTIFICATION_CLASS =
        "com.android.systemui.statusbar.notification.ExpandedNotification"
    private const val FOCUS_UTILS_CLASS =
        "com.android.systemui.statusbar.notification.utils.FocusUtils"
    private const val NOTIF_COLLECTION_CLASS =
        "com.android.systemui.statusbar.notification.collection.NotifCollection"
    private const val STATUS_BAR_SERVICE_CLASS =
        "com.android.internal.statusbar.IStatusBarService"
    private const val NOTIFICATION_VISIBILITY_CLASS =
        "com.android.internal.statusbar.NotificationVisibility"

    private class Binding(loader: ClassLoader) {
        val notificationEntryClass: Class<*> = Class.forName(NOTIFICATION_ENTRY_CLASS, false, loader)
        val dismissStateClass: Class<*> = Class.forName(DISMISS_STATE_CLASS, false, loader)
        val expandedNotificationClass: Class<*> = Class.forName(EXPANDED_NOTIFICATION_CLASS, false, loader)
        val notifCollectionClass: Class<*> = Class.forName(NOTIF_COLLECTION_CLASS, false, loader)
        val statusBarServiceClass: Class<*> = Class.forName(STATUS_BAR_SERVICE_CLASS, false, loader)
        val notificationVisibilityClass: Class<*> = Class.forName(NOTIFICATION_VISIBILITY_CLASS, false, loader)
        val focusUtilsClass: Class<*>? = runCatching {
            Class.forName(FOCUS_UTILS_CLASS, false, loader)
        }.getOrNull()

        val entryIsClearableMethod: Method = notificationEntryClass
            .getDeclaredMethod("isClearable")
            .apply { isAccessible = true }
        val entryGetAttachedChildrenMethod: Method? = findMethod(notificationEntryClass, "getAttachedNotifChildren")
        val entryIsCanceledMethod: Method? = findMethod(notificationEntryClass, "isCanceled")
        val entrySbnField: Field = requireNotNull(findField(notificationEntryClass, "mSbn")) {
            "mSbn not found on $NOTIFICATION_ENTRY_CLASS"
        }
        val entryDismissStateField: Field = requireNotNull(findField(notificationEntryClass, "mDismissState")) {
            "mDismissState not found on $NOTIFICATION_ENTRY_CLASS"
        }
        val entryDismissInterceptorsField: Field? = findField(notificationEntryClass, "mDismissInterceptors")
        val entryRankingField: Field? = findField(notificationEntryClass, "mRanking")
        val entryRowField: Field? = findField(notificationEntryClass, "row")

        val dismissedStateEnum: Any = requireNotNull(
            dismissStateClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "DISMISSED" },
        ) {
            "DISMISSED constant not found on $DISMISS_STATE_CLASS"
        }

        val expandedIsClearableMethod: Method = requireNotNull(
            findMethod(expandedNotificationClass, "isClearable"),
        ) {
            "isClearable() not found on $EXPANDED_NOTIFICATION_CLASS"
        }
        val expandedIsFocusField: Field? = findField(expandedNotificationClass, "mIsFocusNotification")
        val expandedIsMediaField: Field? = findField(expandedNotificationClass, "isMediaNotification")
        val expandedPkgNameField: Field? = findField(expandedNotificationClass, "mPkgName")
        val expandedGetOpPkgMethod: Method? = findMethod(expandedNotificationClass, "getOpPkg")

        val focusUtilsIsFocusMethod: Method? = focusUtilsClass?.let {
            findMethod(it, "isFocusNotification", Notification::class.java)
        }
        val notificationIsMediaMethod: Method? = findMethod(Notification::class.java, "isMediaNotification")
        val userHandleGetIdentifierMethod: Method = requireNotNull(
            findMethod(UserHandle::class.java, "getIdentifier"),
        ) {
            "getIdentifier() not found on UserHandle"
        }

        val collectionDismissAllMethod: Method = notifCollectionClass
            .getDeclaredMethod("dismissAllNotifications", Int::class.javaPrimitiveType!!)
            .apply { isAccessible = true }
        val collectionReadOnlySetField: Field? = findField(notifCollectionClass, "mReadOnlyNotificationSet")
        val collectionNotificationSetField: Field? = findField(notifCollectionClass, "mNotificationSet")
        val collectionStatusBarServiceField: Field = requireNotNull(
            findField(notifCollectionClass, "mStatusBarService"),
        ) {
            "mStatusBarService not found on $NOTIF_COLLECTION_CLASS"
        }
        val collectionBgExecutorField: Field = requireNotNull(
            findField(notifCollectionClass, "mBgExecutor"),
        ) {
            "mBgExecutor not found on $NOTIF_COLLECTION_CLASS"
        }

        val visibilityObtainMethod: Method = requireNotNull(
            findMethod(
                notificationVisibilityClass,
                "obtain",
                String::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            ),
        ) {
            "obtain(String, int, int, boolean) not found on $NOTIFICATION_VISIBILITY_CLASS"
        }

        val statusBarClearMethod7: Method? = findMethod(
            statusBarServiceClass,
            "onNotificationClear",
            String::class.java,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            notificationVisibilityClass,
            Boolean::class.javaPrimitiveType!!,
        )
        val statusBarClearMethod6: Method? = findMethod(
            statusBarServiceClass,
            "onNotificationClear",
            String::class.java,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            notificationVisibilityClass,
        )

        init {
            require(collectionReadOnlySetField != null || collectionNotificationSetField != null) {
                "Neither mReadOnlyNotificationSet nor mNotificationSet found on $NOTIF_COLLECTION_CLASS"
            }
            require(expandedIsFocusField != null || focusUtilsIsFocusMethod != null) {
                "Neither mIsFocusNotification nor FocusUtils.isFocusNotification found"
            }
            require(statusBarClearMethod7 != null || statusBarClearMethod6 != null) {
                "onNotificationClear not found on $STATUS_BAR_SERVICE_CLASS"
            }
        }
    }

    private data class TrackedEntry(
        val entry: Any,
        val candidate: FocusDismissAllCandidate,
        val rank: Int,
    )

    fun install(installer: HookInstaller, logger: HookLogger, loader: ClassLoader) {
        val binding = Binding(loader)
        val specs = listOf(
            HookInstaller.Spec(
                HOOK_ENTRY_CLEARABLE_ID,
                binding.entryIsClearableMethod,
                XposedInterface.PRIORITY_DEFAULT,
                XposedInterface.Hooker { chain ->
                    val original = chain.proceed() as? Boolean ?: false
                    if (original) {
                        true
                    } else {
                        val entry = chain.thisObject
                        if (entry == null) {
                            false
                        } else {
                            try {
                                evaluateEntryClearable(binding, entry)
                            } catch (error: Throwable) {
                                logger.error("Failed to evaluate focus notification clearability", error)
                                false
                            }
                        }
                    }
                },
            ),
            HookInstaller.Spec(
                HOOK_DISMISS_ALL_ID,
                binding.collectionDismissAllMethod,
                XposedInterface.PRIORITY_DEFAULT,
                XposedInterface.Hooker { chain ->
                    val collection = chain.thisObject
                    val requestUserId = chain.args.firstOrNull() as? Int
                    val tracked = if (collection != null && requestUserId != null) {
                        try {
                            collectFocusCandidates(binding, collection, requestUserId)
                        } catch (error: Throwable) {
                            logger.error("Failed to snapshot focus notifications before dismissAll", error)
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    val result = chain.proceed()
                    if (collection != null && requestUserId != null && tracked.isNotEmpty()) {
                        try {
                            dispatchIndividualFocusClears(binding, collection, requestUserId, tracked, logger)
                        } catch (error: Throwable) {
                            logger.error("Failed to dispatch server-side clear for focus notifications", error)
                        }
                    }
                    result
                },
            ),
        )
        installer.installGroup(specs)
        logger.info(
            "Hooked $NOTIFICATION_ENTRY_CLASS#isClearable and " +
                "$NOTIF_COLLECTION_CLASS#dismissAllNotifications",
        )
    }

    private fun evaluateEntryClearable(binding: Binding, entry: Any): Boolean {
        val sbn = binding.entrySbnField.get(entry) as? StatusBarNotification ?: return false
        val selfSnapshot = snapshotSbn(binding, sbn)
        if (!FocusNotificationClearPolicy.isSbnClearable(selfSnapshot)) return false

        val children = readAttachedChildren(binding, entry)
        if (children.isEmpty()) return true

        val childSnapshots = ArrayList<FocusNotificationSnapshot>(children.size)
        for (child in children) {
            val childSbn = binding.entrySbnField.get(child) as? StatusBarNotification ?: return false
            childSnapshots += snapshotSbn(binding, childSbn)
        }
        return FocusNotificationClearPolicy.isEntryClearable(selfSnapshot, childSnapshots)
    }

    private fun collectFocusCandidates(
        binding: Binding,
        collection: Any,
        requestUserId: Int,
    ): List<TrackedEntry> {
        val entries = readCollectionEntries(binding, collection)
        if (entries.isEmpty()) return emptyList()

        val tracked = ArrayList<TrackedEntry>()
        for (entry in entries) {
            val sbn = binding.entrySbnField.get(entry) as? StatusBarNotification ?: continue
            val snapshot = snapshotSbn(binding, sbn)
            val candidate = FocusDismissAllCandidate(
                key = sbn.key.orEmpty(),
                packageName = readPackageName(binding, sbn),
                opPackageName = readOpPackageName(binding, sbn),
                entryUserId = readUserId(binding, sbn),
                snapshot = snapshot,
                isCanceled = isEntryCanceled(binding, entry),
                isAlreadyDismissed = isEntryDismissed(binding, entry),
                hasAttachedRow = binding.entryRowField?.get(entry) != null,
            )
            if (FocusNotificationClearPolicy.shouldTrackForIndividualClear(requestUserId, candidate)) {
                tracked += TrackedEntry(
                    entry = entry,
                    candidate = candidate,
                    rank = readEntryRank(binding, entry),
                )
            }
        }
        return tracked
    }

    private fun dispatchIndividualFocusClears(
        binding: Binding,
        collection: Any,
        requestUserId: Int,
        tracked: List<TrackedEntry>,
        logger: HookLogger,
    ) {
        val statusBarService = binding.collectionStatusBarServiceField.get(collection) ?: return
        val bgExecutor = binding.collectionBgExecutorField.get(collection) as? Executor ?: return
        val totalCount = readCollectionEntries(binding, collection).size.coerceAtLeast(tracked.size)

        var dispatchedCount = 0
        for (item in tracked) {
            val shouldDispatch = FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = requestUserId,
                candidate = item.candidate,
                isDismissedAfter = isEntryDismissed(binding, item.entry),
                isCanceledAfter = isEntryCanceled(binding, item.entry),
                hasDismissInterceptors = hasDismissInterceptors(binding, item.entry),
            )
            if (!shouldDispatch) continue

            val resolvedPkg = FocusNotificationClearPolicy.resolveClearPackageName(
                key = item.candidate.key,
                packageName = item.candidate.packageName,
                opPackageName = item.candidate.opPackageName,
            ) ?: continue
            val visibility = binding.visibilityObtainMethod.invoke(
                null,
                item.candidate.key,
                item.rank,
                totalCount,
                false,
            ) ?: continue
            val entryUserId = item.candidate.entryUserId
            val key = item.candidate.key

            bgExecutor.execute {
                try {
                    invokeStatusBarClear(
                        binding = binding,
                        statusBarService = statusBarService,
                        pkg = resolvedPkg,
                        userId = entryUserId,
                        key = key,
                        visibility = visibility,
                    )
                } catch (error: Throwable) {
                    logger.error("onNotificationClear failed for focus notification $key", error)
                }
            }
            dispatchedCount += 1
        }
        if (dispatchedCount > 0) {
            logger.info("Dispatched onNotificationClear for $dispatchedCount focus notification(s) on user=$requestUserId")
        }
    }

    private fun invokeStatusBarClear(
        binding: Binding,
        statusBarService: Any,
        pkg: String,
        userId: Int,
        key: String,
        visibility: Any,
    ) {
        val method7 = binding.statusBarClearMethod7
        if (method7 != null) {
            method7.invoke(
                statusBarService,
                pkg,
                userId,
                key,
                FocusNotificationClearPolicy.DISMISSAL_SHADE,
                FocusNotificationClearPolicy.DISMISSAL_SENTIMENT_NEUTRAL,
                visibility,
                false,
            )
            return
        }
        val method6 = binding.statusBarClearMethod6 ?: return
        method6.invoke(
            statusBarService,
            pkg,
            userId,
            key,
            FocusNotificationClearPolicy.DISMISSAL_SHADE,
            FocusNotificationClearPolicy.DISMISSAL_SENTIMENT_NEUTRAL,
            visibility,
        )
    }

    private fun snapshotSbn(binding: Binding, sbn: StatusBarNotification): FocusNotificationSnapshot {
        val notification = sbn.notification
        val originalClearable = if (binding.expandedNotificationClass.isInstance(sbn)) {
            runCatching {
                binding.expandedIsClearableMethod.invoke(sbn) as? Boolean
            }.getOrNull() ?: sbn.isClearable
        } else {
            sbn.isClearable
        }
        val isFocus = readIsFocusNotification(binding, sbn, notification)
        val isMedia = readIsMediaNotification(binding, sbn, notification)
        return FocusNotificationSnapshot(
            originalSbnClearable = originalClearable,
            isFocusNotification = isFocus,
            isMediaNotification = isMedia,
            flags = notification?.flags ?: 0,
        )
    }

    private fun readIsFocusNotification(
        binding: Binding,
        sbn: StatusBarNotification,
        notification: Notification?,
    ): Boolean {
        if (binding.expandedIsFocusField != null && binding.expandedNotificationClass.isInstance(sbn)) {
            return runCatching { binding.expandedIsFocusField.getBoolean(sbn) }.getOrDefault(false)
        }
        if (notification != null && binding.focusUtilsIsFocusMethod != null) {
            return runCatching {
                binding.focusUtilsIsFocusMethod.invoke(null, notification) as? Boolean
            }.getOrNull() == true
        }
        return false
    }

    private fun readIsMediaNotification(
        binding: Binding,
        sbn: StatusBarNotification,
        notification: Notification?,
    ): Boolean {
        if (binding.expandedIsMediaField != null && binding.expandedNotificationClass.isInstance(sbn)) {
            if (runCatching { binding.expandedIsMediaField.getBoolean(sbn) }.getOrDefault(false)) {
                return true
            }
        }
        if (notification != null && binding.notificationIsMediaMethod != null) {
            return runCatching {
                binding.notificationIsMediaMethod.invoke(notification) as? Boolean
            }.getOrNull() == true
        }
        return false
    }

    private fun readPackageName(binding: Binding, sbn: StatusBarNotification): String? {
        if (binding.expandedPkgNameField != null && binding.expandedNotificationClass.isInstance(sbn)) {
            val pkg = binding.expandedPkgNameField.get(sbn) as? String
            if (!pkg.isNullOrEmpty()) return pkg
        }
        return sbn.packageName
    }

    private fun readOpPackageName(binding: Binding, sbn: StatusBarNotification): String? {
        if (binding.expandedGetOpPkgMethod != null && binding.expandedNotificationClass.isInstance(sbn)) {
            val opPkg = runCatching { binding.expandedGetOpPkgMethod.invoke(sbn) as? String }.getOrNull()
            if (!opPkg.isNullOrEmpty()) return opPkg
        }
        return sbn.packageName
    }

    private fun readUserId(binding: Binding, sbn: StatusBarNotification): Int =
        runCatching { binding.userHandleGetIdentifierMethod.invoke(sbn.user) as? Int }.getOrNull()
            ?: Int.MIN_VALUE

    private fun readAttachedChildren(binding: Binding, entry: Any): List<Any> {
        val method = binding.entryGetAttachedChildrenMethod ?: return emptyList()
        val raw = runCatching { method.invoke(entry) as? List<*> }.getOrNull() ?: return emptyList()
        return raw.filterNotNull()
    }

    private fun readCollectionEntries(binding: Binding, collection: Any): List<Any> {
        val readOnly = binding.collectionReadOnlySetField?.get(collection) as? Collection<*>
        if (readOnly != null) return readOnly.filterNotNull()
        val map = binding.collectionNotificationSetField?.get(collection) as? Map<*, *>
        return map?.values?.filterNotNull().orEmpty()
    }

    private fun isEntryCanceled(binding: Binding, entry: Any): Boolean {
        val method = binding.entryIsCanceledMethod ?: return false
        return runCatching { method.invoke(entry) as? Boolean }.getOrNull() == true
    }

    private fun isEntryDismissed(binding: Binding, entry: Any): Boolean =
        binding.entryDismissStateField.get(entry) === binding.dismissedStateEnum

    private fun hasDismissInterceptors(binding: Binding, entry: Any): Boolean {
        val interceptors = binding.entryDismissInterceptorsField?.get(entry) as? Collection<*>
        return !interceptors.isNullOrEmpty()
    }

    private fun readEntryRank(binding: Binding, entry: Any): Int {
        val ranking = binding.entryRankingField?.get(entry) as? NotificationListenerService.Ranking
        return ranking?.rank ?: -1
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
