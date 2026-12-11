package com.vdfk.unihook.hook.core;

/** Shared per target process, including a single deferred Activity observer for all features. */
public final class HookEnvironment {
    public final HookInstaller installer;
    public final HookLogger logger;
    public final String packageName;
    public final ClassLoader classLoader;
    public final ActivityLoadObserver activities;

    public HookEnvironment(HookInstaller installer, HookLogger logger, String packageName, ClassLoader classLoader) {
        this.installer = installer;
        this.logger = logger;
        this.packageName = packageName;
        this.classLoader = classLoader;
        this.activities = new ActivityLoadObserver(installer, logger, packageName);
    }
}
