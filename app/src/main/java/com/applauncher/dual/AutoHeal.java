package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 自动修复（自愈）：目标 App 在「注入」下崩溃时，自动识别崩溃特征、自动降级注入级别、
 * 自动重启，并把结果记成该包名的启动档案，下次直接按档案启动，不用再手动折腾。
 *
 * 级别（level，数字越大注入越少）：
 *   0 = 完整注入：LSP/Xposed 模块 + files/libso 里的 native 库全都加载
 *   1 = 不加载 LSP 模块（只加载 native 库）    —— 对付 npatch/Vector 与第三方 inline hook 打架
 *   2 = 不加载 native 库（只加载 LSP 模块）    —— 对付 libmcmod 之类的库把进程弄崩
 *   3 = 纯净启动：两个都不加载
 *
 * 判定依据只有两样，不猜：
 *   1) 启动后记录的一批 guest 进程 pid，有没有在观察窗口内消失；
 *   2) cache/log/log.txt 里在启动之后有没有 Fatal signal / FATAL EXCEPTION，
 *      且 pid 对得上这批 guest 进程，或 Process: 就是目标包名。
 * 崩了就按特征挑「降一级」，重启一次；全降到底还崩，就判定为分身框架本身不兼容，不再重试。
 */
public final class AutoHeal {

    public static final int LVL_FULL = 0;
    public static final int LVL_NO_MODULES = 1;
    public static final int LVL_NO_SO = 2;
    public static final int LVL_PURE = 3;

    private static final String P = "launcher_prefs";
    private static final String K_PKGS = "ah_pkgs";
    private static final String K_NOW_NO_SO = "ah_now_no_so";
    private static final String K_NOW_NO_MOD = "ah_now_no_mod";

    private static final String K_LVL = "ah_level_";
    private static final String K_REASON = "ah_reason_";
    private static final String K_SIG = "ah_sig_";
    private static final String K_OK = "ah_ok_";
    private static final String K_FAIL = "ah_fail_";
    private static final String K_TS = "ah_ts_";

    public static final String SIG_NATIVE_HOOK = "native_hook_conflict";
    public static final String SIG_NATIVE_OTHER = "native_crash";
    public static final String SIG_JAVA_MODULE = "java_module_crash";
    public static final String SIG_JAVA_APP = "java_app_crash";
    public static final String SIG_LINK = "link_error";

    private AutoHeal() { }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    // ================= 档案读写 =================

    /** 已知会崩的应用：第一次跑到时直接按经验档案启动，省一次崩溃 */
    private static final String[][] SEED = {
            // 包名, 级别, 特征, 原因
            {"com.ss.android.ugc.aweme", "1", SIG_NATIVE_HOOK,
                    "内置档案：npatch 注入与抖音自带 bytehook/shadowhook 冲突（:safemode_track SIGSEGV SEGV_ACCERR）"},
            {"com.ss.android.ugc.aweme.lite", "1", SIG_NATIVE_HOOK, "内置档案：同抖音，bytehook 冲突"},
            {"com.ss.android.ugc.live", "1", SIG_NATIVE_HOOK, "内置档案：同抖音系，bytehook 冲突"},
    };

    private static void seedIfNeeded(Context c, String pkg) {
        if (pkg == null) return;
        SharedPreferences p = sp(c);
        if (p.contains(K_LVL + pkg)) return;
        for (String[] s : SEED) {
            if (!s[0].equals(pkg)) continue;
            p.edit().putInt(K_LVL + pkg, Integer.parseInt(s[1]))
                    .putString(K_REASON + pkg, s[3])
                    .putString(K_SIG + pkg, s[2])
                    .putLong(K_TS + pkg, System.currentTimeMillis())
                    .putStringSet(K_PKGS, withPkg(p, pkg))
                    .apply();
            App.log("AutoHeal: seed profile pkg=" + pkg + " level=" + s[1]);
            return;
        }
    }

