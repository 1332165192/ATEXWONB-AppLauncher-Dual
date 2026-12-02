package com.applauncher.dual;

import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 纯 Java 层的外部存储「虚拟化」。
 *
 * 为什么不用 VA 的 NativeEngine.redirectDirectory：
 *   Android 16 / HyperOS 3 上 VA 的 native io redirect 只登记了映射表，
 *   但真正负责改写 open/stat 的 native 引擎没有生效（REDIRECT_LISTS 里
 *   /storage/emulated/0/ => ...Android_va/0/ 明明在，探针依旧 ENOENT），
 *   这和 ByteHook / ShadowHook / Dobby 在这台机器上的失败是同一类问题。
 *
 * 我们改成：让 guest 的 Java 层直接返回「宿主自己可见的真实路径」，
 *   即 /storage/emulated/0/Android/data/com.applauncher.dual/files/Android_va/0/...
 *   这样 app 拿到的字符串本身就是宿主 uid 能读写的目录（FUSE 只拦别人的包名），
 *   不需要任何 native hook，也不建软链接。
 *
 * 本类必须在「Vector 框架的载荷 ClassLoader」里加载，否则 XC_MethodHook 解析不到
 * 真正的实现（APK 里只有占位桩）。
 */
public final class ExtStorageHook {

    private static final String TAG = "ExtStorageHook";

    /** guest 包名（每个 guest 进程一份，装 hook 前由 LspVector 写入） */
    private static String sPkg;
    /** 虚拟卡根：<host ext>/Android_va/<userId> */
    private static String sRoot;
    private static boolean sInstalled;

    public static void install(String pkg, String root) {
        if (sInstalled) return;
        if (pkg == null || root == null) return;
        sPkg = pkg;
        sRoot = root.replaceAll("/+$", "");
        try {
            File r = new File(sRoot);
            if (!r.isDirectory() && !r.mkdirs()) {
                Log.w(TAG, "root not writable: " + sRoot);
            }
            // 清掉历史遗留的“套娃”骨架：<root>/Android/Android/{data,media,obb}/<pkg>
            // （VA 自己按 root+"/Android" 算 guest 外部目录时创建的，都是空目录）
            pruneEmptyTree(new File(sRoot + "/Android/Android"));
            hookContextImpl();
            startPruneSweeper();
            hookEnvironment();
            hookFileCtor();
            sInstalled = true;
            Log.i(TAG, "storage hooks installed pkg=" + pkg + " root=" + sRoot);
        } catch (Throwable t) {
            Log.e(TAG, "install failed", t);
        }
    }

    private static void hookContextImpl() {
        Class<?> c;
        try {
            c = Class.forName("android.app.ContextImpl");
        } catch (Throwable t) {
            Log.w(TAG, "no ContextImpl", t);
            return;
        }
        hook(c, "getExternalFilesDir", String.class);
        hook(c, "getExternalFilesDirs", String.class);
        hook(c, "getExternalCacheDir");
        hook(c, "getExternalCacheDirs");
        hook(c, "getObbDir");
        hook(c, "getObbDirs");
        hook(c, "getExternalMediaDirs");
    }

    /**
     * 硬编码字面量路径：很多 App（含 MC 的部分 SDK）直接 new File("/storage/emulated/0/Android/data/<pkg>/...").
     * 在 File 构造函数里做一次前缀替换，让它们拿到的也是「启动器想让它看到的」路径。
     *
     * 关键点：
     *  1) 幂等——已经落在 sRoot 下的路径不再二次拼接；
     *  2) 我们自己的 hook 代码里造 File 时要临时置位 sInHook，否则会把 sRoot 自己再映射一遍。
     */
    private static final ThreadLocal<Boolean> sInHook = new ThreadLocal<>();

