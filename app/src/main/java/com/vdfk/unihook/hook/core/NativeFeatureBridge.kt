package com.vdfk.unihook.hook.core

import android.net.LocalServerSocket
import android.os.Process

/**
 * Reusable Java-to-native bridge for standard Android apps using libunihook_native.so.
 *
 * Arms a process-local abstract Unix domain socket per feature key (authenticated via
 * SO_PEERCRED on the native side) and loads libunihook_native.so once so LSPosed delivers
 * NativeAPIEntries to native_init.
 */
internal object NativeFeatureBridge {
    private const val SIGNAL_SOCKET_PREFIX = "com.vdfk.unihook.native."
    private const val NATIVE_LIBRARY = "unihook_native"

    private val armedSockets = HashMap<String, LocalServerSocket>()
    private var nativeLoaded = false

    fun signalSocketName(featureKey: String, pid: Int): String {
        require(featureKey.isNotBlank() && featureKey.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
            "Invalid featureKey: $featureKey"
        }
        require(pid > 0) { "Invalid pid: $pid" }
        return "$SIGNAL_SOCKET_PREFIX$featureKey.$pid"
    }

    @Synchronized
    fun armAndLoad(featureKey: String, logger: HookLogger) {
        if (featureKey !in armedSockets) {
            val name = signalSocketName(featureKey, Process.myPid())
            armedSockets[featureKey] = LocalServerSocket(name)
            logger.info("Armed native feature signal (@$name)")
        }
        if (!nativeLoaded) {
            System.loadLibrary(NATIVE_LIBRARY)
            nativeLoaded = true
            logger.info("Loaded lib$NATIVE_LIBRARY.so")
        }
    }
}
