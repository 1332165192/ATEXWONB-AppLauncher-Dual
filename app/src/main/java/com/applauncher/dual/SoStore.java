package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * 动态库管理（v2）：目录即清单。
 *
 * 所有库统一放在 /data/user/0/com.applauncher.dual/files/libso/ 下，
 * 文件名就是显示名（只要求后缀 .so，前缀随意）。列表 = 扫这个目录，
 * 所以你往里面丢 / 删文件，界面跟着变，不用维护任何清单文件。
 *
 * 启用状态按文件名记在 prefs（so_disabled 字符串集合），加载顺序记在 so_order。
 */
public final class SoStore {

    public static final int MAX = 20;
    private static final String HOST_PKG = "com.applauncher.dual";
    public static final String DIR_NAME = "libso";
    private static final String KEY_DISABLED = "so_disabled";
    private static final String KEY_ORDER = "so_order";
    private static final String PREFS = "launcher_prefs";

    /** 老版本（files/so + so_list.txt）迁移用 */
    private static final String LEGACY_DIR = "so";
    private static final String LEGACY_MANIFEST = "so_list.txt";

    public static class Entry {
        public String name;      // 显示名 = 文件名
        public String file;      // libso 下的文件名
        public boolean enabled = true;
        public long size;

        public Entry(String n, String f) { name = n; file = f; }

        public boolean isBuiltin() { return file != null && file.equals(BuiltinSo.ASSET); }

        public String absPath(Context ctx) {
            File f = new File(soDir(ctx), file);
            if (f.isFile()) return f.getAbsolutePath();
            File hard = hostDir();
            return hard != null ? new File(hard, file).getAbsolutePath() : f.getAbsolutePath();
        }
    }

