package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

import java.io.File;

/**
 * 日志统一放 cache/log（用户在系统设置里「清除缓存」就能一并清掉，不占数据空间）。
 *
 * 但 AAR 里的 logcat -f 是自己拼 files/log.txt 的，改不了字节码，所以在 files/log.txt
 * 放一个指向 cache/log/log.txt 的软链接：logcat 照原样往 files/log.txt 写，
 * 实际内容落进 cache/log/log.txt，导出/清理/界面 tail 全部只认 cache/log。
 */
public final class LogStore {

    private LogStore() { }

    /** cache/log，没有就建 */
    public static File dir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "log");
        if (!d.isDirectory()) {
            File parent = d.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            d.mkdirs();
        }
        return d;
    }

    public static File logTxt(Context ctx) {
        dir(ctx);
        return new File(new File(ctx.getCacheDir(), "log"), "log.txt");
    }

    public static File injectLog(Context ctx) {
        dir(ctx);
        return new File(new File(ctx.getCacheDir(), "log"), "inject.log");
    }

    /** maps 快照：cache/log/<包名>.txt */
    public static File mapsFile(Context ctx, String pkg) {
        dir(ctx);
        return new File(new File(ctx.getCacheDir(), "log"), pkg + ".txt");
    }

    /**
     * 让 files/log.txt 变成指向 cache/log/log.txt 的软链接（幂等）。
     * 软链接建不起来也不影响功能，只是日志仍留在 files/。
     */
    public static void ensure(Context ctx) {
        try {
            File target = logTxt(ctx);
            File link = new File(ctx.getFilesDir(), "log.txt");
            if (isLinked(link, target)) return;
            if (link.exists()) link.delete();
            if (!link.getParentFile().isDirectory()) link.getParentFile().mkdirs();
            // 优先用 libcore 的 symlink（不依赖 /system/bin/ln、不 fork 子进程）
            try {
                android.system.Os.symlink(target.getAbsolutePath(), link.getAbsolutePath());
            } catch (Throwable t1) {
                Process p = Runtime.getRuntime().exec(new String[]{
                        "ln", "-s", target.getAbsolutePath(), link.getAbsolutePath()});
                p.waitFor();
            }
            boolean ok = isLinked(link, target);
            App.log("LogStore: files/log.txt -> cache/log/log.txt 软链接 " + (ok ? "OK" : "失败(继续用 files)"));
        } catch (Throwable t) {
            App.log("LogStore: 建软链接失败（继续用 files/log.txt）", t);
        }
    }

    private static boolean isLinked(File link, File target) {
        try {
            if (!link.exists()) return false;
            return link.getCanonicalPath().equals(target.getCanonicalPath());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前真正在写的 log.txt（软链接没建成就退回 files/log.txt） */
    public static File currentLogTxt(Context ctx) {
        File cached = logTxt(ctx);
        if (cached.exists() && cached.length() > 0) return cached;
        File legacy = new File(ctx.getFilesDir(), "log.txt");
        if (legacy.exists() && legacy.length() > 0) return legacy;
        return cached;
    }

    /** 进程已经跑了几秒（读 /proc/pid/stat 的 starttime + /proc/uptime） */
    public static long procAgeSec(int pid) {
        try {
            String stat = readText(new File("/proc/" + pid + "/stat"), 4096);
            int rp = stat.lastIndexOf(')');
            if (rp < 0) return -1;
            String[] f = stat.substring(rp + 2).trim().split("\\s+");
            // 去掉 comm 后，字段索引：state=0 ... starttime 是第 22 个字段 → 下标 19
            if (f.length < 20) return -1;
            long startTicks = Long.parseLong(f[19]);
            String up = readText(new File("/proc/uptime"), 256).trim();
            String upSec = up.split("\\s+")[0];
            double uptime = Double.parseDouble(upSec);
            long hz = 100;                     // Android 上 CLK_TCK 固定 100
            return (long) (uptime - startTicks / (double) hz);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String readText(File f, int max) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] b = new byte[max];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 抓 /proc/&lt;pid&gt;/maps 落成 cache/log/&lt;包名&gt;.txt。
     * 只有新抓到的内容比旧文件更"全"（行数更多）才覆盖，避免刚启动 1~2 秒抓的稀薄快照
     * 把之前 5 秒后抓的完整快照顶掉。返回写进去的行数，没写返回 -1。
     */
    public static int saveMaps(Context ctx, String pkg, int pid, String tag) {
        File target = mapsFile(ctx, pkg);
        File tmp = new File(dir(ctx), pkg + ".txt.tmp");
        int lines = 0;
        java.io.BufferedReader r = null;
        java.io.BufferedWriter w = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader("/proc/" + pid + "/maps"));
            w = new java.io.BufferedWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(tmp, false), "UTF-8"));
            w.write("# pid=" + pid + " pkg=" + pkg + " dump="
                    + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " (" + tag + ")"
                    + " 进程存活=" + procAgeSec(pid) + "s\n");
            String line;
            while ((line = r.readLine()) != null) {
                w.write(line);
                w.write('\n');
                lines++;
            }
            w.flush();
            w.close();
            w = null;
            r.close();
            r = null;
        } catch (Throwable t) {
            com.carlos.common.App.log("saveMaps: 抓 /proc/" + pid + "/maps 失败", t);
            if (w != null) try { w.close(); } catch (Throwable ignored) { }
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
            tmp.delete();
            return -1;
        }
        int oldLines = countLines(target);
        if (oldLines > lines * 1.15 && oldLines > 2000) {
            com.carlos.common.App.log("saveMaps: 新快照 " + lines + " 行 < 旧的 " + oldLines
                    + " 行，保留旧文件（tag=" + tag + " pid=" + pid + "）");
            tmp.delete();
            return -1;
        }
        if (target.exists() && !target.delete()) {
            com.carlos.common.App.log("saveMaps: 删不掉旧文件 " + target);
            tmp.delete();
            return -1;
        }
        if (!tmp.renameTo(target)) {
            com.carlos.common.App.log("saveMaps: rename 失败 " + tmp + " -> " + target);
            tmp.delete();
            return -1;
        }
        com.carlos.common.App.log("saveMaps: pid=" + pid + " -> " + target.getName()
                + " " + target.length() + "B lines=" + lines + " tag=" + tag);
        return lines;
    }

    private static int countLines(File f) {
        if (!f.isFile() || f.length() == 0) return 0;
        java.io.BufferedReader r = null;
        int n = 0;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader(f));
            while (r.readLine() != null) n++;
        } catch (Throwable t) {
            return 0;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
        return n;
    }
}
