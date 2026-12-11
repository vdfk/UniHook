package com.vdfk.unihook.core

import org.junit.Assert.*
import org.junit.Test

class RestartSelectionTest {
    @Test fun singleDetailTargetRemainsCheckedWhenTapped() {
        val selection = RestartSelection.create(listOf("edge"), true)
        assertTrue(selection.locked)
        assertEquals(setOf("edge"), selection.selected)
        assertEquals(selection, selection.toggle("edge"))
    }
    @Test fun multipleDetailTargetsStartEmptyAndCanBeToggled() {
        val selection = RestartSelection.create(listOf("stable", "dev"), true)
        assertFalse(selection.locked)
        assertTrue(selection.selected.isEmpty())
        assertEquals(setOf("dev"), selection.toggle("dev").selected)
        assertTrue(selection.toggle("dev").toggle("dev").selected.isEmpty())
    }
    @Test fun mainPageAlwaysRequiresExplicitSelection() {
        val selection = RestartSelection.create(listOf("edge"), false)
        assertFalse(selection.locked)
        assertTrue(selection.selected.isEmpty())
        assertEquals(setOf("edge"), selection.toggle("edge").selected)
    }
    @Test fun foreignTargetCannotEnterSelection() {
        val selection = RestartSelection.create(listOf("edge"), false)
        assertEquals(selection, selection.toggle("other"))
    }
}
