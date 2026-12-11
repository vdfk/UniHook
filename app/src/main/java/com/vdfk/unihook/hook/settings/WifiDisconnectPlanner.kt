package com.vdfk.unihook.hook.settings

internal data class WifiDisconnectContext(
    val isConnectedOrConnecting: Boolean,
    val isSlaveWifi: Boolean,
    val networkId: Int,
    val primaryConnectedNetworkId: Int,
    val canEntryDisconnect: Boolean,
)

internal data class WifiDisconnectPlan(
    val shouldAct: Boolean,
    val disableNetworkId: Int? = null,
    val disconnectSlave: Boolean = false,
    val useWifiEntryDisconnect: Boolean = false,
    val useWifiManagerDisconnect: Boolean = false,
)

internal object WifiDisconnectPlanner {
    fun resolveNetworkId(vararg candidates: Int?): Int =
        candidates.firstOrNull { it != null && it >= 0 } ?: -1

    fun plan(context: WifiDisconnectContext): WifiDisconnectPlan {
        if (!context.isConnectedOrConnecting) {
            return WifiDisconnectPlan(shouldAct = false)
        }
        if (context.isSlaveWifi) {
            val disableId = context.networkId.takeIf {
                it >= 0 && it != context.primaryConnectedNetworkId
            }
            return WifiDisconnectPlan(
                shouldAct = true,
                disableNetworkId = disableId,
                disconnectSlave = true,
            )
        }
        val disableId = context.networkId.takeIf { it >= 0 }
        return WifiDisconnectPlan(
            shouldAct = true,
            disableNetworkId = disableId,
            useWifiEntryDisconnect = context.canEntryDisconnect,
            useWifiManagerDisconnect = !context.canEntryDisconnect,
        )
    }

    fun insertionIndexBeforeDelete(keys: List<String?>, deleteKey: String): Int {
        val deleteIndex = keys.indexOfFirst { it == deleteKey }
        return if (deleteIndex >= 0) deleteIndex else keys.size
    }
}
