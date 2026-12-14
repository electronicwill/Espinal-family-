package com.espinal.scrubby;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Looks for the places adware and malware usually hide. */
final class SafetyCheck {

    static final class Finding {
        String pkg, label;
        Drawable icon;
        final List<String> reasons = new ArrayList<>();
        boolean serious;
    }

    static final class Report {
        final List<Finding> findings = new ArrayList<>();
        int accessibilityApps, adminApps, overlayApps, installerApps, outsideStore, hiddenIcons, userApps;
    }

    private static final Set<String> TRUSTED_STORES = new HashSet<>(Arrays.asList(
            "com.android.vending", "com.sec.android.app.samsungapps", "com.amazon.venezia",
            "com.huawei.appmarket", "com.xiaomi.market", "com.google.android.feedback"));

    private SafetyCheck() {}

    static Report run(Context c) {
        PackageManager pm = c.getPackageManager();
        Report rep = new Report();
        Map<String, Finding> map = new LinkedHashMap<>();
        String me = c.getPackageName();

        // 1) Apps that can see and control the screen (Accessibility)
        String enabled = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (!TextUtils.isEmpty(enabled)) {
            for (String s : enabled.split(":")) {
                ComponentName cn = ComponentName.unflattenFromString(s);
                if (cn == null || cn.getPackageName().equals(me) || isSystem(pm, cn.getPackageName())) continue;
                add(map, pm, cn.getPackageName(), "Can see and control your screen (Accessibility)", true);
                rep.accessibilityApps++;
            }
        }

        // 2) Device admin apps (hard to uninstall)
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            List<ComponentName> admins = dpm.getActiveAdmins();
            if (admins != null) {
                for (ComponentName cn : admins) {
                    if (cn.getPackageName().equals(me) || isSystem(pm, cn.getPackageName())) continue;
                    add(map, pm, cn.getPackageName(), "Is a device admin, so it's hard to remove", true);
                    rep.adminApps++;
                }
            }
        } catch (Exception ignored) {
        }

        AppOpsManager ops = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
        List<PackageInfo> pkgs;
        try {
            pkgs = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS);
        } catch (Exception e) {
            pkgs = Collections.emptyList();
        }
        for (PackageInfo pi : pkgs) {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai == null || pi.packageName.equals(me)) continue;
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
            rep.userApps++;
            List<String> req = pi.requestedPermissions == null ? Collections.<String>emptyList() : Arrays.asList(pi.requestedPermissions);

            // 3) Pop-ups over other apps
            if (req.contains(Manifest.permission.SYSTEM_ALERT_WINDOW)
                    && opAllowed(ops, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, ai.uid, pi.packageName)) {
                add(map, pm, pi.packageName, "Can show pop-ups on top of other apps", false);
                rep.overlayApps++;
            }
            // 4) Can install other apps
            if (req.contains(Manifest.permission.REQUEST_INSTALL_PACKAGES)
                    && opAllowed(ops, "android:request_install_packages", ai.uid, pi.packageName)) {
                add(map, pm, pi.packageName, "Is allowed to install other apps", false);
                rep.installerApps++;
            }
            // 5) Not from a trusted store
            String installer = null;
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    installer = pm.getInstallSourceInfo(pi.packageName).getInstallingPackageName();
                } else {
                    installer = pm.getInstallerPackageName(pi.packageName);
                }
            } catch (Exception ignored) {
            }
            if (installer == null || !TRUSTED_STORES.contains(installer)) {
                add(map, pm, pi.packageName, "Not installed from the Play Store or Galaxy Store", false);
                rep.outsideStore++;
            }
            // 6) No icon in the app drawer (common adware trick)
            if (pm.getLaunchIntentForPackage(pi.packageName) == null) {
                add(map, pm, pi.packageName, "Has no icon in your app list (hidden app)", false);
                rep.hiddenIcons++;
            }
        }

        for (Finding f : map.values()) {
            if (f.reasons.size() >= 2) f.serious = true;
            rep.findings.add(f);
        }
        Collections.sort(rep.findings, (a, b) -> {
            if (a.serious != b.serious) return a.serious ? -1 : 1;
            return b.reasons.size() - a.reasons.size();
        });
        return rep;
    }

    private static boolean isSystem(PackageManager pm, String pkg) {
        try {
            return (pm.getApplicationInfo(pkg, 0).flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean opAllowed(AppOpsManager ops, String op, int uid, String pkg) {
        try {
            int mode = Build.VERSION.SDK_INT >= 29
                    ? ops.unsafeCheckOpNoThrow(op, uid, pkg)
                    : ops.checkOpNoThrow(op, uid, pkg);
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private static void add(Map<String, Finding> map, PackageManager pm, String pkg, String reason, boolean serious) {
        Finding f = map.get(pkg);
        if (f == null) {
            f = new Finding();
            f.pkg = pkg;
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                f.label = String.valueOf(pm.getApplicationLabel(ai));
                f.icon = pm.getApplicationIcon(ai);
            } catch (Exception e) {
                f.label = pkg;
            }
            map.put(pkg, f);
        }
        if (!f.reasons.contains(reason)) f.reasons.add(reason);
        if (serious) f.serious = true;
    }
}
