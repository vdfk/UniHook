package com.vdfk.unihook.hook.core;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;

public final class HookLogger {
    private final XposedInterface module;
    private final String context;
    public HookLogger(XposedInterface module, String context) {
        this.module = module;
        this.context = context;
    }
    public void info(String message) { module.log(Log.INFO, "UniHook", context + ": " + message); }
    public void error(String message) { module.log(Log.ERROR, "UniHook", context + ": " + message); }
    public void error(String message, Throwable error) {
        module.log(Log.ERROR, "UniHook", context + ": " + message, error);
    }
}
