package com.vdfk.unihook.hook.systemui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiWifiDisconnectPlannerTest {
    @Test fun disconnectedEntryIsNotIntercepted() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_DISCONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = 8,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 8,
            ),
        )
        assertFalse(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.NONE, plan.primaryAction)
        assertFalse(plan.disconnectSlave)
    }

    @Test fun connectedSavedStandardWifiUsesOptionA() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = 14,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 14,
                ssid = "Home5G",
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertEquals(14, plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT, plan.primaryAction)
        assertFalse(plan.disconnectSlave)
    }

    @Test fun connectingSavedStandardWifiInterruptsConnection() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTING,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = 21,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = -1,
                ssid = "OfficeWifi",
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertEquals(21, plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT, plan.primaryAction)
        assertFalse(plan.disconnectSlave)
    }

    @Test fun sameSsidDualBandDisconnectsBothPrimaryAndSlave() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = true,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = 14,
                slaveNetworkId = 14,
                primaryConnectedNetworkId = 14,
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertEquals(14, plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT, plan.primaryAction)
        assertTrue(plan.disconnectSlave)
    }

    @Test fun slaveOnlySavedWifiDisablesOwnNetworkWithoutTouchingPrimary() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_DISCONNECTED,
                isSlaveConnected = true,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = -1,
                slaveNetworkId = 30,
                primaryConnectedNetworkId = 14,
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertEquals(30, plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.NONE, plan.primaryAction)
        assertTrue(plan.disconnectSlave)
    }

    @Test fun slaveOnlySharingPrimaryNetworkIdDoesNotDisablePrimary() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_DISCONNECTED,
                isSlaveConnected = true,
                entryKind = WifiEntryKind.SAVED_STANDARD,
                networkId = -1,
                slaveNetworkId = 14,
                primaryConnectedNetworkId = 14,
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.NONE, plan.primaryAction)
        assertTrue(plan.disconnectSlave)
    }

    @Test fun passpointEntryDisablesEphemeralByFqdnWithoutDisableNetwork() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.PASSPOINT,
                networkId = 99,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 99,
                passpointFqdn = "passpoint.example.com",
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.DISABLE_EPHEMERAL_AND_DISCONNECT, plan.primaryAction)
        assertEquals("passpoint.example.com", plan.ephemeralKey)
    }

    @Test fun hotspotNetworkEntryUsesSharedConnectivityDisconnect() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.HOTSPOT_NETWORK,
                networkId = 55,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 55,
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.HOTSPOT_NETWORK_DISCONNECT, plan.primaryAction)
    }

    @Test fun mergedCarrierEntryStopsRestrictingAutoJoinOnly() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.MERGED_CARRIER,
                networkId = 77,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 77,
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.MERGED_CARRIER_STOP_RESTRICT, plan.primaryAction)
    }

    @Test fun ephemeralOrSuggestionStandardEntryQuotesSsidAndSkipsDisableNetwork() {
        val plan = SystemUiWifiDisconnectPlanner.plan(
            SystemUiWifiDisconnectContext(
                connectedState = SystemUiWifiDisconnectPlanner.CONNECTED_STATE_CONNECTED,
                isSlaveConnected = false,
                entryKind = WifiEntryKind.EPHEMERAL_OR_SUGGESTION_STANDARD,
                networkId = 42,
                slaveNetworkId = -1,
                primaryConnectedNetworkId = 42,
                ssid = "CafeGuest",
            ),
        )
        assertTrue(plan.shouldIntercept)
        assertNull(plan.disableNetworkId)
        assertEquals(PrimaryDisconnectAction.DISABLE_EPHEMERAL_AND_DISCONNECT, plan.primaryAction)
        assertEquals("\"CafeGuest\"", plan.ephemeralKey)
    }

    @Test fun classifyEntryDistinguishesSubclassesAndSavedFlags() {
        assertEquals(
            WifiEntryKind.SAVED_STANDARD,
            SystemUiWifiDisconnectPlanner.classifyEntry("com.android.wifitrackerlib.StandardWifiEntry", isSaved = true, isSuggestion = false),
        )
        assertEquals(
            WifiEntryKind.EPHEMERAL_OR_SUGGESTION_STANDARD,
            SystemUiWifiDisconnectPlanner.classifyEntry("com.android.wifitrackerlib.StandardWifiEntry", isSaved = true, isSuggestion = true),
        )
        assertEquals(
            WifiEntryKind.PASSPOINT,
            SystemUiWifiDisconnectPlanner.classifyEntry("com.android.wifitrackerlib.PasspointWifiEntry", isSaved = true, isSuggestion = false),
        )
        assertEquals(
            WifiEntryKind.HOTSPOT_NETWORK,
            SystemUiWifiDisconnectPlanner.classifyEntry("com.android.wifitrackerlib.HotspotNetworkEntry", isSaved = false, isSuggestion = false),
        )
        assertEquals(
            WifiEntryKind.MERGED_CARRIER,
            SystemUiWifiDisconnectPlanner.classifyEntry("com.android.wifitrackerlib.MergedCarrierEntry", isSaved = false, isSuggestion = false),
        )
    }

    @Test fun debounceGateBlocksRapidDuplicateClicksOnSameEntryOnly() {
        val gate = DisconnectDebounceGate(windowMs = 500L)
        assertTrue(gate.shouldAllow("entry-a", 1000L))
        assertFalse(gate.shouldAllow("entry-a", 1200L))
        assertTrue(gate.shouldAllow("entry-b", 1250L))
        assertTrue(gate.shouldAllow("entry-a", 1500L))
    }
}
