package com.vdfk.unihook.hook.systemui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusNotificationClearPolicyTest {

    @Test
    fun updatableFocusNotificationBecomesClearable() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = false,
            flags = 0,
        )
        assertTrue(FocusNotificationClearPolicy.isSbnClearable(snapshot))
        assertTrue(FocusNotificationClearPolicy.isEntryClearable(snapshot, emptyList()))
    }

    @Test
    fun ongoingAndNoClearFocusNotificationBecomesClearableWhenDismissible() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = false,
            flags = FocusNotificationClearPolicy.FLAG_ONGOING_EVENT or FocusNotificationClearPolicy.FLAG_NO_CLEAR,
        )
        assertTrue(FocusNotificationClearPolicy.isSbnClearable(snapshot))
    }

    @Test
    fun nonDismissibleFocusNotificationRemainsNonClearable() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = false,
            flags = FocusNotificationClearPolicy.FLAG_ONGOING_EVENT or FocusNotificationClearPolicy.FLAG_NO_DISMISS,
        )
        assertFalse(FocusNotificationClearPolicy.isSbnClearable(snapshot))
    }

    @Test
    fun bubbleFocusNotificationRemainsNonClearable() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = false,
            flags = FocusNotificationClearPolicy.FLAG_BUBBLE,
        )
        assertFalse(FocusNotificationClearPolicy.isSbnClearable(snapshot))
    }

    @Test
    fun mediaFocusNotificationRemainsNonClearable() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = true,
            flags = FocusNotificationClearPolicy.FLAG_ONGOING_EVENT,
        )
        assertFalse(FocusNotificationClearPolicy.isSbnClearable(snapshot))
    }

    @Test
    fun regularOngoingNotificationIsUntouched() {
        val snapshot = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = false,
            isMediaNotification = false,
            flags = FocusNotificationClearPolicy.FLAG_ONGOING_EVENT,
        )
        assertFalse(FocusNotificationClearPolicy.isSbnClearable(snapshot))
    }

    @Test
    fun groupEntryRequiresAllChildrenToBeClearable() {
        val clearableSummary = FocusNotificationSnapshot(
            originalSbnClearable = true,
            isFocusNotification = false,
            isMediaNotification = false,
            flags = 0,
        )
        val focusChild = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = true,
            isMediaNotification = false,
            flags = 0,
        )
        val regularOngoingChild = FocusNotificationSnapshot(
            originalSbnClearable = false,
            isFocusNotification = false,
            isMediaNotification = false,
            flags = FocusNotificationClearPolicy.FLAG_ONGOING_EVENT,
        )
        assertTrue(FocusNotificationClearPolicy.isEntryClearable(clearableSummary, listOf(focusChild)))
        assertFalse(
            FocusNotificationClearPolicy.isEntryClearable(
                clearableSummary,
                listOf(focusChild, regularOngoingChild),
            ),
        )
    }

    @Test
    fun tracksOnlyServerSkippedFocusNotificationsForIndividualClear() {
        val skippedFocus = candidate(
            key = "0|com.sankuai.meituan|101|null|10300",
            originalClearable = false,
            isFocus = true,
            entryUserId = 0,
        )
        val autoCancelFocus = candidate(
            key = "0|com.sankuai.meituan|102|null|10300",
            originalClearable = true,
            isFocus = true,
            entryUserId = 0,
            flags = FocusNotificationClearPolicy.FLAG_AUTO_CANCEL,
        )
        val canceledFocus = skippedFocus.copy(isCanceled = true)
        val alreadyDismissedFocus = skippedFocus.copy(isAlreadyDismissed = true)

        assertTrue(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, skippedFocus))
        assertFalse(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, autoCancelFocus))
        assertFalse(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, canceledFocus))
        assertFalse(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, alreadyDismissedFocus))
    }

    @Test
    fun respectsDismissInterceptorsForDirectUserEntriesAfterDismissAll() {
        val focus = candidate(
            key = "0|com.didi.psnger|1|null|10301",
            originalClearable = false,
            isFocus = true,
            entryUserId = 0,
        )
        assertTrue(
            FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = 0,
                candidate = focus,
                isDismissedAfter = true,
                isCanceledAfter = false,
                hasDismissInterceptors = false,
            ),
        )
        assertFalse(
            FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = 0,
                candidate = focus,
                isDismissedAfter = false,
                isCanceledAfter = false,
                hasDismissInterceptors = true,
            ),
        )
        assertFalse(
            FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = 0,
                candidate = focus,
                isDismissedAfter = true,
                isCanceledAfter = true,
                hasDismissInterceptors = false,
            ),
        )
    }

    @Test
    fun supportsDualAppAndWorkProfileFocusEntriesWithAttachedRow() {
        val dualAppVisible = candidate(
            key = "999|com.sankuai.meituan|1|null|99910300",
            originalClearable = false,
            isFocus = true,
            entryUserId = 999,
            hasAttachedRow = true,
        )
        val otherUserHidden = candidate(
            key = "10|com.sankuai.meituan|1|null|1010300",
            originalClearable = false,
            isFocus = true,
            entryUserId = 10,
            hasAttachedRow = false,
        )

        assertTrue(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, dualAppVisible))
        assertFalse(FocusNotificationClearPolicy.shouldTrackForIndividualClear(0, otherUserHidden))
        assertTrue(
            FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = 0,
                candidate = dualAppVisible,
                isDismissedAfter = false,
                isCanceledAfter = false,
                hasDismissInterceptors = false,
            ),
        )
        assertFalse(
            FocusNotificationClearPolicy.shouldDispatchIndividualClearAfterDismissAll(
                requestUserId = 0,
                candidate = dualAppVisible,
                isDismissedAfter = false,
                isCanceledAfter = false,
                hasDismissInterceptors = true,
            ),
        )
    }

    @Test
    fun resolvesClearPackageNameMatchingSystemUiConvention() {
        assertEquals(
            "com.sankuai.meituan",
            FocusNotificationClearPolicy.resolveClearPackageName(
                key = "0|com.sankuai.meituan|1|null|10300",
                packageName = "com.sankuai.meituan",
                opPackageName = "com.xiaomi.xmsf",
            ),
        )
        assertEquals(
            "com.xiaomi.xmsf",
            FocusNotificationClearPolicy.resolveClearPackageName(
                key = "0|com.xiaomi.xmsf|1|null|1000",
                packageName = "com.sankuai.meituan",
                opPackageName = "com.xiaomi.xmsf",
            ),
        )
        assertEquals(
            "com.example.app",
            FocusNotificationClearPolicy.resolveClearPackageName(
                key = null,
                packageName = "com.example.app",
                opPackageName = null,
            ),
        )
        assertNull(
            FocusNotificationClearPolicy.resolveClearPackageName(
                key = "",
                packageName = "",
                opPackageName = "",
            ),
        )
    }

    private fun candidate(
        key: String,
        originalClearable: Boolean,
        isFocus: Boolean,
        entryUserId: Int,
        flags: Int = 0,
        isMedia: Boolean = false,
        hasAttachedRow: Boolean = true,
    ) = FocusDismissAllCandidate(
        key = key,
        packageName = "com.example.focus",
        opPackageName = "com.example.focus",
        entryUserId = entryUserId,
        snapshot = FocusNotificationSnapshot(
            originalSbnClearable = originalClearable,
            isFocusNotification = isFocus,
            isMediaNotification = isMedia,
            flags = flags,
        ),
        isCanceled = false,
        isAlreadyDismissed = false,
        hasAttachedRow = hasAttachedRow,
    )
}
