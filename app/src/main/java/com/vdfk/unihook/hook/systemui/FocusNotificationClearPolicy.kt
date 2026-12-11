package com.vdfk.unihook.hook.systemui

internal data class FocusNotificationSnapshot(
    val originalSbnClearable: Boolean,
    val isFocusNotification: Boolean,
    val isMediaNotification: Boolean,
    val flags: Int,
)

internal data class FocusDismissAllCandidate(
    val key: String,
    val packageName: String?,
    val opPackageName: String?,
    val entryUserId: Int,
    val snapshot: FocusNotificationSnapshot,
    val isCanceled: Boolean,
    val isAlreadyDismissed: Boolean,
    val hasAttachedRow: Boolean,
)

internal object FocusNotificationClearPolicy {
    const val FLAG_ONGOING_EVENT = 0x00000002
    const val FLAG_AUTO_CANCEL = 0x00000010
    const val FLAG_NO_CLEAR = 0x00000020
    const val FLAG_BUBBLE = 0x00001000
    const val FLAG_NO_DISMISS = 0x00002000

    const val USER_ALL = -1
    const val DISMISSAL_SHADE = 3
    const val DISMISSAL_SENTIMENT_NEUTRAL = 1

    fun isSbnClearable(snapshot: FocusNotificationSnapshot): Boolean {
        if (snapshot.originalSbnClearable) return true
        return isEligibleFocusNotification(snapshot)
    }

    fun isEntryClearable(
        self: FocusNotificationSnapshot,
        attachedChildren: List<FocusNotificationSnapshot>,
    ): Boolean = isSbnClearable(self) && attachedChildren.all(::isSbnClearable)

    fun isEligibleFocusNotification(snapshot: FocusNotificationSnapshot): Boolean {
        if (!snapshot.isFocusNotification) return false
        if (snapshot.isMediaNotification) return false
        if ((snapshot.flags and FLAG_NO_DISMISS) != 0) return false
        if ((snapshot.flags and FLAG_BUBBLE) != 0) return false
        return true
    }

    fun matchesDirectUser(requestUserId: Int, entryUserId: Int): Boolean =
        requestUserId == USER_ALL || entryUserId == USER_ALL || entryUserId == requestUserId

    fun shouldTrackForIndividualClear(
        requestUserId: Int,
        candidate: FocusDismissAllCandidate,
    ): Boolean {
        if (candidate.key.isEmpty()) return false
        if (candidate.isCanceled || candidate.isAlreadyDismissed) return false
        if (candidate.snapshot.originalSbnClearable) return false
        if (!isEligibleFocusNotification(candidate.snapshot)) return false
        return matchesDirectUser(requestUserId, candidate.entryUserId) || candidate.hasAttachedRow
    }

    fun shouldDispatchIndividualClearAfterDismissAll(
        requestUserId: Int,
        candidate: FocusDismissAllCandidate,
        isDismissedAfter: Boolean,
        isCanceledAfter: Boolean,
        hasDismissInterceptors: Boolean,
    ): Boolean {
        if (isCanceledAfter) return false
        return if (matchesDirectUser(requestUserId, candidate.entryUserId)) {
            isDismissedAfter
        } else {
            !hasDismissInterceptors && candidate.hasAttachedRow
        }
    }

    fun resolveClearPackageName(
        key: String?,
        packageName: String?,
        opPackageName: String?,
    ): String? {
        if (!key.isNullOrEmpty() && !packageName.isNullOrEmpty() && key.contains(packageName)) {
            return packageName
        }
        if (!opPackageName.isNullOrEmpty()) return opPackageName
        return packageName?.takeIf { it.isNotEmpty() }
    }
}
