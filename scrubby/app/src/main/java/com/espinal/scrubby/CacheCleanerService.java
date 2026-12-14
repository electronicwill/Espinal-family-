package com.espinal.scrubby;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;

/**
 * Deep Cache Clean: opens each app's "App info" page, taps Storage, then taps Clear cache,
 * one app at a time — the same way CCleaner's hidden-cache cleaner works.
 * It only acts while a clean is running (CleanQueue.running).
 */
public class CacheCleanerService extends AccessibilityService {

    static volatile CacheCleanerService instance;

    private static final int IDLE = 0, FIND_STORAGE = 1, FIND_CLEAR = 2, AFTER_CLEAR = 3;
    private static final long STEP_TIMEOUT_MS = 7000;

    // Lower-case labels, English + Spanish + a few others. Samsung, Pixel, Motorola, OnePlus.
    private static final String[] STORAGE = {
            "storage & cache", "storage and cache", "storage",
            "almacenamiento y caché", "almacenamiento y cache", "almacenamiento",
            "armazenamento e cache", "armazenamento",
            "stockage et cache", "stockage", "speicher und cache", "speicher",
            "spazio di archiviazione e cache", "spazio di archiviazione"
    };
    private static final String[] CLEAR = {
            "clear cache", "clear cached data",
            "borrar caché", "borrar cache", "vaciar caché", "vaciar cache",
            "eliminar caché", "eliminar cache", "limpiar caché", "limpiar cache",
            "borrar memoria caché", "borrar la caché",
            "limpar cache", "limpar o cache",
            "vider le cache", "effacer le cache", "cache leeren", "svuota cache", "cancella cache"
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int state = IDLE;
    private long stepStart;
    private int scrolls;
    private final Runnable tick = this::step;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        CleanQueue.running = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        CleanQueue.running = false;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Work is driven by the timer in step(); events are not needed.
    }

    @Override
    public void onInterrupt() {
    }

    /** Called by MainActivity after CleanQueue.start(...). */
    void begin() {
        handler.removeCallbacksAndMessages(null);
        openCurrent();
    }

    private void openCurrent() {
        if (!CleanQueue.running) {
            state = IDLE;
            return;
        }
        String pkg = CleanQueue.currentPackage();
        if (pkg == null) {
            finishRun();
            return;
        }
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        try {
            startActivity(i);
        } catch (Exception e) {
            CleanQueue.skipped++;
            next();
            return;
        }
        state = FIND_STORAGE;
        scrolls = 0;
        stepStart = SystemClock.uptimeMillis();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 800);
    }

    private void step() {
        if (!CleanQueue.running) {
            state = IDLE;
            return;
        }
        long elapsed = SystemClock.uptimeMillis() - stepStart;
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Exception ignored) {
        }

        if (root != null) {
            if (state == FIND_STORAGE) {
                // Make sure the page for the right app is showing (wait up to 2s for it).
                String label = CleanQueue.currentLabel();
                boolean rightPage = label == null || elapsed > 2000
                        || !root.findAccessibilityNodeInfosByText(label).isEmpty();
                if (rightPage) {
                    AccessibilityNodeInfo n = find(root, STORAGE, true);
                    if (n != null && click(n)) {
                        state = FIND_CLEAR;
                        scrolls = 0;
                        stepStart = SystemClock.uptimeMillis();
                        handler.postDelayed(tick, 900);
                        return;
                    }
                    if (elapsed > 1500 && scrolls < 4 && scrollForward(root)) scrolls++;
                }
            } else if (state == FIND_CLEAR) {
                AccessibilityNodeInfo n = find(root, CLEAR, false);
                if (n != null) {
                    AccessibilityNodeInfo target = clickableParent(n);
                    boolean enabled = n.isEnabled() && (target == null || target.isEnabled());
                    if (!enabled) {
                        CleanQueue.alreadyClean++; // cache is already empty, button greyed out
                        next();
                        return;
                    }
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        CleanQueue.cleaned++;
                        state = AFTER_CLEAR;
                        handler.postDelayed(this::next, 700);
                        return;
                    }
                } else if (elapsed > 1500 && scrolls < 4 && scrollForward(root)) {
                    scrolls++;
                }
            }
        }

        if (elapsed > STEP_TIMEOUT_MS) {
            CleanQueue.skipped++;
            next();
            return;
        }
        handler.postDelayed(tick, 350);
    }

    private void next() {
        handler.removeCallbacks(tick);
        CleanQueue.index++;
        openCurrent();
    }

    private void finishRun() {
        state = IDLE;
        CleanQueue.running = false;
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra(MainActivity.EXTRA_CACHE_DONE, true);
        try {
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    // ---- node helpers ----

    private static String norm(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim().toLowerCase(Locale.ROOT);
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo root, String[] labels, boolean allowPrefix) {
        for (String label : labels) {
            List<AccessibilityNodeInfo> nodes;
            try {
                nodes = root.findAccessibilityNodeInfosByText(label);
            } catch (Exception e) {
                continue;
            }
            for (AccessibilityNodeInfo n : nodes) {
                String t = norm(n.getText());
                if (t.isEmpty()) t = norm(n.getContentDescription());
                if (t.equals(label) || (allowPrefix && t.startsWith(label))) return n;
            }
        }
        return null;
    }

    private static AccessibilityNodeInfo clickableParent(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        int guard = 0;
        while (c != null && !c.isClickable() && guard++ < 8) c = c.getParent();
        return (c != null && c.isClickable()) ? c : null;
    }

    private static boolean click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = clickableParent(n);
        return c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean scrollForward(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen++ < 400) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isScrollable()) return n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return false;
    }
}
