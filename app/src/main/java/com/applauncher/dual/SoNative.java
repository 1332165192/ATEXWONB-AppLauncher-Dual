package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 动态库加载桥（native）：libsoloader.so
 *
 * open(path, global) 先走 xDL 的 xdl_open（MIT，支持 Android 4.1~16），
 * 失败再依次回退 android_dlopen_ext(RTLD_NOW|RTLD_GLOBAL) / dlopen。
 * 相比 Java 的 System.load：
 *   - 库以真实路径登记进 linker soinfo，/proc/maps 里能看到自己的文件名；
 *   - RTLD_GLOBAL 让 mod 能直接解析主程序和游戏库的符号；
 *   - xDL 绕过 Android 7+ 的 linker namespace 限制，app 私有目录里的 .so 也能加载。
 * Android 9~16 通用。
 *
 * 注意：guest 进程里 nativeLibraryDir 可能被 VA 重定向到目标 App 的 lib 目录，
 * 所以这里优先从 assets 解出到 files/soloader/ 再按绝对路径加载，更稳。
 */
public final class SoNative {

    static boolean ready;

    private SoNative() { }

    /** 幂等：第一次调用时把桥加载进当前进程 */
    public static synchronized boolean ensureLoaded(Context ctx) {
        if (ready) return true;
        // 1) 系统 lib 目录（宿主进程正常时可用）
        try {
            System.loadLibrary("soloader");
            ready = true;
            installCrashDir(ctx);
            App.log("SoNative: loadLibrary(soloader) ok");
            return true;
        } catch (Throwable t) {
            App.log("SoNative: loadLibrary(soloader) failed -> 解 assets 再试");
        }
        // 2) assets 里解出来加载
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            File dir = new File(ctx.getFilesDir(), "soloader");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("mkdir " + dir);
            File f = new File(dir, "libsoloader.so");
            in = new FileInputStream(assetFile(ctx, "libsoloader.so"));
            out = new FileOutputStream(f, false);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            out.close();
            out = null;
            System.load(f.getAbsolutePath());
            ready = true;
            installCrashDir(ctx);
            App.log("SoNative: load(abs) " + f.getAbsolutePath() + " ok");
            return true;
        } catch (Throwable t) {
            ready = false;
            App.log("SoNative: 桥加载失败，动态库加载退回 System.load", t);
            return false;
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 从 assets 拷到内部文件返回其路径 */
    private static File assetFile(Context ctx, String name) throws Exception {
        java.io.InputStream is = ctx.getAssets().open(name);
        File dir = new File(ctx.getCacheDir(), "asset");
        if (!dir.isDirectory() && !dir.mkdirs()) dir = ctx.getCacheDir();
        File f = new File(dir, name);
        FileOutputStream os = new FileOutputStream(f, false);
        try {
            byte[] b = new byte[65536];
            int n;
            while ((n = is.read(b)) > 0) os.write(b, 0, n);
            os.flush();
        } finally {
            try { os.close(); } catch (Throwable ignored) { }
            try { is.close(); } catch (Throwable ignored) { }
        }
        return f;
    }

    public static native int open(String path, int global);

    /** 手写 ELF 映射：独立映射块，进 /proc/maps 但不进 linker。返回 0 成功 */
    public static native int manualOpen(String path);

    public static native int check(String path);

    public static native String list();

    /** 返回 /proc/self/maps 里所有包含该路径的记录（自检用） */
    public static native String mapsOf(String path);

    /** 该 .so 是否导出 JNI_OnLoad：是的话必须用 System.load 加载，否则拿不到 JavaVM */
    public static native int hasJniOnLoad(String path);

    /** 装原生崩溃捕获：SIGSEGV/SIGABRT 时把 pc/lr/帧链写进 files/native-crash.txt */
    public static native void setCrashDir(String dir);

    /** 读上次的原生崩溃记录，没有就返回 null */
    public static native String lastCrash();

    private static void installCrashDir(Context ctx) {
        try {
            setCrashDir(ctx.getFilesDir().getAbsolutePath());
            App.log("SoNative: 原生崩溃捕获已安装 dir=" + ctx.getFilesDir());
        } catch (Throwable t) {
            App.log("SoNative: 安装崩溃捕获失败", t);
        }
    }

    /** 加载完把上一次的原生崩溃记录打进日志（如果有） */
    public static void reportLastCrash(Context ctx) {
        String s = null;
        try { s = lastCrash(); } catch (Throwable ignored) { }
        if (s == null || s.trim().isEmpty()) return;
        App.log("=== 检测到原生崩溃记录 ===");
        for (String line : s.split("\n")) if (!line.trim().isEmpty()) App.log("CRASH " + line.trim());
        InjectLog.w(ctx, "原生崩溃记录：\n" + s);
        try { new File(ctx.getFilesDir(), "native-crash.txt").delete(); } catch (Throwable ignored) { }
    }

    /** 守护线程：进程里一出现原生崩溃记录就立刻打进日志（界面上能实时看到红字） */
    public static void watchCrash(final Context ctx) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                File f = new File(ctx.getFilesDir(), "native-crash.txt");
                for (int i = 0; i < 100000; i++) {
                    try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                    if (!f.isFile()) continue;
                    try {
                        reportLastCrash(ctx);
                        return;
                    } catch (Throwable ignored) { }
                }
            }
        }, "so-crash-watch");
        t.setDaemon(true);
        t.start();
    }
}
