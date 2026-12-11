package com.vdfk.unihook.hook.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDisconnectPlannerTest {
    @Test fun disconnectedNetworkDoesNothing() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = false,
                isSlaveWifi = false,
                networkId = 5,
                primaryConnectedNetworkId = 5,
                canEntryDisconnect = true,
            ),
        )
        assertFalse(plan.shouldAct)
        assertNull(plan.disableNetworkId)
        assertFalse(plan.disconnectSlave)
        assertFalse(plan.useWifiEntryDisconnect)
        assertFalse(plan.useWifiManagerDisconnect)
    }

    @Test fun connectedPrimarySavedWifiDisablesAndDisconnectsViaEntry() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = true,
                isSlaveWifi = false,
                networkId = 12,
                primaryConnectedNetworkId = 12,
                canEntryDisconnect = true,
            ),
        )
        assertTrue(plan.shouldAct)
        assertEquals(12, plan.disableNetworkId)
        assertFalse(plan.disconnectSlave)
        assertTrue(plan.useWifiEntryDisconnect)
        assertFalse(plan.useWifiManagerDisconnect)
    }

    @Test fun connectingPrimarySavedWifiFallsBackToWifiManagerDisconnect() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = true,
                isSlaveWifi = false,
                networkId = 12,
                primaryConnectedNetworkId = -1,
                canEntryDisconnect = false,
            ),
        )
        assertTrue(plan.shouldAct)
        assertEquals(12, plan.disableNetworkId)
        assertFalse(plan.useWifiEntryDisconnect)
        assertTrue(plan.useWifiManagerDisconnect)
    }

    @Test fun passpointOrEphemeralWifiWithoutNetworkIdSkipsDisableNetwork() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = true,
                isSlaveWifi = false,
                networkId = -1,
                primaryConnectedNetworkId = -1,
                canEntryDisconnect = true,
            ),
        )
        assertTrue(plan.shouldAct)
        assertNull(plan.disableNetworkId)
        assertTrue(plan.useWifiEntryDisconnect)
    }

    @Test fun slaveWifiDisablesOwnNetworkAndDisconnectsSlaveOnly() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = true,
                isSlaveWifi = true,
                networkId = 20,
                primaryConnectedNetworkId = 10,
                canEntryDisconnect = true,
            ),
        )
        assertTrue(plan.shouldAct)
        assertEquals(20, plan.disableNetworkId)
        assertTrue(plan.disconnectSlave)
        assertFalse(plan.useWifiEntryDisconnect)
        assertFalse(plan.useWifiManagerDisconnect)
    }

    @Test fun slaveWifiSharingPrimaryNetworkIdDoesNotDisablePrimaryNetwork() {
        val plan = WifiDisconnectPlanner.plan(
            WifiDisconnectContext(
                isConnectedOrConnecting = true,
                isSlaveWifi = true,
                networkId = 10,
                primaryConnectedNetworkId = 10,
                canEntryDisconnect = true,
            ),
        )
        assertTrue(plan.shouldAct)
        assertNull(plan.disableNetworkId)
        assertTrue(plan.disconnectSlave)
    }

    @Test fun resolveNetworkIdPicksFirstValidNonNegativeCandidate() {
        assertEquals(7, WifiDisconnectPlanner.resolveNetworkId(null, -1, 7, 9))
        assertEquals(0, WifiDisconnectPlanner.resolveNetworkId(-1, 0, 5))
        assertEquals(-1, WifiDisconnectPlanner.resolveNetworkId(null, -1, -2))
    }

    @Test fun insertionIndexPlacesDisconnectDirectlyAboveDeleteOrAtEnd() {
        assertEquals(
            2,
            WifiDisconnectPlanner.insertionIndexBeforeDelete(
                listOf("wifi_detail_advanced_options", "wifi_detail_modify", "wifi_detail_delete"),
                "wifi_detail_delete",
            ),
        )
        assertEquals(
            2,
            WifiDisconnectPlanner.insertionIndexBeforeDelete(
                listOf("wifi_detail_advanced_options", "wifi_detail_modify"),
                "wifi_detail_delete",
            ),
        )
    }
}
