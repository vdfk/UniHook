package com.vdfk.unihook.data

import org.junit.Assert.assertEquals
import org.junit.Test

class UiPreferencesTest {
    @Test fun themeModeFallsBackToSystemForUnknownKeys() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey("unknown"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromKey("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromKey("dark"))
    }

    @Test fun colorSeedFallsBackToIndigoForUnknownKeys() {
        assertEquals(ColorSeed.INDIGO, ColorSeed.fromKey(null))
        assertEquals(ColorSeed.INDIGO, ColorSeed.fromKey("invalid"))
        assertEquals(ColorSeed.EMERALD, ColorSeed.fromKey("emerald"))
        assertEquals(ColorSeed.CORAL, ColorSeed.fromKey("coral"))
        assertEquals(ColorSeed.AMBER, ColorSeed.fromKey("amber"))
        assertEquals(ColorSeed.TEAL, ColorSeed.fromKey("teal"))
    }
}
