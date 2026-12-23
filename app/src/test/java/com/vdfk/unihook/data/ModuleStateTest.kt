package com.vdfk.unihook.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleStateTest {
    @Test fun defaultStateStartsAsCheckingAndDisconnected() {
        val state = ModuleState()
        assertEquals(ActivationState.CHECKING, state.activation)
        assertFalse(state.connected)
        assertFalse(state.catalogLoaded)
        assertTrue(state.safeMode.enabled)
        assertTrue(state.safeMode.trippedTargets.isEmpty())
    }

    @Test fun activationResolveHandlesCheckingActiveAndInactive() {
        assertEquals(
            ActivationState.CHECKING,
            ActivationState.resolve(hasService = false, initialCheckSettled = false),
        )
        assertEquals(
            ActivationState.ACTIVE,
            ActivationState.resolve(hasService = true, initialCheckSettled = false),
        )
        assertEquals(
            ActivationState.ACTIVE,
            ActivationState.resolve(hasService = true, initialCheckSettled = true),
        )
        assertEquals(
            ActivationState.INACTIVE,
            ActivationState.resolve(hasService = false, initialCheckSettled = true),
        )
    }

    @Test fun connectedMatchesActiveStateOnly() {
        assertFalse(ModuleState(activation = ActivationState.CHECKING).connected)
        assertTrue(ModuleState(activation = ActivationState.ACTIVE).connected)
        assertFalse(ModuleState(activation = ActivationState.INACTIVE).connected)
    }

    @Test fun scopedCountFallsBackToSupportedScopeBeforeCatalogLoads() {
        val loading = ModuleState(
            activation = ActivationState.ACTIVE,
            catalogLoaded = false,
            scope = setOf("com.microsoft.emmx", "com.x8bit.bitwarden", "com.example.unrelated"),
            groups = emptyList(),
        )
        assertEquals(2, loading.scopedCount)

        val loadedEmpty = loading.copy(catalogLoaded = true, groups = emptyList())
        assertEquals(0, loadedEmpty.scopedCount)
    }
}