    private SoStore() { }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 宿主进程里能访问到的真实目录（guest 进程 ctx 目录可能不同，所以再兜底硬编码路径） */
    public static File soDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), DIR_NAME);
        if (d.isDirectory()) return d;
        File hard = hostDir();
        if (hard != null) return hard;
        d.mkdirs();
        return d;
    }

    private static File hostDir() {
        File a = new File("/data/user/0/" + HOST_PKG + "/files/" + DIR_NAME);
        if (a.isDirectory()) return a;
        File b = new File("/data/data/" + HOST_PKG + "/files/" + DIR_NAME);
        if (b.isDirectory()) return b;
        return null;
    }

    /** 目录里所有 .so（按用户排序优先，其余按文件名） */
    public static List<Entry> list(Context ctx) {
        List<Entry> out = new ArrayList<>();
        File d = soDir(ctx);
        File[] fs = d.listFiles();
        if (fs == null) return out;
        List<String> order = splitOrder(prefs(ctx).getString(KEY_ORDER, ""));
        HashSet<String> disabled = new HashSet<>(prefs(ctx).getStringSet(KEY_DISABLED,
                new HashSet<String>()));
        List<Entry> found = new ArrayList<>();
        for (File f : fs) {
            if (f == null || !f.isFile()) continue;
            String n = f.getName();
            if (!n.toLowerCase(Locale.US).endsWith(".so")) continue;
            Entry e = new Entry(n, n);
            e.size = f.length();
            e.enabled = !disabled.contains(n);
            found.add(e);
        }
        // 按保存的顺序排，不在顺序里的按名字排到最后
        List<Entry> ordered = new ArrayList<>();
        for (String s : order) {
            for (Entry e : found) if (e.file.equals(s)) ordered.add(e);
        }
        found.removeAll(ordered);
        java.util.Collections.sort(found, (a, b) -> a.name.compareToIgnoreCase(b.name));
        ordered.addAll(found);
        if (ordered.size() != order.size()) saveOrder(ctx, ordered);
        return ordered;
    }

    private static List<String> splitOrder(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String p : s.split("\n")) if (!p.trim().isEmpty()) out.add(p.trim());
        return out;
    }

    private static void saveOrder(Context ctx, List<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) sb.append(e.file).append('\n');
        prefs(ctx).edit().putString(KEY_ORDER, sb.toString()).apply();
    }

    /** 单独启用/禁用（按文件名） */
    public static void setEnabled(Context ctx, int idx, boolean enabled) {
        List<Entry> cur = list(ctx);
        if (idx < 0 || idx >= cur.size()) return;
        Entry e = cur.get(idx);
        HashSet<String> disabled = new HashSet<>(prefs(ctx).getStringSet(KEY_DISABLED,
                new HashSet<String>()));
        if (enabled) disabled.remove(e.file); else disabled.add(e.file);
        prefs(ctx).edit().putStringSet(KEY_DISABLED, disabled).apply();
        e.enabled = enabled;
        App.log("SoStore: " + e.file + " enabled=" + enabled);
    }

    public static void save(Context ctx, List<Entry> entries) { saveOrder(ctx, entries); }

    public static File manifestFile(Context ctx) { return new File(soDir(ctx), ".order"); }

    /** 从路径导入；返回落地的文件名，失败返回 null */
    public static String add(Context ctx, String srcPath, String displayName) {
        File src = new File(srcPath);
        if (!src.isFile() || !src.canRead()) return null;
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            String f = doAdd(ctx, in, displayName);
            in.close();
            return f;
        } catch (Throwable t) {
            App.log("SoStore.add FAILED " + srcPath, t);
            return null;
        }
    }

    /** 从系统文件选择器返回的 uri 导入 */
    public static String addFromUri(Context ctx, android.net.Uri uri, String displayName) {
        try {
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            String f = doAdd(ctx, in, displayName);
            in.close();
            return f;
        } catch (Throwable t) {
            App.log("SoStore.addFromUri FAILED " + uri, t);
            return null;
        }
    }

    private static String doAdd(Context ctx, InputStream in, String displayName) throws Exception {
        File dir = soDir(ctx);
        if (list(ctx).size() >= MAX) throw new Exception("已满 " + MAX + " 个");
        String safe = sanitize(displayName);
        if (!safe.toLowerCase(Locale.US).endsWith(".so")) safe = safe + ".so";
        String fileName = safe;
        if (new File(dir, fileName).exists()) {
            String base = safe.substring(0, safe.length() - 3);
            int i = 1;
            while (new File(dir, base + "(" + i + ").so").exists()) i++;
            fileName = base + "(" + i + ").so";
        }
        File target = new File(dir, fileName);
        FileOutputStream out = new FileOutputStream(target, false);
        byte[] buf = new byte[65536];
        int n; long total = 0;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        out.flush(); out.close();
        target.setReadable(true, false);
        App.log("SoStore.doAdd " + displayName + " -> " + target.getAbsolutePath() + " (" + total + " bytes)");
        return fileName;
    }

    private static String sanitize(String s) {
        if (s == null || s.isEmpty()) return "lib.so";
        return s.replace('/', '_').replace('\\', '_').replace('\n', '_').trim();
    }

    public static void remove(Context ctx, int idx) {
        List<Entry> cur = list(ctx);
        if (idx < 0 || idx >= cur.size()) return;
        Entry e = cur.remove(idx);
        File f = new File(soDir(ctx), e.file);
        App.log("SoStore.remove " + e.name + " delete=" + (f.exists() ? f.delete() : true));
        HashSet<String> disabled = new HashSet<>(prefs(ctx).getStringSet(KEY_DISABLED,
                new HashSet<String>()));
        disabled.remove(e.file);
        prefs(ctx).edit().putStringSet(KEY_DISABLED, disabled).apply();
        saveOrder(ctx, cur);
    }

    public static void move(Context ctx, int from, int to) {
        List<Entry> cur = list(ctx);
        if (from < 0 || from >= cur.size() || to < 0 || to >= cur.size() || from == to) return;
        cur.add(to, cur.remove(from));
        saveOrder(ctx, cur);
    }

    public static void clearAll(Context ctx) {
        List<Entry> cur = list(ctx);
        for (Entry e : cur) {
            try { new File(soDir(ctx), e.file).delete(); } catch (Throwable ignored) { }
        }
        prefs(ctx).edit().remove(KEY_DISABLED).remove(KEY_ORDER).apply();
    }

    /**
     * 老版本迁移：把 files/so/*.so 按 so_list.txt 顺序复制进 libso/（不删原文件）。
     * 只跑一次，用 pref so_migrated_v2 标记。
     */
    public static void migrateLegacy(Context ctx) {
        if (prefs(ctx).getBoolean("so_migrated_v2", false)) return;
        try {
            File old = new File(ctx.getFilesDir(), LEGACY_DIR);
            File manifest = new File(ctx.getFilesDir(), LEGACY_MANIFEST);
            List<String> names = new ArrayList<>();
            if (manifest.isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(manifest));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    String[] p = line.split("\\|", -1);
                    String f = p.length > 1 ? p[1] : p[0];
                    if (f.startsWith("#")) continue;      // 旧的内置占位
                    names.add(f);
                }
                r.close();
            }
            if (old.isDirectory()) {
                File[] fs = old.listFiles();
                if (fs != null) for (File f : fs) {
                    if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".so")
                            && !names.contains(f.getName())) names.add(f.getName());
                }
            }
            int copied = 0;
            for (String n : names) {
                File src = new File(old, n);
                if (!src.isFile()) continue;
                File dst = new File(soDir(ctx), sanitize(n));
                if (dst.exists()) continue;
                java.io.FileInputStream in = new java.io.FileInputStream(src);
                FileOutputStream out = new FileOutputStream(dst, false);
                byte[] buf = new byte[65536];
                int c;
                while ((c = in.read(buf)) > 0) out.write(buf, 0, c);
                out.flush(); out.close(); in.close();
                dst.setReadable(true, false);
                copied++;
            }
            prefs(ctx).edit().putBoolean("so_migrated_v2", true).apply();
            App.log("SoStore.migrateLegacy copied=" + copied);
        } catch (Throwable t) {
            App.log("SoStore.migrateLegacy failed", t);
        }
    }
}
