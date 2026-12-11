package com.vdfk.unihook.hook.core;

import android.app.Activity;
import android.os.Bundle;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import io.github.libxposed.api.XposedInterface;

/** One temporary framework hook for all deferred split-classloader targets in this process. */
public final class ActivityLoadObserver {
    public interface Target { boolean install(Activity activity) throws Throwable; }
    private record Entry(String className, Target target) {}
    private final HookInstaller installer;
    private final HookLogger logger;
    private final String packageName;
    private final Map<String, Entry> pending = new LinkedHashMap<>();
    private Method onCreate;
    public ActivityLoadObserver(HookInstaller installer, HookLogger logger, String packageName) {
        this.installer = installer; this.logger = logger; this.packageName = packageName;
    }
    public synchronized void observe(String id, String className, Target target) throws NoSuchMethodException {
        pending.put(id, new Entry(className, target));
        if (onCreate != null) return;
        Method method = Activity.class.getDeclaredMethod("onCreate", Bundle.class);
        installer.install("activity-load", method, XposedInterface.PRIORITY_LOWEST, chain -> {
            Object result = chain.proceed();
            if (chain.getThisObject() instanceof Activity activity) onCreated(activity);
            return result;
        });
        onCreate = method;
    }
    private synchronized void onCreated(Activity activity) {
        if (!packageName.equals(activity.getPackageName())) return;
        String name = activity.getClass().getName();
        for (Map.Entry<String, Entry> item : new LinkedHashMap<>(pending).entrySet()) {
            if (!name.equals(item.getValue().className())) continue;
            try {
                if (item.getValue().target().install(activity)) pending.remove(item.getKey());
            } catch (Throwable error) { logger.error("Deferred target " + item.getKey(), error); }
        }
        if (pending.isEmpty() && onCreate != null) {
            installer.remove("activity-load", onCreate);
            onCreate = null;
        }
    }
}
