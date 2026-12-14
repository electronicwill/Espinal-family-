package com.espinal.scrubby;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    static final String EXTRA_CACHE_DONE = "cache_done";

    private static final int TAB_CLEAN = 0, TAB_CACHE = 1, TAB_APPS = 2, TAB_SAFETY = 3;
    private static final String[][] TABS = {
            {"🧹", "Clean"}, {"🔄", "Cache"}, {"📱", "Apps"}, {"🛡️", "Safety"}};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private LinearLayout content;
    private ScrollView scroll;
    private final List<TextView> navItems = new ArrayList<>();
    private int tab = TAB_CLEAN;

    // State kept between tab switches
    private JunkScanner.Result junk;
    private boolean scanning;
    private String scanStatus = "";
    private String lastCleanMessage;
    private List<AppScanner.AppRow> cacheApps;
    private boolean loadingCacheApps;
    private List<AppScanner.AppRow> userApps;
    private boolean loadingUserApps;
    private SafetyCheck.Report safety;
    private boolean loadingSafety;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(Ui.dp(this, 20), Ui.dp(this, 18), Ui.dp(this, 20), Ui.dp(this, 6));
        header.addView(Ui.text(this, "🧽 Scrubby", 28, Ui.PRIMARY_DARK, true));
        header.addView(Ui.text(this, "Your phone, squeaky clean ✨", 14, Ui.SUB, false));
        root.addView(header);

        scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        content.setPadding(p, Ui.dp(this, 8), p, p);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(Ui.CARD);
        nav.setElevation(Ui.dp(this, 8));
        nav.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 8));
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, TABS[i][0] + "\n" + TABS[i][1], 13, Ui.SUB, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
            t.setOnClickListener(v -> setTab(idx));
            nav.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            navItems.add(t);
        }
        root.addView(nav);
        setContentView(root);

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (CleanQueue.running) {
            // The person came back to Scrubby in the middle of a run: stop it.
            CleanQueue.running = false;
            Toast.makeText(this, "Deep cache clean stopped", Toast.LENGTH_SHORT).show();
            cacheApps = null;
        }
        render();
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    private void handleIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_CACHE_DONE, false)) {
            intent.removeExtra(EXTRA_CACHE_DONE);
            tab = TAB_CACHE;
            final List<String> pkgs = new ArrayList<>(CleanQueue.packages);
            bg.execute(() -> {
                String freed = "";
                if (CleanQueue.measured) {
                    long after = AppScanner.totalCache(this, pkgs);
                    freed = "\n🎉 Freed about " + Ui.size(Math.max(0, CleanQueue.cacheBefore - after));
                }
                final String msg = "✅ Cleaned " + CleanQueue.cleaned + " apps"
                        + (CleanQueue.alreadyClean > 0 ? "\n✨ " + CleanQueue.alreadyClean + " were already clean" : "")
                        + (CleanQueue.skipped > 0 ? "\n⏭️ Skipped " + CleanQueue.skipped + " (couldn't find the button)" : "")
                        + freed;
                CleanQueue.lastSummary = msg;
                ui.post(() -> {
                    cacheApps = null;
                    render();
                    new AlertDialog.Builder(this)
                            .setTitle("Deep cache clean done 🧽")
                            .setMessage(msg)
                            .setPositiveButton("Nice!", null)
                            .show();
                });
            });
        }
    }

    private void setTab(int t) {
        tab = t;
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        for (int i = 0; i < navItems.size(); i++) {
            navItems.get(i).setTextColor(i == tab ? Ui.PRIMARY_DARK : Ui.SUB);
            navItems.get(i).setBackground(i == tab ? Ui.round(this, Ui.SOFT, 14) : null);
        }
        content.removeAllViews();
        switch (tab) {
            case TAB_CLEAN: renderClean(); break;
            case TAB_CACHE: renderCache(); break;
            case TAB_APPS: renderApps(); break;
            default: renderSafety(); break;
        }
    }

    // ------------------------------------------------------------------ CLEAN

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void askFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        render();
    }

    private void renderClean() {
        // Storage meter
        LinearLayout meter = Ui.card(this);
        StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
        long total = fs.getTotalBytes(), free = fs.getAvailableBytes(), used = total - free;
        meter.addView(Ui.text(this, "📊 Phone storage", 17, Ui.TEXT, true));
        meter.addView(Ui.gap(this, Ui.text(this, Ui.size(used) + " used of " + Ui.size(total)
                + "  ·  " + Ui.size(free) + " free", 14, Ui.SUB, false), 4));
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgress(total > 0 ? (int) (used * 1000 / total) : 0);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(used * 10 > total * 9 ? Ui.BAD : Ui.PRIMARY));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 14));
        blp.topMargin = Ui.dp(this, 10);
        meter.addView(bar, blp);
        content.addView(meter);

        if (lastCleanMessage != null) {
            LinearLayout done = Ui.card(this);
            done.setBackground(Ui.round(this, Ui.SOFT, 18));
            done.addView(Ui.text(this, lastCleanMessage, 16, Ui.PRIMARY_DARK, true));
            content.addView(done);
        }

        if (!hasFileAccess()) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.text(this, "📂 Let Scrubby look for junk", 17, Ui.TEXT, true));
            c.addView(Ui.gap(this, Ui.text(this, "Scrubby needs \"All files access\" to find junk files, old downloads and duplicates. "
                    + "Nothing leaves your phone, and nothing is deleted until you tap Clean.", 14, Ui.SUB, false), 6));
            Button b = Ui.button(this, "Allow file access", Ui.PRIMARY);
            b.setOnClickListener(v -> askFileAccess());
            c.addView(b);
            content.addView(c);
            return;
        }

        if (scanning) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.text(this, "🔍 Scrubbing through your files…", 17, Ui.TEXT, true));
            c.addView(Ui.gap(this, Ui.text(this, scanStatus, 14, Ui.SUB, false), 6));
            ProgressBar spin = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            spin.setIndeterminate(true);
            c.addView(spin);
            content.addView(c);
            return;
        }

        if (junk == null) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.text(this, "✨ Ready to scrub", 17, Ui.TEXT, true));
            c.addView(Ui.gap(this, Ui.text(this, "Scrubby checks for leftover installers, temp files, thumbnails, empty folders, "
                    + "old WhatsApp media, old downloads, screenshots, big files and duplicates.", 14, Ui.SUB, false), 6));
            Button b = Ui.button(this, "🔍 Scan for junk", Ui.PRIMARY);
            b.setOnClickListener(v -> startScan());
            c.addView(b);
            content.addView(c);
            return;
        }

        if (junk.categories.isEmpty()) {
            LinearLayout c = Ui.card(this);
            c.addView(Ui.text(this, "🌟 Squeaky clean! No junk found.", 17, Ui.GOOD, true));
            Button again = Ui.button(this, "Scan again", Ui.PRIMARY);
            again.setOnClickListener(v -> startScan());
            c.addView(again);
            content.addView(c);
            return;
        }

        LinearLayout sum = Ui.card(this);
        sum.addView(Ui.text(this, "🧽 Ready to free " + Ui.size(junk.selectedBytes()), 20, Ui.PRIMARY_DARK, true));
        sum.addView(Ui.gap(this, Ui.text(this, "Checked " + junk.filesScanned + " files. Tick what you want gone, "
                + "or tap Review to pick single files.", 14, Ui.SUB, false), 4));
        content.addView(sum);

        for (JunkScanner.Category cat : junk.categories) {
            LinearLayout c = Ui.card(this);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            CheckBox cb = new CheckBox(this);
            cb.setChecked(cat.checked);
            cb.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
            cb.setOnCheckedChangeListener((v, on) -> {
                cat.checked = on;
                render();
            });
            row.addView(cb);
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(Ui.text(this, cat.emoji + " " + cat.title, 16, Ui.TEXT, true));
            String sizeText = cat.key.equals("empty")
                    ? cat.selectedCount() + " folders"
                    : cat.selectedCount() + " files · " + Ui.size(cat.selectedBytes());
            texts.addView(Ui.text(this, sizeText + "\n" + cat.hint, 13, Ui.SUB, false));
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button review = Ui.smallButton(this, "Review", Ui.ACCENT);
            review.setOnClickListener(v -> reviewCategory(cat));
            row.addView(review);
            c.addView(row);
            content.addView(c);
        }

        Button clean = Ui.button(this, "🧽 Clean " + Ui.size(junk.selectedBytes()), Ui.PRIMARY);
        clean.setOnClickListener(v -> confirmClean());
        content.addView(clean);
        Button again = Ui.button(this, "Scan again", Ui.SUB);
        again.setOnClickListener(v -> startScan());
        content.addView(again);
    }

    private void startScan() {
        scanning = true;
        lastCleanMessage = null;
        scanStatus = "Starting…";
        render();
        bg.execute(() -> {
            JunkScanner.Result r = JunkScanner.scan(msg -> ui.post(() -> {
                scanStatus = msg;
                if (tab == TAB_CLEAN && scanning) render();
            }));
            ui.post(() -> {
                junk = r;
                scanning = false;
                render();
            });
        });
    }

    private void reviewCategory(JunkScanner.Category cat) {
        int n = Math.min(cat.files.size(), 400);
        CharSequence[] items = new CharSequence[n];
        boolean[] checked = new boolean[n];
        String rootPath = Environment.getExternalStorageDirectory().getAbsolutePath();
        for (int i = 0; i < n; i++) {
            File f = cat.files.get(i);
            String path = f.getAbsolutePath().replace(rootPath, "");
            items[i] = f.getName() + (cat.key.equals("empty") ? "" : "  ·  " + Ui.size(cat.sizes.get(i))) + "\n" + path;
            checked[i] = !cat.excluded.contains(f);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(cat.emoji + " " + cat.title + (cat.files.size() > n ? " (first " + n + ")" : ""))
                .setMultiChoiceItems(items, checked, (d, which, on) -> {
                    File f = cat.files.get(which);
                    if (on) cat.excluded.remove(f); else cat.excluded.add(f);
                })
                .setPositiveButton("Done", (d, w) -> render());
        b.show();
    }

    private void confirmClean() {
        long bytes = junk.selectedBytes();
        new AlertDialog.Builder(this)
                .setTitle("Clean " + Ui.size(bytes) + "?")
                .setMessage("The selected files will be deleted for good. Photos and videos in duplicates keep one copy.")
                .setPositiveButton("Clean it", (d, w) -> {
                    final JunkScanner.Result r = junk;
                    scanning = true;
                    scanStatus = "Cleaning…";
                    render();
                    bg.execute(() -> {
                        long freed = JunkScanner.clean(this, r);
                        ui.post(() -> {
                            scanning = false;
                            junk = null;
                            lastCleanMessage = "🎉 All done! Freed " + Ui.size(freed);
                            render();
                        });
                    });
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    // ------------------------------------------------------------------ CACHE

    private void renderCache() {
        boolean acc = AppScanner.accessibilityOn(this);
        boolean usage = AppScanner.hasUsageAccess(this);

        LinearLayout intro = Ui.card(this);
        intro.addView(Ui.text(this, "🔄 Deep cache clean", 18, Ui.TEXT, true));
        intro.addView(Ui.gap(this, Ui.text(this, "Like CCleaner's hidden-cache cleaner: Scrubby opens each app's settings and taps "
                + "\"Clear cache\" for you, one by one. Your logins, photos and messages stay safe. "
                + "Don't touch the phone while it works. To stop, just open Scrubby.", 14, Ui.SUB, false), 6));
        content.addView(intro);

        if (CleanQueue.lastSummary != null) {
            LinearLayout r = Ui.card(this);
            r.setBackground(Ui.round(this, Ui.SOFT, 18));
            r.addView(Ui.text(this, "Last clean", 14, Ui.SUB, true));
            r.addView(Ui.text(this, CleanQueue.lastSummary, 16, Ui.PRIMARY_DARK, true));
            content.addView(r);
        }

        LinearLayout s1 = Ui.card(this);
        s1.addView(Ui.text(this, (acc ? "✅" : "1️⃣") + " Turn on Scrubby in Accessibility", 16, Ui.TEXT, true));
        if (!acc) {
            s1.addView(Ui.gap(this, Ui.text(this, "Tap below → Installed apps (or Downloaded apps) → Scrubby Deep Cache Clean → On.\n\n"
                    + "If the switch is greyed out: go to Settings → Apps → Scrubby → ⋮ (top right) → "
                    + "\"Allow restricted settings\", then try again.", 14, Ui.SUB, false), 6));
            Button b = Ui.button(this, "Open Accessibility settings", Ui.PRIMARY);
            b.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
            s1.addView(b);
            Button r = Ui.button(this, "Open Scrubby's app info", Ui.SUB);
            r.setOnClickListener(v -> openAppInfo(getPackageName()));
            s1.addView(r);
        }
        content.addView(s1);

        LinearLayout s2 = Ui.card(this);
        s2.addView(Ui.text(this, (usage ? "✅" : "2️⃣") + " Allow Usage access (to measure cache size)", 16, Ui.TEXT, true));
        if (!usage) {
            s2.addView(Ui.gap(this, Ui.text(this, "Optional, but lets Scrubby show how much space each app's cache uses "
                    + "and how much you freed.", 14, Ui.SUB, false), 6));
            Button b = Ui.button(this, "Open Usage access", Ui.PRIMARY);
            b.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
            s2.addView(b);
        }
        content.addView(s2);

        if (!acc) return;

        if (cacheApps == null) {
            content.addView(Ui.text(this, "Loading apps…", 15, Ui.SUB, false));
            if (!loadingCacheApps) {
                loadingCacheApps = true;
                bg.execute(() -> {
                    List<AppScanner.AppRow> rows = AppScanner.load(this, true, usage);
                    Collections.sort(rows, (a, b) -> usage
                            ? Long.compare(b.cacheBytes, a.cacheBytes)
                            : a.label.compareToIgnoreCase(b.label));
                    for (AppScanner.AppRow r : rows) r.selected = !usage || r.cacheBytes >= 1024 * 1024;
                    ui.post(() -> {
                        cacheApps = rows;
                        loadingCacheApps = false;
                        if (tab == TAB_CACHE) render();
                    });
                });
            }
            return;
        }

        int sel = 0;
        long selBytes = 0;
        for (AppScanner.AppRow r : cacheApps) if (r.selected) { sel++; selBytes += r.cacheBytes; }

        Button go = Ui.button(this, "🧽 Clean cache of " + sel + " apps" + (usage ? " (" + Ui.size(selBytes) + ")" : ""), Ui.PRIMARY);
        go.setEnabled(sel > 0);
        go.setOnClickListener(v -> startDeepClean(usage));
        content.addView(go);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.END);
        tools.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        Button all = Ui.smallButton(this, "Select all", Ui.SUB);
        all.setOnClickListener(v -> { for (AppScanner.AppRow r : cacheApps) r.selected = true; render(); });
        Button none = Ui.smallButton(this, "Select none", Ui.SUB);
        none.setOnClickListener(v -> { for (AppScanner.AppRow r : cacheApps) r.selected = false; render(); });
        tools.addView(all);
        tools.addView(none);
        content.addView(tools);

        LinearLayout list = Ui.card(this);
        for (AppScanner.AppRow r : cacheApps) {
            String sub = usage ? "Cache: " + Ui.size(r.cacheBytes) : r.pkg;
            list.addView(appRow(r, sub, true, null));
        }
        content.addView(list);
    }

    private void startDeepClean(boolean usage) {
        if (CacheCleanerService.instance == null) {
            Toast.makeText(this, "Turn on Scrubby in Accessibility first", Toast.LENGTH_LONG).show();
            return;
        }
        List<String> pkgs = new ArrayList<>();
        List<String> names = new ArrayList<>();
        long before = 0;
        for (AppScanner.AppRow r : cacheApps) {
            if (!r.selected) continue;
            pkgs.add(r.pkg);
            names.add(r.label);
            before += r.cacheBytes;
        }
        if (pkgs.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Start deep clean?")
                .setMessage("Scrubby will open " + pkgs.size() + " app pages and tap Clear cache on each. "
                        + "It takes about 3 seconds per app. Please don't touch the screen until Scrubby comes back.")
                .setPositiveButton("Start", (d, w) -> {
                    CleanQueue.start(pkgs, names, usage ? AppScanner.totalCache(this, pkgs) : 0, usage);
                    CacheCleanerService s = CacheCleanerService.instance;
                    if (s != null) s.begin();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------------ APPS

    private void renderApps() {
        boolean usage = AppScanner.hasUsageAccess(this);
        LinearLayout intro = Ui.card(this);
        intro.addView(Ui.text(this, "📱 Apps you don't use", 18, Ui.TEXT, true));
        intro.addView(Ui.gap(this, Ui.text(this, "Apps you haven't opened in a long time are listed first. "
                + "Tick the ones you don't need and remove them together.", 14, Ui.SUB, false), 6));
        if (!usage) {
            intro.addView(Ui.gap(this, Ui.text(this, "⚠️ Allow Usage access so Scrubby can see when you last used each app.", 14, Ui.WARN, true), 8));
            Button b = Ui.button(this, "Open Usage access", Ui.PRIMARY);
            b.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
            intro.addView(b);
        }
        content.addView(intro);

        if (userApps == null) {
            content.addView(Ui.text(this, "Loading apps…", 15, Ui.SUB, false));
            if (!loadingUserApps) {
                loadingUserApps = true;
                bg.execute(() -> {
                    List<AppScanner.AppRow> rows = AppScanner.load(this, false, usage);
                    long now = System.currentTimeMillis();
                    Collections.sort(rows, (a, b) -> {
                        int c = Long.compare(b.daysUnused(now), a.daysUnused(now));
                        return c != 0 ? c : Long.compare(b.totalBytes(), a.totalBytes());
                    });
                    ui.post(() -> {
                        userApps = rows;
                        loadingUserApps = false;
                        if (tab == TAB_APPS) render();
                    });
                });
            }
            return;
        }

        int sel = 0;
        for (AppScanner.AppRow r : userApps) if (r.selected) sel++;
        Button remove = Ui.button(this, "🗑️ Uninstall " + sel + " selected", Ui.BAD);
        remove.setEnabled(sel > 0);
        remove.setAlpha(sel > 0 ? 1f : 0.5f);
        remove.setOnClickListener(v -> {
            for (AppScanner.AppRow r : userApps) {
                if (!r.selected) continue;
                try {
                    startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + r.pkg)));
                } catch (Exception ignored) {
                }
            }
            userApps = null;
        });
        content.addView(remove);

        LinearLayout list = Ui.card(this);
        list.setLayoutParams(withTopMargin(list, 12));
        long now = System.currentTimeMillis();
        for (AppScanner.AppRow r : userApps) {
            long days = r.daysUnused(now);
            String when;
            if (!usage) when = "";
            else if (r.lastUsed <= 0) when = "💤 Not opened in a long time";
            else if (days <= 0) when = "Used today";
            else if (days == 1) when = "Used yesterday";
            else when = (days >= 30 ? "💤 " : "") + "Not used in " + days + " days";
            String sub = when + (usage ? "  ·  " + Ui.size(r.totalBytes()) : "");
            list.addView(appRow(r, sub.trim(), true, null));
        }
        content.addView(list);
    }

    // ------------------------------------------------------------------ SAFETY

    private void renderSafety() {
        LinearLayout intro = Ui.card(this);
        intro.addView(Ui.text(this, "🛡️ Safety check", 18, Ui.TEXT, true));
        intro.addView(Ui.gap(this, Ui.text(this, "Adware and malware hide in a few special places. Scrubby checks them all.", 14, Ui.SUB, false), 6));
        Button run = Ui.button(this, safety == null ? "🔍 Run safety check" : "Check again", Ui.PRIMARY);
        run.setOnClickListener(v -> runSafety());
        intro.addView(run);
        content.addView(intro);

        if (loadingSafety) {
            content.addView(Ui.text(this, "Checking…", 15, Ui.SUB, false));
            return;
        }
        if (safety != null) {
            LinearLayout sum = Ui.card(this);
            sum.addView(Ui.text(this, "Results", 17, Ui.TEXT, true));
            sum.addView(check("Apps that control your screen (Accessibility)", safety.accessibilityApps, true));
            sum.addView(check("Device admin apps", safety.adminApps, true));
            sum.addView(check("Apps that show pop-ups over other apps", safety.overlayApps, false));
            sum.addView(check("Apps allowed to install other apps", safety.installerApps, false));
            sum.addView(check("Apps not from the Play Store / Galaxy Store", safety.outsideStore, false));
            sum.addView(check("Hidden apps (no icon)", safety.hiddenIcons, false));
            content.addView(sum);

            if (safety.findings.isEmpty()) {
                LinearLayout ok = Ui.card(this);
                ok.setBackground(Ui.round(this, Ui.SOFT, 18));
                ok.addView(Ui.text(this, "🌟 Nothing suspicious found among your " + safety.userApps + " apps.", 16, Ui.PRIMARY_DARK, true));
                content.addView(ok);
            } else {
                content.addView(Ui.gap(this, Ui.text(this, "Apps to look at", 17, Ui.TEXT, true), 4));
                content.addView(Ui.text(this, "Not everything here is bad. If you know and use the app, it's fine. "
                        + "Remove anything you don't recognize.", 13, Ui.SUB, false));
                for (SafetyCheck.Finding f : safety.findings) {
                    LinearLayout c = Ui.card(this);
                    c.setLayoutParams(withTopMargin(c, 10));
                    LinearLayout top = new LinearLayout(this);
                    top.setOrientation(LinearLayout.HORIZONTAL);
                    top.setGravity(Gravity.CENTER_VERTICAL);
                    top.addView(icon(f.icon));
                    top.addView(Ui.text(this, (f.serious ? "🔴 " : "🟡 ") + f.label, 16, Ui.TEXT, true),
                            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                    c.addView(top);
                    StringBuilder sb = new StringBuilder();
                    for (String r : f.reasons) sb.append("• ").append(r).append('\n');
                    c.addView(Ui.gap(this, Ui.text(this, sb.toString().trim(), 13, Ui.SUB, false), 6));
                    LinearLayout btns = new LinearLayout(this);
                    btns.setOrientation(LinearLayout.HORIZONTAL);
                    btns.setGravity(Gravity.END);
                    Button info = Ui.smallButton(this, "Details", Ui.SUB);
                    info.setOnClickListener(v -> openAppInfo(f.pkg));
                    Button del = Ui.smallButton(this, "Uninstall", Ui.BAD);
                    del.setOnClickListener(v -> {
                        safety = null;
                        try {
                            startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + f.pkg)));
                        } catch (Exception ignored) {
                        }
                    });
                    btns.addView(info);
                    btns.addView(del);
                    c.addView(btns);
                    content.addView(c);
                }
            }
        }

        LinearLayout tips = Ui.card(this);
        tips.setLayoutParams(withTopMargin(tips, 12));
        tips.addView(Ui.text(this, "💡 Extra protection", 17, Ui.TEXT, true));
        tips.addView(Ui.gap(this, Ui.text(this,
                "• Play Store → your picture → Play Protect → Scan\n"
                        + "• Pop-up ads from websites? Chrome → ⋮ → Settings → Site settings → Notifications → block sites\n"
                        + "• Settings → Apps → Special access → Install unknown apps → set all to Not allowed\n"
                        + "• Can't uninstall an app? It may be a device admin: tap Details → turn off admin first",
                14, Ui.SUB, false), 6));
        content.addView(tips);
    }

    private void runSafety() {
        loadingSafety = true;
        render();
        bg.execute(() -> {
            SafetyCheck.Report r = SafetyCheck.run(this);
            ui.post(() -> {
                safety = r;
                loadingSafety = false;
                if (tab == TAB_SAFETY) render();
            });
        });
    }

    private TextView check(String label, int count, boolean serious) {
        String mark = count == 0 ? "✅" : (serious ? "🔴" : "🟡");
        TextView t = Ui.text(this, mark + "  " + label + (count == 0 ? "" : "  (" + count + ")"), 14, Ui.TEXT, false);
        return Ui.gap(this, t, 8);
    }

    // ------------------------------------------------------------------ shared rows

    private View appRow(AppScanner.AppRow r, String sub, boolean checkable, View.OnClickListener extra) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        CheckBox cb = null;
        if (checkable) {
            cb = new CheckBox(this);
            cb.setChecked(r.selected);
            cb.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
            cb.setClickable(false);
            row.addView(cb);
        }
        row.addView(icon(r.icon));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(this, r.label, 15, Ui.TEXT, true));
        if (sub != null && !sub.isEmpty()) texts.addView(Ui.text(this, sub, 12, Ui.SUB, false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final CheckBox box = cb;
        row.setOnClickListener(v -> {
            r.selected = !r.selected;
            if (box != null) box.setChecked(r.selected);
            if (extra != null) extra.onClick(v);
            render();
        });
        return row;
    }

    private ImageView icon(android.graphics.drawable.Drawable d) {
        ImageView iv = new ImageView(this);
        if (d != null) iv.setImageDrawable(d);
        int s = Ui.dp(this, 38);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.rightMargin = Ui.dp(this, 12);
        lp.leftMargin = Ui.dp(this, 4);
        iv.setLayoutParams(lp);
        return iv;
    }

    private LinearLayout.LayoutParams withTopMargin(View v, int dp) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) v.getLayoutParams();
        lp.topMargin = Ui.dp(this, dp);
        return lp;
    }

    private void openAppInfo(String pkg) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)));
        } catch (Exception ignored) {
        }
    }
}
