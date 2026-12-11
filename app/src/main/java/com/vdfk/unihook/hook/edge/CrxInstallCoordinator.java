package com.vdfk.unihook.hook.edge;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.vdfk.unihook.hook.core.HookLogger;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;

/** Owns all mutable install state on the main thread, and keeps split loader caches isolated. */
final class CrxInstallCoordinator {
    private record Request(Context context, ClassLoader loader, String path) {}
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Request> queue = new ArrayDeque<>();
    private final EdgeTargetLocator locator;
    private final HookLogger logger;
    private EdgeTargetLocator.InstallTargets targets;
    private ClassLoader targetsLoader;
    private Field readyField;
    private ClassLoader readyLoader;
    private int attempts;
    private boolean scheduled;

    CrxInstallCoordinator(EdgeTargetLocator locator, HookLogger logger) { this.locator = locator; this.logger = logger; }
    void enqueue(Context context, ClassLoader loader, String path) {
        logger.info("Queued CRX install: " + path);
        handler.post(() -> {
            queue.add(new Request(context.getApplicationContext(), loader, path));
            schedule(0);
        });
    }
    private void schedule(long delay) {
        if (scheduled) return;
        scheduled = true;
        handler.postDelayed(() -> { scheduled = false; submit(); }, delay);
    }
    private void submit() {
        Request request = queue.peek();
        if (request == null) return;
        attempts++;
        if (!profileReady(request.loader())) {
            if (attempts < 12) {
                schedule(500);
                return;
            }
            logger.info("Profile still not marked ready after retries; submitting CRX install anyway");
        }
        try {
            if (targets == null || targetsLoader != request.loader()) {
                targets = locator.installTargets(request.context(), request.loader());
                targetsLoader = request.loader();
            }
            targets.loadPostponedComponents().invoke(null, true);
            targets.installCrx().invoke(null, targets.nativeSelector(), request.path());
            logger.info("CRX install submitted (selector=" + targets.nativeSelector() + "): " + request.path());
            finish();
        } catch (Throwable error) {
            logger.error("CRX install attempt " + attempts, error);
            if (attempts < 12) schedule(500); else finish();
        }
    }
    private void finish() {
        queue.remove(); attempts = 0;
        if (!queue.isEmpty()) schedule(0);
    }
    private boolean profileReady(ClassLoader loader) {
        try {
            if (readyField != null && readyLoader == loader) return readyField.getBoolean(null);
            Class<?> profileManager = Class.forName("org.chromium.chrome.browser.profiles.ProfileManager", false, loader);
            ArrayList<Field> candidates = new ArrayList<>();
            for (Field field : profileManager.getDeclaredFields()) {
                if (field.getType() == boolean.class && Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true); candidates.add(field);
                }
            }
            Field candidate = candidates.size() == 1 ? candidates.get(0) : null;
            if (candidate == null) for (Field field : candidates) if (field.getBoolean(null)) {
                if (candidate != null) throw new IllegalStateException("Ambiguous ProfileManager readiness");
                candidate = field;
            }
            if (candidate == null && !candidates.isEmpty()) return false;
            if (candidate == null) throw new IllegalStateException("ProfileManager readiness not found");
            readyField = candidate; readyLoader = loader;
            logger.info("Resolved ProfileManager readiness field: " + candidate);
            return candidate.getBoolean(null);
        } catch (Throwable error) {
            logger.error("Profile readiness lookup failed; preserving original install fallback", error);
            return true;
        }
    }
}