    public static int level(Context c, String pkg) {
        if (pkg == null) return LVL_FULL;
        seedIfNeeded(c, pkg);
        return sp(c).getInt(K_LVL + pkg, LVL_FULL);
    }

    public static String reason(Context c, String pkg) {
        if (pkg == null) return "";
        seedIfNeeded(c, pkg);
        return sp(c).getString(K_REASON + pkg, "");
    }

    public static boolean allowModules(Context c, String pkg) {
        int l = level(c, pkg);
        return l == LVL_FULL || l == LVL_NO_SO;
    }

    public static boolean allowSo(Context c, String pkg) {
        int l = level(c, pkg);
        return l == LVL_FULL || l == LVL_NO_MODULES;
    }

    public static String describe(int l) {
        switch (l) {
            case LVL_NO_MODULES: return "不加载 LSP 模块";
            case LVL_NO_SO: return "不加载 native 库";
            case LVL_PURE: return "纯净启动（都不加载）";
            default: return "完整注入";
        }
    }

    /** 每次启动前，把「本次该不该注入」落到 pref 里，给 guest 进程里的 SoModule/SoBootstrap 读 */
    public static void beginLaunch(Context c, String pkg) {
        boolean mods = allowModules(c, pkg);
        boolean so = allowSo(c, pkg);
        sp(c).edit().putBoolean(K_NOW_NO_MOD, !mods)
                .putBoolean(K_NOW_NO_SO, !so).apply();
        App.log("AutoHeal: beginLaunch pkg=" + pkg + " level=" + level(c, pkg)
                + " modules=" + mods + " so=" + so);
    }

    /** guest 侧：本次启动是否禁止加载 native 库 */
    public static boolean nowNoSo(Context c) {
        try { return sp(c).getBoolean(K_NOW_NO_SO, false); } catch (Throwable t) { return false; }
    }

    public static boolean nowNoModules(Context c) {
        try { return sp(c).getBoolean(K_NOW_NO_MOD, false); } catch (Throwable t) { return false; }
    }

    // ================= 崩溃识别 =================

    public static final class Crash {
        public final String sig;      // 见 SIG_*
        public final String detail;   // 一行证据，写日志/给用户看
        public final int pid;
        Crash(String s, String d, int p) { sig = s; detail = d; pid = p; }
        @Override public String toString() { return sig + " " + detail; }
    }

    /**
     * 扫 log.txt 尾部，找「本次启动之后」的崩溃。
     *
     * @param pids 启动后记录的 guest 进程 pid（可以空，但空就没法按 pid 对齐）
     */
    public static Crash scanCrash(Context c, String pkg, long sinceMs, Set<Integer> pids) {
        String tail = tailOf(LogStore.currentLogTxt(c), 400 * 1024);
        if (tail == null || tail.isEmpty()) return null;

        // 只保留 sinceMs 之后的行（logcat 行首是 "12-02 01:59:52.315"，没有年份，只能按当天算）
        String since = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new java.util.Date(sinceMs));

