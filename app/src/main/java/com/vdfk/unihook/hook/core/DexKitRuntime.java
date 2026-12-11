package com.vdfk.unihook.hook.core;

public final class DexKitRuntime {
    private static volatile boolean loaded;
    private DexKitRuntime() {}
    public static synchronized void ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("dexkit");
            loaded = true;
        }
    }
}
