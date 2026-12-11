package com.vdfk.unihook.hook.core;

import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;

/** Commit installation state only after success; roll back a partially installed group. */
public final class HookInstaller {
    public record Spec(String id, Executable executable, int priority, Hooker hooker) {}
    private record Key(String id, Executable executable) {}
    private final XposedInterface module;
    private final Map<Key, HookHandle> handles = new HashMap<>();
    public HookInstaller(XposedInterface module) { this.module = module; }

    public synchronized HookHandle install(String id, Executable executable, int priority, Hooker hooker) {
        Key key = new Key(id, executable);
        HookHandle existing = handles.get(key);
        if (existing != null) return existing;
        executable.setAccessible(true);
        HookHandle handle = module.hook(executable).setId(id).setPriority(priority)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(hooker);
        handles.put(key, handle);
        return handle;
    }

    public synchronized void installGroup(List<Spec> specs) {
        List<Key> added = new ArrayList<>();
        try {
            for (Spec spec : specs) {
                Key key = new Key(spec.id(), spec.executable());
                boolean exists = handles.containsKey(key);
                install(spec.id(), spec.executable(), spec.priority(), spec.hooker());
                if (!exists) added.add(key);
            }
        } catch (Throwable error) {
            for (Key key : added) {
                try { handles.get(key).unhook(); } catch (Throwable rollback) { error.addSuppressed(rollback); }
                handles.remove(key);
            }
            throw error;
        }
    }

    public synchronized void remove(String id, Executable executable) {
        Key key = new Key(id, executable);
        HookHandle handle = handles.get(key);
        if (handle != null) { handle.unhook(); handles.remove(key); }
    }
}
