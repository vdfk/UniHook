package com.vdfk.unihook.hook.core;

import android.content.pm.ApplicationInfo;
import java.util.ArrayList;
import java.util.LinkedHashSet;

public final class ApkCodePaths {
    private ApkCodePaths() {}
    public static ArrayList<String> collect(ApplicationInfo info) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (info != null) {
            if (info.sourceDir != null && !info.sourceDir.isEmpty()) paths.add(info.sourceDir);
            if (info.splitSourceDirs != null) for (String path : info.splitSourceDirs) {
                if (path != null && !path.isEmpty()) paths.add(path);
            }
        }
        return new ArrayList<>(paths);
    }
}
