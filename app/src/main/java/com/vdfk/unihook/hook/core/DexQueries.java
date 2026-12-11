package com.vdfk.unihook.hook.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.luckypray.dexkit.DexKitBridge;

public final class DexQueries {
    public interface Query<T> { List<T> find(DexKitBridge bridge) throws Exception; }
    public static final class AmbiguousTarget extends IllegalStateException {
        public AmbiguousTarget(int size) { super("Expected unique DexKit target, found " + size); }
    }
    private DexQueries() {}

    public static <T> T unique(ClassLoader loader, List<String> paths, Query<T> query, HookLogger logger) throws Exception {
        DexKitRuntime.ensureLoaded();
        try (DexKitBridge bridge = DexKitBridge.create(loader, true)) {
            List<T> matches = query.find(bridge);
            if (matches.size() > 1) throw new AmbiguousTarget(matches.size());
            if (matches.size() == 1) return matches.get(0);
        } catch (AmbiguousTarget error) { throw error; }
        catch (Exception error) { logger.error("ClassLoader scan unavailable; trying APKs", error); }
        LinkedHashSet<T> matches = new LinkedHashSet<>();
        List<Exception> failures = new ArrayList<>();
        for (String path : paths) try (DexKitBridge bridge = DexKitBridge.create(path)) {
            matches.addAll(query.find(bridge));
            if (matches.size() > 1) throw new AmbiguousTarget(matches.size());
        } catch (AmbiguousTarget error) { throw error; }
        catch (Exception error) { failures.add(error); logger.error("APK scan " + path, error); }
        if (matches.size() != 1) {
            IllegalStateException error = new IllegalStateException("DexKit target not found");
            failures.forEach(error::addSuppressed);
            throw error;
        }
        return matches.iterator().next();
    }
}
