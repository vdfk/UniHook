package com.vdfk.unihook.hook.systemui

internal enum class WifiEntryKind {
    SAVED_STANDARD,
    EPHEMERAL_OR_SUGGESTION_STANDARD,
    PASSPOINT,
    HOTSPOT_NETWORK,
    MERGED_CARRIER,
    OTHER,
}

internal enum class PrimaryDisconnectAction {
    NONE,
    WIFI_MANAGER_DISCONNECT,
    DISABLE_EPHEMERAL_AND_DISCONNECT,
    HOTSPOT_NETWORK_DISCONNECT,
    MERGED_CARRIER_STOP_RESTRICT,
}

internal data class SystemUiWifiDisconnectContext(
    val connectedState: Int,
    val isSlaveConnected: Boolean,
    val entryKind: WifiEntryKind,
    val networkId: Int,
    val slaveNetworkId: Int,
    val primaryConnectedNetworkId: Int,
    val ssid: String? = null,
    val passpointFqdn: String? = null,
)

internal data class SystemUiWifiDisconnectPlan(
    val shouldIntercept: Boolean,
    val disableNetworkId: Int? = null,
    val primaryAction: PrimaryDisconnectAction = PrimaryDisconnectAction.NONE,
    val ephemeralKey: String? = null,
    val disconnectSlave: Boolean = false,
)

internal object SystemUiWifiDisconnectPlanner {
    const val CONNECTED_STATE_DISCONNECTED = 0
    const val CONNECTED_STATE_CONNECTING = 1
    const val CONNECTED_STATE_CONNECTED = 2
    const val DEFAULT_DEBOUNCE_WINDOW_MS = 500L

    fun resolveNetworkId(vararg candidates: Int?): Int =
        candidates.firstOrNull { it != null && it >= 0 } ?: -1

    fun classifyEntry(
        className: String,
        isSaved: Boolean,
        isSuggestion: Boolean,
    ): WifiEntryKind = when (className) {
        "com.android.wifitrackerlib.HotspotNetworkEntry" -> WifiEntryKind.HOTSPOT_NETWORK
        "com.android.wifitrackerlib.MergedCarrierEntry" -> WifiEntryKind.MERGED_CARRIER
        "com.android.wifitrackerlib.PasspointWifiEntry" -> WifiEntryKind.PASSPOINT
        "com.android.wifitrackerlib.StandardWifiEntry" -> {
            if (isSaved && !isSuggestion) {
                WifiEntryKind.SAVED_STANDARD
            } else {
                WifiEntryKind.EPHEMERAL_OR_SUGGESTION_STANDARD
            }
        }
        else -> WifiEntryKind.OTHER
    }

    fun plan(context: SystemUiWifiDisconnectContext): SystemUiWifiDisconnectPlan {
        val isPrimaryActive = context.connectedState == CONNECTED_STATE_CONNECTED ||
            context.connectedState == CONNECTED_STATE_CONNECTING
        if (!isPrimaryActive && !context.isSlaveConnected) {
            return SystemUiWifiDisconnectPlan(shouldIntercept = false)
        }

        if (!isPrimaryActive) {
            val disableSlaveId = if (context.entryKind == WifiEntryKind.SAVED_STANDARD) {
                context.slaveNetworkId.takeIf {
                    it >= 0 && it != context.primaryConnectedNetworkId
                }
            } else {
                null
            }
            return SystemUiWifiDisconnectPlan(
                shouldIntercept = true,
                disableNetworkId = disableSlaveId,
                primaryAction = PrimaryDisconnectAction.NONE,
                disconnectSlave = true,
            )
        }

        return when (context.entryKind) {
            WifiEntryKind.HOTSPOT_NETWORK -> SystemUiWifiDisconnectPlan(
                shouldIntercept = true,
                primaryAction = PrimaryDisconnectAction.HOTSPOT_NETWORK_DISCONNECT,
                disconnectSlave = context.isSlaveConnected,
            )
            WifiEntryKind.MERGED_CARRIER -> SystemUiWifiDisconnectPlan(
                shouldIntercept = true,
                primaryAction = PrimaryDisconnectAction.MERGED_CARRIER_STOP_RESTRICT,
                disconnectSlave = context.isSlaveConnected,
            )
            WifiEntryKind.PASSPOINT -> {
                val fqdn = context.passpointFqdn?.takeIf { it.isNotEmpty() }
                SystemUiWifiDisconnectPlan(
                    shouldIntercept = true,
                    primaryAction = if (fqdn != null) {
                        PrimaryDisconnectAction.DISABLE_EPHEMERAL_AND_DISCONNECT
                    } else {
                        PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT
                    },
                    ephemeralKey = fqdn,
                    disconnectSlave = context.isSlaveConnected,
                )
            }
            WifiEntryKind.SAVED_STANDARD -> SystemUiWifiDisconnectPlan(
                shouldIntercept = true,
                disableNetworkId = context.networkId.takeIf { it >= 0 },
                primaryAction = PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT,
                disconnectSlave = context.isSlaveConnected,
            )
            WifiEntryKind.EPHEMERAL_OR_SUGGESTION_STANDARD,
            WifiEntryKind.OTHER,
            -> {
                val quotedSsid = quoteSsid(context.ssid)
                SystemUiWifiDisconnectPlan(
                    shouldIntercept = true,
                    primaryAction = if (quotedSsid != null) {
                        PrimaryDisconnectAction.DISABLE_EPHEMERAL_AND_DISCONNECT
                    } else {
                        PrimaryDisconnectAction.WIFI_MANAGER_DISCONNECT
                    },
                    ephemeralKey = quotedSsid,
                    disconnectSlave = context.isSlaveConnected,
                )
            }
        }
    }

    fun quoteSsid(ssid: String?): String? {
        if (ssid.isNullOrEmpty()) return null
        return if (ssid.length >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid
        } else {
            "\"$ssid\""
        }
    }
}

internal class DisconnectDebounceGate(
    private val windowMs: Long = SystemUiWifiDisconnectPlanner.DEFAULT_DEBOUNCE_WINDOW_MS,
) {
    private var lastKey: String? = null
    private var lastTimestampMs: Long = Long.MIN_VALUE

    @Synchronized
    fun shouldAllow(key: String, nowMs: Long): Boolean {
        if (key == lastKey && lastTimestampMs != Long.MIN_VALUE && nowMs - lastTimestampMs in 0 until windowMs) {
            return false
        }
        lastKey = key
        lastTimestampMs = nowMs
        return true
    }
}
