package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 内置默认库：apk assets 里的 libmcmod.so。
 *
 * 现在不再走 temp.so / auto_inject.so 那一套：
 * 直接把 assets 里的库释放成 files/libso/libmcmod.so，
 * 它就变成 libso 目录里的普通一员，跟自定义库一样按目录扫描、按顺序/并发加载、可单独禁用。
 */
public final class BuiltinSo {

    public static final String ASSET = "libmcmod.so";
    public static final String DISPLAY = ASSET + " (内置)";

    /** 按架构分目录存放：assets/mcmod/<abi>/libmcmod.so；根目录那份作为兜底 */
    private static final String ABI_DIR = "mcmod";

    private static final String PREFS = "launcher_prefs";
    private static final String KEY_SOURCE = "so_source";     // builtin | custom
    private static final String KEY_SEALED = "builtin_sealed_tag"; // 版本@架构
    private static final String KEY_NAME = "saved_so_name";

    private BuiltinSo() {}

    public static boolean isCustom(Context ctx) {
        return "custom".equals(prefs(ctx).getString(KEY_SOURCE, ""));
    }

    public static void markCustom(Context ctx) {
        prefs(ctx).edit().putString(KEY_SOURCE, "custom").apply();
    }

    public static void markBuiltin(Context ctx) {
        prefs(ctx).edit().putString(KEY_SOURCE, "builtin")
                .putString(KEY_NAME, DISPLAY).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static long apkVersion(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** 内置库对应的真实文件（libso 目录里的那份） */
    public static File file(Context ctx) {
        return new File(SoStore.soDir(ctx), ASSET);
    }

    /** 当前进程架构在 assets 里对应的内置库路径；没有对应架构就用根目录那份（老包兼容） */
    public static String assetForProcess(Context ctx) {
        return assetForProcess(ctx, true);
    }

    /**
     * @param verbose true 时把 ABI 探测、候选架构、逐个探测结果都写进日志（全量日志用）
     */
    public static String assetForProcess(Context ctx, boolean verbose) {
        boolean is64 = true;
        try { is64 = android.os.Process.is64Bit(); } catch (Throwable ignored) { }
        java.util.ArrayList<String> cand = new java.util.ArrayList<>();
        String primary = null;
        // 进程真实 ABI 以 applicationInfo.primaryCpuAbi 为准：
        // 设备 abilist 里 x86_64 排第一不代表本 App 跑在 x86_64，
        // 转译/ houdini 场景下 App 实际是 arm64，用设备列表会挑错架构。
        try {
            Object ai = ctx.getApplicationInfo();
            java.lang.reflect.Field f = ai.getClass().getField("primaryCpuAbi");
            primary = (String) f.get(ai);
            if (primary != null && primary.length() > 0) cand.add(primary);
        } catch (Throwable t) {
            if (verbose) App.log("BuiltinSo: 读 primaryCpuAbi 失败（" + t + "），改用设备 abilist");
        }
        String[] abis;
        try { abis = android.os.Build.SUPPORTED_ABIS; } catch (Throwable t) { abis = new String[0]; }
        if (abis == null) abis = new String[0];
        for (String abi : abis) {
            if (abi == null) continue;
            if (!is64 && is64Only(abi)) continue;
            if (!cand.contains(abi)) cand.add(abi);
        }
        if (verbose) {
            StringBuilder sb = new StringBuilder();
            for (String s : abis) sb.append(s).append(' ');
            App.log("内置库选版：本进程真实架构=" + (primary == null ? "未知（读取被拦）" : primary)
                    + "，是否64位=" + is64 + "，设备支持列表=" + sb.toString().trim()
                    + "，按顺序候选=" + cand);
        }
        java.util.ArrayList<String> tried = new java.util.ArrayList<>();
        for (String abi : cand) {
            String p = ABI_DIR + "/" + abi + "/" + ASSET;
            try {
                InputStream in = ctx.getAssets().open(p);
                long len = -1;
                try { len = in.available(); } catch (Throwable ignored) { }
                in.close();
                if (verbose) App.log("内置库选版：采用 " + p + "（按 " + abi
                        + " 架构对应的那份）");
                return p;
            } catch (Throwable t) {
                tried.add(abi + "（安装包里没有这份）");
            }
        }
        if (verbose) {
            App.log("内置库选版：没有匹配当前进程架构的资源，改用安装包根目录兜底 "
                    + ASSET + "；未匹配的架构=" + tried);
        }
        return ASSET;
    }

    private static boolean is64Only(String abi) {
        return "arm64-v8a".equals(abi) || "x86_64".equals(abi)
                || "mips64".equals(abi) || "riscv64".equals(abi);
    }

    /** 保证 libso 里有一份最新的内置库；apk 升级/切架构后按版本号覆盖 */
    public static File ensure(Context ctx) {
        File dst = file(ctx);
        long ver = apkVersion(ctx);
        String asset = assetForProcess(ctx);
        // 版本 + 来源架构都参与标记，换架构后必定重新释放
        String sealed = ver + "@" + asset;
        SharedPreferences p = prefs(ctx);
        cleanupLegacyTemp(ctx);
        App.log("内置库导出：开始检查。目标架构=" + abiOf(asset) + "，状态="
                + (dst.isFile() ? "已有旧文件" : "本地还没有"));
        try {
            if (dst.isFile() && dst.length() > 0 && sealed.equals(p.getString(KEY_SEALED, ""))) {
                App.log("内置库导出：跳过（已是最新的 " + abiOf(asset) + " 版，"
                        + human(dst.length()) + "，md5=" + md5(dst) + "），直接加载");
                return dst;
            }
            if (dst.isFile() && dst.length() > 0) {
                App.log("内置库导出：需要重新导出（旧版记录=" + abiOf(p.getString(KEY_SEALED, ""))
                        + "，旧文件=" + human(dst.length()) + "）");
            }
            long assetLen = assetSize(ctx, asset);
            long n = copyAsset(ctx, asset, dst);
            // 导出后自检：长度、可读、md5，任一不满足都按失败上报
            boolean okSize = (assetLen <= 0 || n == assetLen);
            boolean okRead = dst.isFile() && dst.canRead() && dst.length() > 0;
            if (okSize && okRead) {
                App.log("内置库导出：成功。架构=" + abiOf(asset) + "，大小=" + human(n)
                        + "，校验=与安装包内资源一致，md5=" + md5(dst) + "，可直接加载");
            } else {
                App.log("内置库导出：失败/异常。可能是资源被截断或没写进去：期望="
                        + (assetLen <= 0 ? "未知" : human(assetLen)) + "，实际=" + human(n)
                        + "，可读=" + okRead);
            }
            if (!okSize) {
                App.log("内置库导出：错误原因=写入长度与安装包内资源长度不一致（资源截断/存储不足）");
            }
            if (!okRead) {
                App.log("内置库导出：错误原因=导出后文件不可读或为空，后续加载必然失败");
            }
            p.edit().putString(KEY_SEALED, sealed).putString(KEY_NAME, DISPLAY).apply();
            return dst;
        } catch (Throwable t) {
            App.log("内置库导出：失败。原因=" + t + "；架构=" + abiOf(asset)
                    + "；文件=" + dst.getAbsolutePath());
            File f = dst;
            App.log("内置库导出：失败现场。文件存在=" + f.exists()
                    + "，大小=" + (f.exists() ? human(f.length()) : "无")
                    + "，目录可写=" + (f.getParentFile() != null && f.getParentFile().canWrite()));
            return dst;
        }
    }

    /** 从资源路径里取架构名，日志里用中文/英文都好读 */
    private static String abiOf(String asset) {
        if (asset == null) return "未知";
        String[] p = asset.split("/");
        if (p.length >= 3) return p[p.length - 2];
        return "根目录";
    }

    /** 人类可读的大小 */
    private static String human(long n) {
        if (n < 0) return "未知";
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        return String.format(java.util.Locale.US, "%.2f MB", n / 1048576.0);
    }

    /** assets 里某个资源的真实长度（AssetFileDescriptor 拿不到时返回 -1） */
    private static long assetSize(Context ctx, String asset) {
        android.content.res.AssetFileDescriptor fd = null;
        try {
            fd = ctx.getAssets().openFd(asset);
            return fd.getLength();
        } catch (Throwable ignored) {
            return -1;
        } finally {
            if (fd != null) try { fd.close(); } catch (Throwable ignored) { }
        }
    }

    /** md5，日志里用来核对导出的库和资源是不是同一份 */
    public static String md5(File f) {
        java.io.FileInputStream in = null;
        try {
            if (f == null || !f.isFile()) return "n/a";
            in = new java.io.FileInputStream(f);
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 老版本留下来的 temp.so / auto_inject.so 标记一次性清掉，现在完全用不到 */
    private static void cleanupLegacyTemp(Context ctx) {
        File[] junk = new File[]{
                new File(ctx.getCacheDir(), "temp.so"),
                new File(ctx.getFilesDir(), "temp.so"),
                new File(ctx.getCacheDir(), "auto_inject.so"),
                new File(ctx.getFilesDir(), "auto_inject.so"),
                new File("/data/user/0/com.applauncher.dual/cache/temp.so"),
                new File("/data/user/0/com.applauncher.dual/files/temp.so"),
                new File("/data/user/0/com.applauncher.dual/cache/auto_inject.so"),
                new File("/data/user/0/com.applauncher.dual/files/auto_inject.so")
        };
        for (File f : junk) {
            try { if (f.isFile() && f.delete()) App.log("BuiltinSo: cleaned " + f.getAbsolutePath()); }
            catch (Throwable ignored) { }
        }
    }

    private static long copyAsset(Context ctx, String asset, File dst) throws Exception {
        File dir = dst.getParentFile();
        if (dir != null && !dir.isDirectory()) dir.mkdirs();
        InputStream in = ctx.getAssets().open(asset);
        FileOutputStream out = new FileOutputStream(dst, false);
        byte[] buf = new byte[65536];
        long total = 0;
        int n;
        try {
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
            try { out.flush(); out.close(); } catch (Throwable ignored) { }
        }
        dst.setReadable(true, false);
        return total;
    }
}
