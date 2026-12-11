package com.vdfk.unihook.hook.edge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import com.vdfk.unihook.hook.core.ActivityLoadObserver;
import com.vdfk.unihook.hook.core.DexKitRuntime;
import com.vdfk.unihook.hook.core.HookEnvironment;
import com.vdfk.unihook.hook.core.HookInstaller;
import com.vdfk.unihook.hook.core.HookLogger;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.List;

public final class EdgeCrxFeature {
    private static final String SETTINGS = "org.chromium.chrome.browser.edge_settings.EdgeSettingsActivity";
    private static final String CRX_ACTIVITY = "com.microsoft.edge.extensions.developer.ExtensionInstallByCrxActivity";
    private static final String ACTION_INSTALL_DEV =
            "com.microsoft.edge.extensions.ACTION_INSTALL_EXTENSION_FOR_DEV_MODE";
    private static final String EXTRA_CRX = "com.microsoft.edge.extensions.EXTENSION_CRX";
    private static final int MENU_ID = 0x45435258;
    private final HookInstaller installer;
    private final HookLogger logger;
    private final String packageName;
    private final EdgeTargetLocator locator;
    private final CrxInstallCoordinator coordinator;
    private final ActivityLoadObserver observer;

    public EdgeCrxFeature(HookEnvironment environment) {
        this.installer = environment.installer;
        this.logger = environment.logger;
        this.packageName = environment.packageName;
        locator = new EdgeTargetLocator(logger);
        coordinator = new CrxInstallCoordinator(locator, logger);
        observer = environment.activities;
    }

    public void install(ClassLoader loader) throws Exception {
        // Preload libdexkit.so eagerly while this module APK path is guaranteed to exist on disk.
        try {
            DexKitRuntime.ensureLoaded();
        } catch (Throwable error) {
            logger.error("DexKit startup preload failed; will retry on demand", error);
        }

        Method create = Activity.class.getDeclaredMethod("onCreateOptionsMenu", Menu.class);
        Method prepare = Activity.class.getDeclaredMethod("onPrepareOptionsMenu", Menu.class);
        Method startActivity = Activity.class.getDeclaredMethod(
                "startActivityForResult", Intent.class, int.class, Bundle.class);
        XposedInterface.Hooker addMenu = chain -> {
            Object result = chain.proceed();
            if (chain.getThisObject() instanceof Activity activity) addMenu(activity, (Menu) chain.getArg(0));
            return result;
        };
        XposedInterface.Hooker captureCrxIntent = chain -> {
            Object thisObject = chain.getThisObject();
            Intent intent = (Intent) chain.getArg(0);
            Object result = chain.proceed();
            if (thisObject instanceof Activity activity
                    && packageName.equals(activity.getPackageName())
                    && intent != null
                    && ACTION_INSTALL_DEV.equals(intent.getAction())) {
                String crxPath = intent.getStringExtra(EXTRA_CRX);
                if (!TextUtils.isEmpty(crxPath)) {
                    logger.info("Captured CRX install intent from " + activity.getClass().getSimpleName() + ": " + crxPath);
                    coordinator.enqueue(activity.getApplicationContext(), activity.getClass().getClassLoader(), crxPath);
                } else {
                    logger.info("Ignored CRX install intent without " + EXTRA_CRX);
                }
            }
            return result;
        };
        installer.installGroup(List.of(
                new HookInstaller.Spec("edge-menu-create", create, XposedInterface.PRIORITY_LOWEST, addMenu),
                new HookInstaller.Spec("edge-menu-prepare", prepare, XposedInterface.PRIORITY_LOWEST, addMenu),
                new HookInstaller.Spec("edge-crx-intent", startActivity, XposedInterface.PRIORITY_LOWEST, captureCrxIntent)));
        try { installSettingsSelection(Class.forName(SETTINGS, false, loader)); }
        catch (ClassNotFoundException ignored) {
            observer.observe("edge-settings-selection", SETTINGS, activity -> { installSettingsSelection(activity.getClass()); return true; });
        }
        if (!installMv2Bypass(null, loader)) {
            observer.observe("edge-mv2-bypass", CRX_ACTIVITY, activity -> {
                installMv2Bypass(activity.getApplicationContext(), activity.getClass().getClassLoader());
                return true;
            });
        }
    }

    private boolean installMv2Bypass(Context context, ClassLoader loader) {
        Method check = locator.mv2BlockCheck(context, loader);
        if (check == null) {
            if (context != null) logger.info("MV2 block check not present; skipping bypass");
            return false;
        }
        installer.install("edge-mv2-bypass", check, XposedInterface.PRIORITY_HIGHEST, chain -> Boolean.FALSE);
        logger.info("MV2 block bypass installed: " + check);
        return true;
    }

    private void installSettingsSelection(Class<?> activityClass) throws NoSuchMethodException {
        Method selection = activityClass.getDeclaredMethod("onOptionsItemSelected", MenuItem.class);
        installer.install("edge-menu-selection", selection, XposedInterface.PRIORITY_HIGHEST, chain -> {
            MenuItem item = (MenuItem) chain.getArg(0);
            if (item != null && item.getItemId() == MENU_ID && chain.getThisObject() instanceof Activity activity
                    && isMainSettings(activity)) {
                Intent intent = new Intent().setClassName(packageName, CRX_ACTIVITY)
                        .putExtra("install_by_crx_button_text", "Choose .crx file")
                        .putExtra("install_by_crx_title", "Extension install by crx");
                activity.startActivity(intent);
                return true;
            }
            return chain.proceed();
        });
    }

    private boolean isMainSettings(Activity activity) {
        if (!packageName.equals(activity.getPackageName()) || !SETTINGS.equals(activity.getClass().getName())) return false;
        String fragment = activity.getIntent() == null ? null : activity.getIntent().getStringExtra("show_fragment");
        return TextUtils.isEmpty(fragment)
                || "org.chromium.chrome.browser.edge_settings.EdgeMainSettings".equals(fragment)
                || "org.chromium.chrome.browser.edge_settings.EdgeMainSettingsV2".equals(fragment);
    }
    private void addMenu(Activity activity, Menu menu) {
        if (menu == null || !packageName.equals(activity.getPackageName()) || !SETTINGS.equals(activity.getClass().getName())) return;
        if (!isMainSettings(activity)) { menu.removeItem(MENU_ID); return; }
        MenuItem item = menu.findItem(MENU_ID);
        if (item == null) {
            item = menu.add(Menu.NONE, MENU_ID, Menu.NONE, "sideload crx");
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
            logger.info("Added settings CRX sideload menu item");
        }
        item.setVisible(true);
    }
}
