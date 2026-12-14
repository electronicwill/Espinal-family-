package com.espinal.scrubby;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Walks shared storage and sorts junk into categories, like CCleaner's "Analyze". */
final class JunkScanner {

    interface Progress {
        void update(String message);
    }

    static final class Category {
        final String key, emoji, title, hint;
        final List<File> files = new ArrayList<>();
        final List<Long> sizes = new ArrayList<>();
        final Set<File> excluded = new HashSet<>();
        boolean checked;

        Category(String key, String emoji, String title, String hint, boolean checked) {
            this.key = key;
            this.emoji = emoji;
            this.title = title;
            this.hint = hint;
            this.checked = checked;
        }

        void add(File f, long len) {
            files.add(f);
            sizes.add(len);
        }

        long totalBytes() {
            long t = 0;
            for (long s : sizes) t += s;
            return t;
        }

        long selectedBytes() {
            long t = 0;
            for (int i = 0; i < files.size(); i++) if (!excluded.contains(files.get(i))) t += sizes.get(i);
            return t;
        }

        int selectedCount() {
            return files.size() - excluded.size();
        }
    }

    static final class Result {
        final List<Category> categories = new ArrayList<>();
        int filesScanned;

        long selectedBytes() {
            long t = 0;
            for (Category c : categories) if (c.checked) t += c.selectedBytes();
            return t;
        }
    }

    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long LARGE = 100L * 1024 * 1024;
    private static final long DUP_MIN = 50L * 1024;
    private static final long DUP_MAX = 300L * 1024 * 1024;
    private static final Set<String> KEEP_TOP = new HashSet<>(Arrays.asList(
            "android", "dcim", "download", "pictures", "music", "movies", "documents", "alarms",
            "notifications", "podcasts", "ringtones", "recordings", "audiobooks"));

    private JunkScanner() {}

