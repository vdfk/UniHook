package com.vdfk.unihook.hook.edge;

import android.content.Context;
import com.vdfk.unihook.hook.core.ApkCodePaths;
import com.vdfk.unihook.hook.core.DexQueries;
import com.vdfk.unihook.hook.core.HookLogger;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;

final class EdgeTargetLocator {
    private static final String EXTENSIONS_FLAG = "com.microsoft.edge.extensions.EdgeAndroidExtensionsFlag";
    private static final String MV2_DEPRECATE_FLAG = "msEdgeExtensionMv2Deprecate";

    record InstallTargets(Method loadPostponedComponents, Method installCrx, int nativeSelector) {}
    private record ResolvedNative(DexNativeBridgeResolver.Candidate candidate, Method method) {}

    private final HookLogger logger;
    EdgeTargetLocator(HookLogger logger) { this.logger = logger; }

    Method mv2BlockCheck(Context context, ClassLoader loader) {
        try {
            Method method = Class.forName(EXTENSIONS_FLAG, false, loader)
                    .getDeclaredMethod("shouldBlockMv2Installation");
            if (method.getReturnType() == boolean.class && Modifier.isStatic(method.getModifiers())) {
                method.setAccessible(true);
                return method;
            }
        } catch (ReflectiveOperationException ignored) {
            // Fall back to DexKit in case Edge obfuscates the flag class or method name.
        }
        if (context == null) return null;
        try {
            return DexQueries.unique(loader, scanPaths(context), bridge -> {
                List<Method> matches = new ArrayList<>();
                for (MethodData data : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                        .modifiers(Modifier.STATIC)
                        .returnType("boolean")
                        .paramCount(0)
                        .usingStrings(MV2_DEPRECATE_FLAG)))) {
                    Method method = data.getMethodInstance(loader);
                    method.setAccessible(true);
                    matches.add(method);
                }
                return matches;
            }, logger);
        } catch (DexQueries.AmbiguousTarget error) {
            logger.error("Ambiguous MV2 block check target", error);
            return null;
        } catch (Exception ignored) {
            // Older Edge builds do not have MV2 sideload blocking at all.
            return null;
        }
    }

    InstallTargets installTargets(Context context, ClassLoader loader) throws Exception {
        Method state = DexQueries.unique(loader, scanPaths(context), bridge -> {
            List<Method> matches = new ArrayList<>();
            for (MethodData data : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .declaredClass("com.microsoft.edge.extensions.GlobalExtensionStateController")
                    .returnType("void").paramTypes("boolean")
                    .usingStrings("Edge.PostponedExtensionComponents.ShouldLoad")))) {
                Method method = data.getMethodInstance(loader);
                method.setAccessible(true);
                matches.add(method);
            }
            return matches;
        }, logger);
        List<ResolvedNative> eligible = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        for (DexNativeBridgeResolver.Candidate candidate :
                DexNativeBridgeResolver.findCandidates(ApkCodePaths.collect(context.getApplicationInfo()))) {
            if (candidate.invokeCount < 10 || candidate.selectorCount() < 8) continue;
            try {
                Class<?> owner = Class.forName(candidate.className, false, loader);
                Method method = owner.getDeclaredMethod(candidate.methodName, int.class, Object.class);
                if (!Modifier.isStatic(method.getModifiers()) || !Modifier.isNative(method.getModifiers())) continue;
                method.setAccessible(true);
                eligible.add(new ResolvedNative(candidate, method));
            } catch (ReflectiveOperationException error) { rejected.add(candidate.describe() + ": " + error); }
        }
        if (eligible.size() != 1) throw new IllegalStateException(
                "Native dispatcher candidates=" + eligible.size() + ", rejected=" + rejected);
        ResolvedNative resolved = eligible.get(0);
        int selector = NativeCrxSelectorResolver.resolve(
                context.getApplicationInfo(),
                resolved.candidate().className,
                resolved.candidate().methodName);
        logger.info("Resolved Edge CRX targets: state=" + state
                + ", native=" + resolved.method()
                + ", selector=" + selector);
        return new InstallTargets(state, resolved.method(), selector);
    }

    private List<String> scanPaths(Context context) {
        List<String> paths = ApkCodePaths.collect(context.getApplicationInfo());
        paths.sort((left, right) -> Boolean.compare(!left.contains("split_chrome"), !right.contains("split_chrome")));
        return paths;
    }
}
