package com.vdfk.unihook.hook.core;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class HookInstallerTest {
    static void first() {}
    static void second() {}
    private static class Framework {
        int installations;
        int removals;
        int failAt = -1;
        final XposedInterface module = (XposedInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{XposedInterface.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("hook")) throw new UnsupportedOperationException(method.getName());
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{XposedInterface.HookBuilder.class},
                            (builder, call, parameters) -> {
                                if (!call.getName().equals("intercept")) return builder;
                                installations++;
                                if (installations == failAt) throw new IllegalStateException("simulated hook failure");
                                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{XposedInterface.HookHandle.class},
                                        (handle, operation, values) -> {
                                            if (operation.getName().equals("unhook")) { removals++; return null; }
                                            throw new UnsupportedOperationException(operation.getName());
                                        });
                            });
                });
    }
    private HookInstaller.Spec spec(String method) throws Exception {
        return new HookInstaller.Spec(method, getClass().getDeclaredMethod(method), 0, chain -> chain.proceed());
    }
    @Test public void repeatedInstallUsesExistingHandle() throws Exception {
        Framework framework = new Framework();
        HookInstaller installer = new HookInstaller(framework.module);
        Method method = getClass().getDeclaredMethod("first");
        assertSame(installer.install("same", method, 0, chain -> null), installer.install("same", method, 0, chain -> null));
        assertEquals(1, framework.installations);
    }
    @Test public void partialFailureRollsBackAndAllowsRetry() throws Exception {
        Framework framework = new Framework();
        HookInstaller installer = new HookInstaller(framework.module);
        List<HookInstaller.Spec> group = List.of(spec("first"), spec("second"));
        framework.failAt = 2;
        assertThrows(IllegalStateException.class, () -> installer.installGroup(group));
        assertEquals(1, framework.removals);
        installer.installGroup(group);
        assertEquals(4, framework.installations);
    }
    @Test public void rollbackPreservesPreviouslyInstalledHook() throws Exception {
        Framework framework = new Framework();
        HookInstaller installer = new HookInstaller(framework.module);
        installer.installGroup(List.of(spec("first")));
        framework.failAt = 2;
        assertThrows(IllegalStateException.class, () -> installer.installGroup(List.of(spec("first"), spec("second"))));
        assertEquals(0, framework.removals);
        installer.installGroup(List.of(spec("first")));
        assertEquals(2, framework.installations);
    }
}
