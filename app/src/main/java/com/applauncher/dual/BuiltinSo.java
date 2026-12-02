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
        boolean is64 = true;
        try { is64 = android.os.Process.is64Bit(); } catch (Throwable ignored) { }
        java.util.ArrayList<String> cand = new java.util.ArrayList<>();
        // 进程真实 ABI 以 applicationInfo.primaryCpuAbi 为准：
        // 设备 abilist 里 x86_64 排第一不代表本 App 跑在 x86_64，
        // 转译/ houdini 场景下 App 实际是 arm64，用设备列表会挑错架构。
        try {
            Object ai = ctx.getApplicationInfo();
            java.lang.reflect.Field f = ai.getClass().getField("primaryCpuAbi");
            String primary = (String) f.get(ai);
            if (primary != null && primary.length() > 0) cand.add(primary);
        } catch (Throwable ignored) { }
        String[] abis;
        try { abis = android.os.Build.SUPPORTED_ABIS; } catch (Throwable t) { abis = new String[0]; }
        if (abis == null) abis = new String[0];
        for (String abi : abis) {
            if (abi == null) continue;
            if (!is64 && is64Only(abi)) continue;
            if (!cand.contains(abi)) cand.add(abi);
        }
        for (String abi : cand) {
            String p = ABI_DIR + "/" + abi + "/" + ASSET;
            try {
                InputStream in = ctx.getAssets().open(p);
                in.close();
                return p;
            } catch (Throwable ignored) { }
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
        try {
            if (dst.isFile() && dst.length() > 0 && sealed.equals(p.getString(KEY_SEALED, ""))) {
                return dst;
            }
            long n = copyAsset(ctx, asset, dst);
            p.edit().putString(KEY_SEALED, sealed).putString(KEY_NAME, DISPLAY).apply();
            App.log("BuiltinSo: asset " + asset + " -> " + dst.getAbsolutePath()
                    + " (" + n + " bytes) ver=" + sealed);
            return dst;
        } catch (Throwable t) {
            App.log("BuiltinSo: release FAILED", t);
            return dst;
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
