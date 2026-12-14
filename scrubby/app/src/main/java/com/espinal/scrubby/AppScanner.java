package com.espinal.scrubby;

import android.app.AppOpsManager;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Process;
import android.os.storage.StorageManager;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Reads the installed apps, their sizes and when they were last used. */
final class AppScanner {

    static final class AppRow {
        String pkg, label;
        Drawable icon;
        boolean system;
        long appBytes, dataBytes, cacheBytes;
        long lastUsed, installed;
        boolean selected;

        long totalBytes() {
            return appBytes + dataBytes + cacheBytes;
        }

        long daysUnused(long now) {
            long last = Math.max(lastUsed, installed);
            return last <= 0 ? 9999 : (now - last) / (24L * 60 * 60 * 1000);
        }
    }

    private AppScanner() {}

    static boolean hasUsageAccess(Context c) {
        try {
            AppOpsManager ops = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            int mode;
            if (Build.VERSION.SDK_INT >= 29) {
                mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName());
            } else {
                mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean accessibilityOn(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        ComponentName me = new ComponentName(c, CacheCleanerService.class);
        for (String s : enabled.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (me.equals(cn)) return true;
        }
        return false;
    }

    /** @param includeSystemUpdated include updated system apps like Chrome/YouTube (good for cache cleaning). */
    static List<AppRow> load(Context c, boolean includeSystemUpdated, boolean withStats) {
        PackageManager pm = c.getPackageManager();
        List<AppRow> rows = new ArrayList<>();
        StorageStatsManager ssm = null;
        Map<String, UsageStats> usage = Collections.emptyMap();
        long now = System.currentTimeMillis();
        if (withStats) {
            ssm = (StorageStatsManager) c.getSystemService(Context.STORAGE_STATS_SERVICE);
            try {
                UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
                usage = usm.queryAndAggregateUsageStats(now - 365L * 24 * 60 * 60 * 1000, now);
            } catch (Exception ignored) {
            }
        }
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if (ai.packageName.equals(c.getPackageName())) continue;
            boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean updated = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
            if (system && !(includeSystemUpdated && updated)) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) == null && system) continue;
            AppRow r = new AppRow();
            r.pkg = ai.packageName;
            r.label = String.valueOf(pm.getApplicationLabel(ai));
            try {
                r.icon = pm.getApplicationIcon(ai);
            } catch (Exception ignored) {
            }
            r.system = system;
            try {
                PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
                r.installed = pi.firstInstallTime;
            } catch (Exception ignored) {
            }
            if (ssm != null) {
                try {
                    StorageStats st = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle());
                    r.appBytes = st.getAppBytes();
                    r.cacheBytes = st.getCacheBytes();
                    r.dataBytes = Math.max(0, st.getDataBytes() - st.getCacheBytes());
                } catch (Exception ignored) {
                }
            }
            UsageStats us = usage.get(ai.packageName);
            if (us != null) r.lastUsed = us.getLastTimeUsed();
            rows.add(r);
        }
        return rows;
    }

    static long totalCache(Context c, List<String> pkgs) {
        StorageStatsManager ssm = (StorageStatsManager) c.getSystemService(Context.STORAGE_STATS_SERVICE);
        long t = 0;
        for (String p : pkgs) {
            try {
                t += ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, p, Process.myUserHandle()).getCacheBytes();
            } catch (Exception ignored) {
            }
        }
        return t;
    }
}