    private static void hookFileCtor() {
        try {
            Class<?> fc = File.class;
            XposedBridge.hookAllConstructors(fc, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sInHook.get() != null) return;
                    Object[] a = param.args;
                    if (a == null || a.length == 0) return;
                    if (a.length == 1 && a[0] instanceof String) {
                        String np = mapPath((String) a[0]);
                        if (np != null) a[0] = np;
                    } else if (a.length == 2) {
                        if (a[0] instanceof File && a[1] instanceof String) {
                            String np = mapPath(((File) a[0]).getPath() + "/" + a[1]);
                            if (np != null) a[0] = newRawFile(np);
                        } else if (a[0] instanceof String && a[1] instanceof String) {
                            String np = mapPath(((String) a[0]) + "/" + a[1]);
                            if (np != null) a[0] = np;
                        }
                    }
                }
            });
            Log.i(TAG, "File ctor hook installed");
        } catch (Throwable t) {
            Log.w(TAG, "hook File ctor failed", t);
        }
    }

    /** /storage/emulated/0、/sdcard、/mnt/sdcard 统一映射到虚拟卡根；已在根下的原样返回 null */
    private static String mapPath(String p) {
        if (p == null || p.isEmpty()) return null;
        if (p.startsWith(sRoot + "/") || p.equals(sRoot)) return null;
        if (p.startsWith("/storage/emulated/0/")) return sRoot + p.substring("/storage/emulated/0".length());
        if (p.equals("/storage/emulated/0")) return sRoot;
        if (p.startsWith("/sdcard/")) return sRoot + p.substring("/sdcard".length());
        if (p.startsWith("/mnt/sdcard/")) return sRoot + p.substring("/mnt/sdcard".length());
        return null;
    }

    /** 造 File 时绕开自己的 ctor hook */
    private static File newRawFile(String path) {
        sInHook.set(Boolean.TRUE);
        try {
            return new File(path);
        } finally {
            sInHook.remove();
        }
    }

    /** VA 启动阶段会用 root+"/Android" 建 guest 外部目录骨架，创建时间分散，这里持续清扫一会儿 */
    private static void startPruneSweeper() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 40; i++) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        return;
                    }
                    pruneEmptyTree(new File(sRoot + "/Android/Android"));
                }
            }
        }, "vs-prune");
        t.setDaemon(true);
        t.start();
    }

    /** 原方法返回的 File/File[]：只清理 <root>/Android/Android 下的套娃空目录 */
    private static void pruneOriginal(Object o) {
        if (o instanceof File) {
            pruneEmptyTree((File) o);
        } else if (o instanceof File[]) {
            for (File f : (File[]) o) pruneEmptyTree(f);
        }
    }

    private static void pruneEmptyTree(File f) {
        if (f == null || sRoot == null) return;
        try {
            String p = f.getAbsolutePath();
            if (!p.startsWith(sRoot + "/Android/Android")) return;
            deleteIfEmpty(f);
        } catch (Throwable ignored) { }
    }

    /** 全空（没有普通文件）才删，有数据就保留 */
    private static boolean deleteIfEmpty(File f) {
        File[] cs = f.listFiles();
        if (cs != null) {
            for (File c : cs) {
                if (!deleteIfEmpty(c)) return false;
            }
        }
        return f.delete();
    }

    private static void hookEnvironment() {
        Class<?> env = Environment.class;
        try {
            XposedBridge.hookAllMethods(env, "getExternalStorageDirectory", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    param.setResult(new File(sRoot));
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook getExternalStorageDirectory failed", t);
        }
        try {
            XposedBridge.hookAllMethods(env, "getExternalStoragePublicDirectory",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            String type = (String) param.args[0];
                            File f = type == null || type.isEmpty()
                                    ? newRawFile(sRoot) : newRawFile(sRoot + "/" + type);
                            if (!f.isDirectory()) f.mkdirs();
                            param.setResult(f);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "hook getExternalStoragePublicDirectory failed", t);
        }
    }

    private static void hook(Class<?> c, String name, Class<?>... argTypes) {
        try {
            Method m = find(c, name, argTypes);
            if (m == null) {
                Log.w(TAG, "method not found: " + name);
                return;
            }
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        // ContextImpl.getExternalFilesDir 等在原方法里会先 mkdirs 出一个 guest 视角的目录，
                        // 在 VS 模式下那是 <root>/Android/Android/... 的套娃空目录，先收掉再返回我们的路径。
                        pruneOriginal(param.getResult());
                        param.setResult(map(name, param.args));
                    } catch (Throwable t) {
                        Log.w(TAG, "map failed " + name, t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook " + name + " failed", t);
        }
    }

    private static Method find(Class<?> c, String name, Class<?>[] argTypes) {
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            if (m.getParameterTypes().length != argTypes.length) continue;
            boolean ok = true;
            for (int i = 0; i < argTypes.length; i++) {
                if (!m.getParameterTypes()[i].equals(argTypes[i])) { ok = false; break; }
            }
            if (ok) return m;
        }
        return null;
    }

    private static Object map(String name, Object[] args) {
        switch (name) {
            case "getExternalFilesDir":
                return ensure(root("Android/data/" + sPkg + "/files"), (String) args[0]);
            case "getExternalFilesDirs":
                return arr(ensure(root("Android/data/" + sPkg + "/files"), (String) args[0]));
            case "getExternalCacheDir":
                return ensure(root("Android/data/" + sPkg + "/cache"), null);
            case "getExternalCacheDirs":
                return arr(ensure(root("Android/data/" + sPkg + "/cache"), null));
            case "getObbDir":
                return ensure(root("Android/obb/" + sPkg), null);
            case "getObbDirs":
                return arr(ensure(root("Android/obb/" + sPkg), null));
            case "getExternalMediaDirs":
                return arr(ensure(root("Android/media/" + sPkg), null));
            default:
                return null;
        }
    }

    private static File root(String rel) {
        return newRawFile(sRoot + "/" + rel);
    }

    /** type 非空时拼子目录（比如 files/Pictures），并 mkdirs，避免 app 第一次写就 ENOENT */
    private static File ensure(File base, String type) {
        File f = base;
        if (type != null && !type.isEmpty()) f = newRawFile(base.getPath() + "/" + type);
        if (!f.isDirectory()) {
            try { f.mkdirs(); } catch (Throwable ignored) { }
        }
        return f;
    }

    private static File[] arr(File f) {
        return new File[]{f};
    }
}