    static Result scan(Progress progress) {
        File root = Environment.getExternalStorageDirectory();
        String rootPath = root.getAbsolutePath();
        long now = System.currentTimeMillis();

        Category apk = new Category("apk", "📦", "Leftover install files (APK)", "App installers you already used", true);
        Category temp = new Category("temp", "🗒️", "Temporary & log files", "Files apps left behind", true);
        Category thumbs = new Category("thumbs", "🖼️", "Thumbnail cache", "Tiny preview images; they rebuild themselves", true);
        Category empty = new Category("empty", "📁", "Empty folders", "Folders with nothing inside", true);
        Category whatsapp = new Category("whatsapp", "💬", "Old WhatsApp media", "Photos, videos and voice notes older than 30 days", false);
        Category downloads = new Category("downloads", "⬇️", "Old downloads", "Downloads older than 60 days", false);
        Category shots = new Category("shots", "📸", "Old screenshots", "Screenshots older than 30 days", false);
        Category large = new Category("large", "🐘", "Large files", "Files over 100 MB — review before deleting", false);
        Category dups = new Category("dups", "👯", "Duplicate files", "Exact copies; the original is kept", false);

        Result result = new Result();
        Map<Long, List<File>> bySize = new HashMap<>();
        ArrayDeque<File> stack = new ArrayDeque<>();
        stack.push(root);
        int count = 0;

        while (!stack.isEmpty()) {
            File dir = stack.pop();
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            String relDir = rel(rootPath, dir);
            if (kids.length == 0) {
                if (!relDir.isEmpty() && !relDir.startsWith("android") && !KEEP_TOP.contains(relDir)) {
                    empty.add(dir, 0);
                }
                continue;
            }
            for (File f : kids) {
                try {
                    if (Files.isSymbolicLink(f.toPath())) continue;
                } catch (Exception ignored) {
                    continue;
                }
                if (f.isDirectory()) {
                    String r = rel(rootPath, f);
                    if (r.equals("android/data") || r.equals("android/obb")) continue;
                    stack.push(f);
                    continue;
                }
                count++;
                if (count % 400 == 0 && progress != null) progress.update("Scanned " + count + " files…");

                String r = rel(rootPath, f);
                String name = f.getName().toLowerCase(Locale.ROOT);
                long len = f.length();
                long age = now - f.lastModified();

                if (name.endsWith(".apk") || name.endsWith(".apks") || name.endsWith(".xapk")) {
                    apk.add(f, len);
                    continue;
                }
                if (r.contains("/.thumbnails/") || r.startsWith(".thumbnails/")) {
                    thumbs.add(f, len);
                    continue;
                }
                if (name.endsWith(".tmp") || name.endsWith(".temp") || name.endsWith(".log") || name.equals("thumbs.db")) {
                    temp.add(f, len);
                    continue;
                }
                boolean isWa = r.contains("whatsapp/media/");
                if (isWa && !name.equals(".nomedia") && !r.contains("whatsapp stickers/") && !r.contains("whatsapp backup")
                        && (age > 30 * DAY || r.contains("/.statuses/"))) {
                    whatsapp.add(f, len);
                    continue;
                }
                if (r.startsWith("download/") && age > 60 * DAY) {
                    downloads.add(f, len);
                    continue;
                }
                if ((r.startsWith("dcim/") || r.startsWith("pictures/")) && r.contains("screenshots/") && age > 30 * DAY) {
                    shots.add(f, len);
                    continue;
                }
                if (len >= LARGE) large.add(f, len);

                if (len >= DUP_MIN && len <= DUP_MAX && !name.startsWith(".")
                        && (r.startsWith("dcim/") || r.startsWith("pictures/") || r.startsWith("download/")
                        || r.startsWith("documents/") || r.startsWith("movies/") || r.startsWith("music/") || isWa)) {
                    List<File> g = bySize.get(len);
                    if (g == null) {
                        g = new ArrayList<>();
                        bySize.put(len, g);
                    }
                    g.add(f);
                }
            }
        }
        result.filesScanned = count;

        // Duplicates: same size first, then same MD5. Keep the oldest copy (prefer the camera folder).
        int groups = 0;
        for (Map.Entry<Long, List<File>> e : bySize.entrySet()) {
            if (e.getValue().size() < 2) continue;
            if (progress != null && ++groups % 20 == 0) progress.update("Checking for duplicates…");
            Map<String, List<File>> byHash = new LinkedHashMap<>();
            for (File f : e.getValue()) {
                String h = md5(f);
                if (h == null) continue;
                List<File> g = byHash.get(h);
                if (g == null) {
                    g = new ArrayList<>();
                    byHash.put(h, g);
                }
                g.add(f);
            }
            for (List<File> same : byHash.values()) {
                if (same.size() < 2) continue;
                File keep = same.get(0);
                for (File f : same) {
                    boolean fCam = f.getAbsolutePath().toLowerCase(Locale.ROOT).contains("/dcim/camera/");
                    boolean kCam = keep.getAbsolutePath().toLowerCase(Locale.ROOT).contains("/dcim/camera/");
                    if ((fCam && !kCam) || (fCam == kCam && f.lastModified() < keep.lastModified())) keep = f;
                }
                for (File f : same) if (f != keep) dups.add(f, e.getKey());
            }
        }

        for (Category c : new Category[]{apk, temp, thumbs, empty, whatsapp, downloads, shots, dups, large}) {
            if (!c.files.isEmpty()) result.categories.add(c);
        }
        return result;
    }

    /** Deletes everything selected. Returns bytes freed. */
    static long clean(Context ctx, Result r) {
        long freed = 0;
        List<String> paths = new ArrayList<>();
        for (Category c : r.categories) {
            if (!c.checked) continue;
            for (int i = 0; i < c.files.size(); i++) {
                File f = c.files.get(i);
                if (c.excluded.contains(f)) continue;
                if (c.key.equals("empty")) {
                    String[] l = f.list();
                    if (l != null && l.length == 0) f.delete();
                    continue;
                }
                long len = c.sizes.get(i);
                if (f.exists() && f.delete()) {
                    freed += len;
                    paths.add(f.getAbsolutePath());
                }
            }
        }
        if (!paths.isEmpty()) {
            try {
                MediaScannerConnection.scanFile(ctx, paths.toArray(new String[0]), null, null);
            } catch (Exception ignored) {
            }
        }
        return freed;
    }

    static String rel(String rootPath, File f) {
        String p = f.getAbsolutePath();
        if (p.length() <= rootPath.length()) return "";
        return p.substring(rootPath.length() + 1).toLowerCase(Locale.ROOT);
    }

    private static String md5(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