        String[] lines = tail.split("\n");
        List<Integer> crashLine = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            if (!ln.contains("Fatal signal") && !ln.contains("FATAL EXCEPTION")
                    && !ln.contains("E AndroidRuntime: Process:")) continue;
            if (ln.length() > 12 && ln.substring(0, Math.min(12, ln.length())).compareTo(since) < 0) continue;
            crashLine.add(i);
        }
        if (crashLine.isEmpty()) return null;

        for (int idx : crashLine) {
            // 取崩溃行前后各 40 行做证据窗口
            int from = Math.max(0, idx - 40), to = Math.min(lines.length, idx + 40);
            StringBuilder w = new StringBuilder();
            for (int i = from; i < to; i++) w.append(lines[i]).append('\n');
            String block = w.toString();
            String first = lines[idx];

            int pid = pidIn(first);
            boolean pidMatch = pid > 0 && pids != null && pids.contains(pid);
            boolean pkgMatch = block.contains("Process: " + pkg) || block.contains(pkg + ":")
                    || first.contains("(" + pkg + ")");

            if (!pidMatch && !pkgMatch && pids != null && !pids.isEmpty()) continue;

            if (first.contains("Fatal signal")) {
                String low = block.toLowerCase(Locale.ROOT);
                String sig = SIG_NATIVE_OTHER;
                String hit = "";
                if (low.contains("shadowhook") || low.contains("libshadowhook.so")) hit = "shadowhook";
                else if (low.contains("bytehook") || low.contains("libbytehook.so")) hit = "bytehook";
                else if (low.contains("npth") || low.contains("npatch")) hit = "npatch";
                else if (low.contains("libmcmod")) hit = "libmcmod";
                else if (low.contains("sandhook") || low.contains("libvbox") || low.contains("lib6.so")) hit = "va-hook";
                else if (low.contains("dobby") || low.contains("substrate")) hit = "dobby";
                if (!hit.isEmpty() || first.contains("SEGV_ACCERR")) {
                    sig = SIG_NATIVE_HOOK;
                    if (hit.isEmpty()) hit = "SEGV_ACCERR";
                }
                return new Crash(sig, oneLine(first) + " [" + hit + "]", pid);
            }
            if (block.contains("FATAL EXCEPTION") || block.contains("E AndroidRuntime")) {
                String low = block.toLowerCase(Locale.ROOT);
                boolean moduleish = low.contains("xposed") || low.contains("lsposed")
                        || low.contains("de.robv.android.xposed") || low.contains("npatch")
                        || low.contains("com.test.newmod") || low.contains("com.test.oldmod");
                return new Crash(moduleish ? SIG_JAVA_MODULE : SIG_JAVA_APP, oneLine(first), pid);
            }
        }
        return null;
    }

    /** 找不到崩溃行时的补充判定：native 库加载失败 */
    public static Crash scanLinkError(Context c, String pkg, long sinceMs) {
        String tail = tailOf(LogStore.currentLogTxt(c), 120 * 1024);
        if (tail == null) return null;
        String low = tail.toLowerCase(Locale.ROOT);
        if (low.contains("dlopen failed") || low.contains("unsatisfiedlinkerror")
                || low.contains("library \"" + pkg + "/") || low.contains("couldn't find \"lib")) {
            return new Crash(SIG_LINK, "dlopen failed / UnsatisfiedLinkError", 0);
        }
        return null;
    }

    private static int pidIn(String line) {
        try {
            int i = line.indexOf("pid ");
            if (i < 0) i = line.indexOf("PID: ");
            if (i < 0) return -1;
            int j = i + (line.startsWith("PID", i) ? 5 : 4);
            StringBuilder sb = new StringBuilder();
            while (j < line.length() && Character.isDigit(line.charAt(j)) && sb.length() < 7) sb.append(line.charAt(j++));
            return sb.length() == 0 ? -1 : Integer.parseInt(sb.toString());
        } catch (Throwable t) { return -1; }
    }

    private static String oneLine(String s) {
        s = s == null ? "" : s.trim();
        return s.length() > 220 ? s.substring(0, 220) + "…" : s;
    }

    /** 读文件末尾 maxBytes（log.txt 可能十几 MB，不能整个读进来） */
    private static String tailOf(File f, int maxBytes) {
        if (f == null || !f.isFile() || f.length() <= 0) return null;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            String s = new String(b, "UTF-8");
            if (start > 0) {                 // 丢掉被截断的第一行
                int nl = s.indexOf('\n');
                if (nl > 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (Throwable t) {
            App.log("AutoHeal: 读 log 尾部失败", t);
            return null;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) { }
        }
    }

    // ================= 修复决策 =================

    /** 崩溃后要降到哪一级；返回 -1 表示「已经降到最底，别再重启了」 */
    public static int nextLevel(int cur, String sig) {
        if (cur >= LVL_PURE) return -1;
        // 第一次就按特征直接跳到最可能有效的那一级，少崩一轮
        if (cur == LVL_FULL) {
            if (SIG_NATIVE_HOOK.equals(sig)) return LVL_NO_MODULES;   // 先摘掉 npatch 这类 native 注入框架
            if (SIG_NATIVE_OTHER.equals(sig) || SIG_LINK.equals(sig)) return LVL_NO_SO; // 先摘掉我们的库
        }
        return cur + 1;
    }

    public static void recordFix(Context c, String pkg, int newLevel, String sig, String detail) {
        SharedPreferences p = sp(c);
        int fail = p.getInt(K_FAIL + pkg, 0) + 1;
        p.edit().putInt(K_LVL + pkg, newLevel)
                .putString(K_SIG + pkg, sig == null ? "unknown" : sig)
                .putString(K_REASON + pkg, oneLine(detail))
                .putLong(K_TS + pkg, System.currentTimeMillis())
                .putInt(K_FAIL + pkg, fail)
                .putInt(K_OK + pkg, 0)
                .putStringSet(K_PKGS, withPkg(p, pkg))
                .apply();
        App.log("AutoHeal: recordFix pkg=" + pkg + " -> level=" + newLevel
                + " (" + describe(newLevel) + ") sig=" + sig + " fail=" + fail + " reason=" + detail);
        InjectLog.w(c, "AutoHeal: " + pkg + " 崩溃特征=" + sig + "，自动降级为「"
                + describe(newLevel) + "」并重启");
    }

    public static void recordOk(Context c, String pkg) {
        SharedPreferences p = sp(c);
        p.edit().putInt(K_OK + pkg, p.getInt(K_OK + pkg, 0) + 1).apply();
    }

    public static void reset(Context c, String pkg) {
        SharedPreferences p = sp(c);
        p.edit().remove(K_LVL + pkg).remove(K_REASON + pkg).remove(K_SIG + pkg)
                .remove(K_FAIL + pkg).remove(K_OK + pkg).remove(K_TS + pkg).apply();
        App.log("AutoHeal: reset profile pkg=" + pkg + " -> 完整注入");
    }

    public static void resetAll(Context c) {
        SharedPreferences p = sp(c);
        Set<String> pkgs = new HashSet<>(p.getStringSet(K_PKGS, new HashSet<String>()));
        SharedPreferences.Editor e = p.edit();
        for (String pkg : pkgs) {
            e.remove(K_LVL + pkg).remove(K_REASON + pkg).remove(K_SIG + pkg)
                    .remove(K_FAIL + pkg).remove(K_OK + pkg).remove(K_TS + pkg);
        }
        e.apply();
        App.log("AutoHeal: resetAll n=" + pkgs.size());
    }

    public static final class Profile {
        public String pkg;
        public int level;
        public int ok;
        public int fail;
        public String sig;
        public String reason;
        @Override public String toString() {
            return pkg + "\n    级别：" + describe(level) + "（L" + level + "）"
                    + "\n    特征：" + (sig == null ? "-" : sig)
                    + "   成功 " + ok + " 次 / 修复 " + fail + " 次"
                    + (reason == null || reason.isEmpty() ? "" : "\n    原因：" + reason);
        }
    }

    public static List<Profile> all(Context c) {
        List<Profile> out = new ArrayList<>();
        SharedPreferences p = sp(c);
        Set<String> pkgs = new LinkedHashSet<>(p.getStringSet(K_PKGS, new HashSet<String>()));
        for (String pkg : pkgs) {
            if (!p.contains(K_LVL + pkg)) continue;
            Profile pr = new Profile();
            pr.pkg = pkg;
            pr.level = p.getInt(K_LVL + pkg, 0);
            pr.ok = p.getInt(K_OK + pkg, 0);
            pr.fail = p.getInt(K_FAIL + pkg, 0);
            pr.sig = p.getString(K_SIG + pkg, null);
            pr.reason = p.getString(K_REASON + pkg, null);
            out.add(pr);
        }
        return out;
    }

    private static Set<String> withPkg(SharedPreferences p, String pkg) {
        Set<String> s = new HashSet<>(p.getStringSet(K_PKGS, new HashSet<String>()));
        s.add(pkg);
        return s;
    }
}
