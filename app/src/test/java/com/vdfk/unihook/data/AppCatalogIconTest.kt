package com.vdfk.unihook.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppCatalogIconTest {
    @Test fun alreadyShapedIconsWithTransparentCornersAreNotDoubleClipped() {
        assertFalse(AppCatalog.shouldClipOpaqueSquareIcon(intArrayOf(0, 0, 0, 0)))
        assertFalse(AppCatalog.shouldClipOpaqueSquareIcon(intArrayOf(0, 255, 255, 255)))
        assertFalse(AppCatalog.shouldClipOpaqueSquareIcon(intArrayOf(128, 128, 128, 128)))
    }

    @Test fun legacyOpaqueSquareIconsReceiveFallbackRoundedClip() {
        assertTrue(AppCatalog.shouldClipOpaqueSquareIcon(intArrayOf(255, 255, 255, 255)))
        assertTrue(AppCatalog.shouldClipOpaqueSquareIcon(intArrayOf(252, 255, 250, 255)))
    }
}
