package com.applauncher.dual;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;

import com.carlos.common.App;

import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;

/**
 * 由 AAR 中 com.carlos.common.App.onCreate() 开头的字节码注入直接调用。
 * 不依赖 VirtualCore.initialize() 的 onVirtualProcess 回调（实测高版本上该分支可能不触发）。
 *
 * 只在 VA 虚拟进程（进程名形如 com.applauncher.dual:p0）里做两件事：
 *   1) 进程名追加 "(分身)"
 *   2) 延迟 2 秒后在进程内 System.load(选中的 .so)
 * 所有关键节点写入 files/log.txt。
 */
public final class SoBootstrap {

    private static final String HOST_PKG = "com.applauncher.dual";
    private static volatile boolean scheduled = false;

    /** 本轮加载的明细（全量日志 + load-summary.txt 用） */
    private static final java.util.List<String> SKIPPED = new java.util.ArrayList<>();
    private static final java.util.List<String> LOADED = new java.util.ArrayList<>();
    private static final java.util.List<String> FAILED = new java.util.ArrayList<>();
    private static String summaryAsset = "";
    private static String summaryAbi = "";

    /**
     * 不再由本启动器加载的库（“外挂/引擎自带”那一套）：
     * 这些是别的注入框架（AppHidden / VA 自带 / 旧 hook 库）自己塞进进程用的加载器与运行时，
     * 由它们自己的注入链负责，本启动器只加载用户自己挑的 mod 库，避免两套 loader 互相踩。
     */
    private static final String[] ENGINE_LIBS = {
            "lib6.so", "libcommon-va.so", "libvbox.so", "libmchook.so",
            "libhookzz.so", "libsubstrate.so", "libsandhook.so", "libfrida-gumjs.so",
            "libapphidden.so", "libhide.so", "libgameguardian.so", "libgg.so"
    };

    static boolean isEngineLib(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        for (String s : ENGINE_LIBS) if (n.equals(s)) return true;
        return false;
    }

    /** 加载方案：lsp（默认，内置模块）/ xdl（外挂方案，dlopen 直接插） */
    static boolean isLspEngine(Context ctx) {
        try {
            return !"xdl".equals(ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                    .getString("so_engine", "lsp"));
        } catch (Throwable t) {
            return true;
        }
    }

    private SoBootstrap() {}

    /** 由内置 LSP 模块（SoModule）在 guest 进程里调用：后台按设置加载 files/libso 下的库 */
    public static void loadInGuest(final Context ctx, final String pkg) {
        if (scheduled) {
            App.log("SoBootstrap: loadInGuest 已在加载流程中，跳过 pkg=" + pkg);
            return;
        }
        scheduled = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { deferredLoad(ctx.getApplicationContext()); }
        }, "so-module-load");
        t.setDaemon(true);
        t.start();
    }

    /** ASM 注入点：Application.onCreate() 的第一条指令之后执行（LSP 路径没跑到时的兜底） */
    public static void onAppCreate(Context ctx) {
        try {
            String proc = processName(ctx);
            App.log("SoBootstrap.onAppCreate pid=" + Process.myPid()
                    + " proc=" + proc + " abis=" + Arrays.toString(Build.SUPPORTED_ABIS));
            App.log("SoBootstrap.env: " + Compat.deviceLine());
            if (Compat.pageSizeKb() > 4) {
                App.log("SoBootstrap: 16KB page device detected (pageSizeKb=" + Compat.pageSizeKb()
                        + ") — 4KB 对齐的 native 库可能加载失败，如出问题请记录此值");
            }
            if (proc == null || !isVirtualProcess(proc)) {
                App.log("SoBootstrap: not a VA guest process, skip");
                return;
            }
            renameProcess(proc);
            // 在 guest 进程里接管 libc 层 IO（VA 的重定向只管 Java 层，native 读文件会漏）
            try {
                String guestPkg = proc;
                int colon = guestPkg.indexOf(':');
                if (colon > 0) guestPkg = guestPkg.substring(0, colon);
                // 进程名可能是宿主自己（VA 改名前），那就从设置里取当前选中的 guest 包名
                if ("com.applauncher.dual".equals(guestPkg)) {
                    guestPkg = ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                            .getString("saved_package", "");
                }
                if (guestPkg != null && !guestPkg.isEmpty()) {
                    VaIO.init(ctx.getApplicationContext(), guestPkg);
                } else {
                    App.log("SoBootstrap: guest pkg unknown, vaio skipped");
                }
            } catch (Throwable t) {
                App.log("SoBootstrap: vaio init failed", t);
            }
            boolean lspEngine = isLspEngine(ctx);
            App.log("SoBootstrap: 加载方案=" + (lspEngine ? "LSP模块" : "外挂(dlopen/xDL)"));
            // LSP 方案：总开关 lsp_enabled 关闭时一律不加载，且由内置模块接管时不重复加载
            // 外挂方案：不看总开关，直接在本线程把库插进进程
            boolean lspOn = true;
            try {
                lspOn = ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                        .getBoolean("lsp_enabled", true);
            } catch (Throwable ignored) { }
            if (lspEngine && !lspOn) {
                App.log("SoBootstrap: lsp_enabled=false -> 不加载动态库（内置模块未运行）");
                InjectLog.w(ctx, "guest pid=" + Process.myPid() + " SKIP: LSP 总开关关闭");
                App.log("动态库加载结果：未加载——LSP 总开关关闭，本次没有加载任何库");
                writeSummary(ctx, "未加载：LSP 总开关关闭");
                return;
            }
            if (AutoHeal.nowNoSo(ctx)) {
                App.log("SoBootstrap: AutoHeal -> 本次不加载动态库");
                InjectLog.w(ctx, "guest pid=" + Process.myPid() + " SKIP: 自动修复级别要求不加载库");
                App.log("动态库加载结果：未加载——自动修复模式下禁止加载");
                writeSummary(ctx, "未加载：自动修复模式禁止加载");
                return;
            }
            if (lspEngine && SoModule.isClaimed()) {
                App.log("SoBootstrap: 内置模块已接管加载 pkg=" + SoModule.claimedPackage());
                return;
            }
            if (scheduled) {
                App.log("SoBootstrap: already scheduled in this process, skip");
                return;
            }
            scheduled = true;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { deferredLoad(ctx.getApplicationContext()); }
            }, "so-bootstrap");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            App.log("SoBootstrap.onAppCreate FAILED", t);
        }
    }

    private static boolean isVirtualProcess(String p) {
        int i = p.lastIndexOf(':');
        if (i < 0) return false;
        String s = p.substring(i + 1);
        return s.length() > 1 && s.charAt(0) == 'p' && Character.isDigit(s.charAt(1)) && !s.contains("(");
    }

    private static void renameProcess(String proc) {
        // Android 9+ 把 Process.setArgV0 拉进 hidden API 黑名单，不豁免的话反射直接失败
        exemptHiddenApi();
        try {
            Class<?> c = Class.forName("android.os.Process");
            java.lang.reflect.Method m = c.getDeclaredMethod("setArgV0", String.class);
            m.setAccessible(true);
            m.invoke(null, proc + "(分身)");
            App.log("SoBootstrap: setArgV0 -> " + proc + "(分身)");
        } catch (Throwable t) {
            App.log("SoBootstrap: setArgV0 FAILED", t);
        }
    }

    private static String processName(Context ctx) {
        // 优先读 /proc/self/cmdline：VA hook 过 AMS，getRunningAppProcesses 可能拿不到真实进程名
        java.io.FileInputStream in = null;
        try {
            byte[] b = new byte[256];
            in = new java.io.FileInputStream("/proc/self/cmdline");
            int n = in.read(b);
            if (n > 0) {
                String raw = new String(b, 0, n, "UTF-8");
                int z = raw.indexOf(0);
                String first = (z >= 0 ? raw.substring(0, z) : raw).trim();
                if (!first.isEmpty()) return first;
            }
        } catch (Throwable t) { App.log("SoBootstrap: /proc/self/cmdline failed", t); }
        finally { if (in != null) try { in.close(); } catch (Throwable ignored) { } }
        try {
            int pid = Process.myPid();
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.getRunningAppProcesses() != null) {
                for (ActivityManager.RunningAppProcessInfo i : am.getRunningAppProcesses()) {
                    if (i.pid == pid) return i.processName;
                }
            }
        } catch (Throwable t) { App.log("SoBootstrap: processName lookup failed", t); }
        return null;
    }

    /** API 28+ 解除 hidden API 限制；Android 11+ 可能仍被拦，失败就只记日志 */
    private static void exemptHiddenApi() {
        if (Build.VERSION.SDK_INT < 28) return;
        try {
            Class<?> vr = Class.forName("dalvik.system.VMRuntime");
            Object rt = vr.getDeclaredMethod("getRuntime").invoke(null);
            java.lang.reflect.Method m = vr.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            m.invoke(rt, (Object) new String[]{"Landroid/os/Process;", "Landroid/app/ActivityThread;"});
            App.log("SoBootstrap: hidden api exemptions set (sdk=" + Build.VERSION.SDK_INT + ")");
        } catch (Throwable t) {
            App.log("SoBootstrap: hidden api exemption failed (sdk=" + Build.VERSION.SDK_INT + ") " + t);
        }
    }

    private static void deferredLoad(Context ctx) {
        int delay = 3000;   // 用户要求：进程起来后等 3 秒再按顺序加载
        String mode = "par";   // seq=顺序(失败也继续) / chain=等上一个成功 / par=并发同时加载(默认)
        try {
            SharedPreferences p = ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE);
            delay = p.getInt("inject_delay_ms", 3000);
            mode = p.getString("so_load_mode", "par");
            if (mode == null) mode = "par";
            // 主界面的「加载库」开关优先：关掉就什么都不加载
            if (!p.getBoolean("inject_enabled", true)) {
                App.log("SoBootstrap: inject_enabled=false -> skip all libs");
                InjectLog.w(ctx, "guest pid=" + Process.myPid() + " SKIP: 加载库开关已关闭");
                App.log("动态库加载结果：未加载——主界面「加载库」开关处于关闭");
                writeSummary(ctx, "未加载：加载库开关关闭");
                return;
            }
        } catch (Throwable ignored) { }
        try { Thread.sleep(Math.max(0, delay)); } catch (InterruptedException ignored) { }
        App.log("=== SoBootstrap.deferredLoad begin pid=" + Process.myPid() + " delay=" + delay
                + " mode=" + mode + " ===");
        // 全量日志：进程/设备环境一次打全，排查时不用再问设备
        App.log("SoBootstrap: env pid=" + Process.myPid() + " is64=" + Process.is64Bit()
                + " sdk=" + Build.VERSION.SDK_INT + " abi=" + Build.SUPPORTED_ABIS[0]
                + " 加载方案=" + (isLspEngine(ctx) ? "LSP模块" : "外挂(dlopen/xDL)"));

        // 只管 files/libso 目录：内置库也在里面，没有任何清单/临时文件
        java.util.List<SoStore.Entry> entries;
        try { entries = SoStore.list(ctx); } catch (Throwable t) { entries = new java.util.ArrayList<>(); }
        int enabledCount = 0;
        for (SoStore.Entry e : entries) if (e.enabled) enabledCount++;
        App.log("SoBootstrap: libso 共 " + entries.size() + " 个，启用 " + enabledCount
                + " 个，mode=" + mode);
        InjectLog.w(ctx, "guest pid=" + Process.myPid() + " libso 共 " + entries.size()
                + " 个（启用 " + enabledCount + "），等 " + delay + "ms，模式=" + mode);
        if (entries.isEmpty()) {
            InjectLog.w(ctx, "guest pid=" + Process.myPid() + " SKIP: libso 目录没有 .so");
            App.log("SoBootstrap: 结果=未加载 原因=libso 目录里没有 .so（内置库可能导出失败）");
            writeSummary(ctx, "未加载：libso 目录为空");
            return;
        }
        java.util.List<File> valid = collectEnabled(ctx, entries);
        int okCount = "par".equals(mode)
                ? loadParallel(ctx, valid)
                : loadSequential(ctx, valid, "chain".equals(mode));
        App.log("SoBootstrap: 加载结束 ok=" + okCount + " 可加载=" + valid.size()
                + (FAILED.isEmpty() ? "" : " 失败=" + FAILED));
        App.log("动态库加载结果：" + (FAILED.isEmpty()
                ? "全部成功（" + okCount + " 个）"
                : "部分失败——成功 " + okCount + " 个，失败 " + FAILED.size() + " 个，错误：" + FAILED)
                + "；跳过 " + SKIPPED.size() + " 个"
                + (SKIPPED.isEmpty() ? "" : "（原因：" + SKIPPED + "）"));
        InjectLog.w(ctx, "guest pid=" + Process.myPid() + " 结束 ok=" + okCount
                + " 可加载=" + valid.size());
        writeSummary(ctx, null);
        if (SoNative.ready) {
            SoNative.reportLastCrash(ctx);
            SoNative.watchCrash(ctx);
        }
    }

    /** 把清单里「已启用」的库解析成可用文件（含内置库释放、架构校验）；不可用的写日志跳过 */
    private static java.util.List<File> collectEnabled(Context ctx, java.util.List<SoStore.Entry> entries) {
        java.util.ArrayList<File> valid = new java.util.ArrayList<>();
        int total = entries.size();
        for (int i = 0; i < total; i++) {
            SoStore.Entry e = entries.get(i);
            if (!e.enabled) {
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] 已禁用，跳过 " + e.name);
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] SKIP: disabled " + e.name);
                SKIPPED.add(e.name + "（已禁用）");
                continue;
            }
            if (isEngineLib(e.file) && isLspEngine(ctx)) {
                // LSP 模块模式下不碰外挂/引擎自带的加载器；外挂方案模式下按原样加载
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] 外挂/引擎内置库，LSP 模式不加载 " + e.file);
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] SKIP: engine-lib " + e.file);
                SKIPPED.add(e.file + "（引擎内置库，LSP 模式不加载）");
                continue;
            }
            File so = new File(e.absPath(ctx));
            if (!so.isFile() || so.length() <= 0) {
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] 文件不存在 " + e.file);
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] SKIP: missing " + e.file);
                SKIPPED.add(e.file + "（文件缺失或为空，路径=" + so.getAbsolutePath() + "）");
                continue;
            }
            int machine = elfMachine(so);
            if (machine > 0 && !archMatches(machine)) {
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] 架构不符 machine=0x"
                        + Integer.toHexString(machine) + " is64=" + Process.is64Bit());
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] SKIP: arch mismatch " + e.name);
                SKIPPED.add(e.name + "（架构不符 ELF machine=0x" + Integer.toHexString(machine)
                        + "，本进程 is64=" + Process.is64Bit() + "）");
                continue;
            }
            if (e.isBuiltin()) {
                // 内置库：把导出结果（路径/大小/md5）单独记一行，方便确认到底导出的是哪一架构那份
                App.log("SoBootstrap: 内置库已就绪 path=" + so.getAbsolutePath()
                        + " size=" + so.length() + " md5=" + BuiltinSo.md5(so));
                InjectLog.w(ctx, "builtin lib path=" + so.getAbsolutePath() + " size=" + so.length());
                summaryAsset = e.file;
                summaryAbi = so.getAbsolutePath().contains("/mcmod/") ? "?" : "已导出";
            }
            describeElf(so);
            try { so.setReadable(true, false); } catch (Throwable ignored) { }
            valid.add(so);
        }
        return valid;
    }

    /** 顺序加载：stopOnFail=true 时「等上一个成功才加载下一个」，失败就停 */
    private static int loadSequential(Context ctx, java.util.List<File> libs, boolean stopOnFail) {
        int ok = 0;
        int total = libs.size();
        for (int i = 0; i < total; i++) {
            File so = libs.get(i);
            try {
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] LOAD begin " + so.getName());
                loadOne(ctx, so);
                ok++;
                LOADED.add(so.getName() + "（" + so.length() + "B）");
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] load OK " + so.getName()
                        + " size=" + so.length());
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] LOAD OK");
            } catch (Throwable t) {
                App.log("SoBootstrap: [" + (i + 1) + "/" + total + "] load FAILED", t);
                InjectLog.w(ctx, "[" + (i + 1) + "/" + total + "] LOAD FAILED: " + t);
                FAILED.add(so.getName() + "（" + t + "）");
                if (stopOnFail) {
                    App.log("SoBootstrap: chain 模式，第 " + (i + 1) + " 个失败 -> 停止后续加载");
                    InjectLog.w(ctx, "chain: 第 " + (i + 1) + " 个失败，停止后续");
                    break;
                }
            }
        }
        dumpMapsCheck(ctx, libs);
        return ok;
    }

    /** 并发加载：所有可用库同时 System.load（省掉逐个之间的时间差） */
    private static int loadParallel(Context ctx, java.util.List<File> valid) {
        final int total = valid.size();
        if (total == 0) return 0;
        App.log("SoBootstrap: par 模式，同时加载 " + total + " 个库");
        InjectLog.w(ctx, "par 模式：同时加载 " + total + " 个库");
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(total);
        final java.util.concurrent.atomic.AtomicInteger ok =
                new java.util.concurrent.atomic.AtomicInteger(0);
        for (int i = 0; i < total; i++) {
            final File so = valid.get(i);
            final int idx = i;
            Thread t = new Thread(() -> {
                try {
                    InjectLog.w(ctx, "[par " + (idx + 1) + "/" + total + "] LOAD begin " + so.getName());
                    loadOne(ctx, so);
                    ok.incrementAndGet();
                    LOADED.add(so.getName() + "（" + so.length() + "B）");
                    App.log("SoBootstrap: [par " + (idx + 1) + "/" + total + "] load OK " + so.getName()
                            + " size=" + so.length());
                    InjectLog.w(ctx, "[par " + (idx + 1) + "/" + total + "] LOAD OK");
                } catch (Throwable th) {
                    App.log("SoBootstrap: [par " + (idx + 1) + "/" + total + "] load FAILED", th);
                    InjectLog.w(ctx, "[par " + (idx + 1) + "/" + total + "] LOAD FAILED: " + th);
                    FAILED.add(so.getName() + "（" + th + "）");
                } finally {
                    latch.countDown();
                }
            }, "so-load-" + idx);
            t.start();
        }
        try { latch.await(30, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { }
        dumpMapsCheck(ctx, valid);
        return ok.get();
    }

    /**
     * 单个库的加载，统一走 native 桥 SoNative（android_dlopen_ext + RTLD_GLOBAL）：
     *   普通模式 —— 直接以 /data/user/0/.../libso/libxxx.so 路径 dlopen，
     *              linker 会为它建立独立的 soinfo，/proc/maps 里是带自己文件名的记录；
     *   隐藏模式 —— 复制到 cache/sohide/ 再 load，load 完删掉文件，
     *              maps 里只剩 ".../cache/sohide/libxxx.so (deleted)"。
     * native 桥不可用时才退回 System.load（老路径）。
     */
    private static void loadOne(Context ctx, File so) throws Throwable {
        boolean hide = false;
        try {
            hide = ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                    .getBoolean("so_hide_maps", false);
        } catch (Throwable ignored) { }
        if (!hide) {
            loadNativeOrFallback(ctx, so.getAbsolutePath(), so.getName());
            return;
        }
        File dir = new File(ctx.getCacheDir(), "sohide");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            App.log("SoBootstrap: hide 模式建目录失败，退回普通加载 " + dir);
            loadNativeOrFallback(ctx, so.getAbsolutePath(), so.getName());
            return;
        }
        File copy = new File(dir, so.getName());
        java.io.FileInputStream in = new java.io.FileInputStream(so);
        java.io.FileOutputStream out = new java.io.FileOutputStream(copy, false);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { out.close(); } catch (Throwable ignored) { }
            try { in.close(); } catch (Throwable ignored) { }
        }
        try { copy.setReadable(true, false); } catch (Throwable ignored) { }
        App.log("SoBootstrap: hide 模式加载 " + copy.getAbsolutePath());
        try {
            loadNativeOrFallback(ctx, copy.getAbsolutePath(), copy.getName());
        } finally {
            boolean del = copy.delete();
            App.log("SoBootstrap: hide 模式删文件 " + copy.getName() + " -> " + del);
        }
    }

    /** native 桥（android_dlopen_ext + RTLD_GLOBAL）优先，失败或不可用时退回 System.load */
    private static void loadNativeOrFallback(Context ctx, String path, String name) throws Throwable {
        boolean bridge = SoNative.ensureLoaded(ctx);
        String mode = "par";
        try {
            mode = ctx.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                    .getString("so_load_mode", "par");
        } catch (Throwable ignored) { }
        if (bridge) {
            // 带 JNI_OnLoad 的库必须由 System.load 加载（要传 JavaVM），否则 mod 初始化会失败
            try {
                if (SoNative.hasJniOnLoad(path) == 1) {
                    System.load(path);
                    App.log("SoNative: " + name + " 有 JNI_OnLoad -> 走 System.load");
                    InjectLog.w(ctx, "SoNative " + name + " JNI_OnLoad -> System.load");
                    return;
                }
            } catch (Throwable t) {
                App.log("SoNative: hasJniOnLoad 探测失败，按无 JNI_OnLoad 处理", t);
            }
        }
        if (bridge && "manual".equals(mode)) {
            // 手写 ELF 映射：自己 mmap 自己的段，得到独立的 maps 块，不碰 linker
            try {
                int m = SoNative.manualOpen(path);
                if (m == 0) {
                    App.log("SoNative: loaded " + name + " via MANUAL-ELF-MAP (独立映射)");
                    InjectLog.w(ctx, "SoNative " + name + " manual-map ok");
                    return;
                }
                App.log("SoNative: manual-map " + name + " ret=" + m + "，退回 linker 加载");
                InjectLog.w(ctx, "SoNative " + name + " manual-map ret=" + m + " -> linker");
            } catch (Throwable t) {
                App.log("SoNative: manual-map 不可用（" + t + "），退回 linker 加载");
            }
        }
        if (bridge) {
            int r = SoNative.open(path, 1);
            if (r == 0) {
                int loaded = SoNative.check(path);
                App.log("SoNative: loaded " + name + " via android_dlopen_ext(RTLD_GLOBAL)"
                        + " registered=" + loaded);
                InjectLog.w(ctx, "SoNative " + name + " dlopen_ext ok registered=" + loaded);
                return;
            }
            App.log("SoNative: open failed " + name + " ret=" + r + "，退回 System.load");
            InjectLog.w(ctx, "SoNative " + name + " open failed ret=" + r + " -> System.load");
        } else {
            App.log("SoNative: bridge 不可用，退回 System.load " + name);
        }
        System.load(path);
    }

    /**
     * 全量结果的单页摘要：success/fail 一眼能看完，并落 cache/log/load-summary.txt，
     * 跟着「导出日志」的 zip 一起带走；失败原因逐条列出。
     */
    private static void writeSummary(Context ctx, String fatal) {
        java.io.PrintWriter out = null;
        try {
            java.io.File f = new java.io.File(LogStore.dir(ctx), "load-summary.txt");
            out = new java.io.PrintWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(f, false), "UTF-8"), false);
            out.println("# 分身内动态库加载摘要  " + new java.util.Date());
            out.println("进程：pid=" + Process.myPid() + "，位数=" + (Process.is64Bit() ? "64 位" : "32 位")
                    + "，主架构=" + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?")
                    + "，加载方案=" + (isLspEngine(ctx) ? "LSP 模块" : "外挂 dlopen/xDL"));
            out.println("目标应用：" + ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                    .getString("saved_package", "未选择"));
            out.println("内置库导出：" + (summaryAsset.isEmpty() ? "未使用内置库" : summaryAsset));
            if (fatal != null) out.println("结论：" + fatal);
            else out.println("结论：" + (FAILED.isEmpty() ? "全部加载成功" : "有库加载失败，见下方错误"));
            out.println("统计：成功 " + LOADED.size() + " 个，失败 " + FAILED.size()
                    + " 个，跳过 " + SKIPPED.size() + " 个");
            for (String s : LOADED) out.println("  [成功] " + s);
            for (String s : SKIPPED) out.println("  [跳过] " + s);
            for (String s : FAILED) out.println("  [失败] " + s);
            out.flush();
            App.log("SoBootstrap: 摘要 -> " + f.getAbsolutePath() + " 成功=" + LOADED.size()
                    + " 失败=" + FAILED.size() + " 跳过=" + SKIPPED.size());
            if (!FAILED.isEmpty()) App.log("SoBootstrap: 错误清单=" + FAILED);
        } catch (Throwable t) {
            App.log("SoBootstrap: 写 load-summary.txt 失败", t);
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
        }
    }

    /** 载入后自检：maps + linker soinfo 两边都打出来，方便核对该库到底以什么名字存在 */
    private static void dumpMapsCheck(Context ctx, java.util.List<File> libs) {
        if (libs == null || libs.isEmpty()) return;
        App.log("SoBootstrap: 自检 pid=" + Process.myPid() + "（GG 请连这个 pid 的进程）");
        // 1) linker 视角（dl_iterate_phdr）：这是内存工具/GG 真正读的那份列表
        try {
            if (SoNative.ensureLoaded(ctx)) {
                String all = SoNative.list();
                if (all != null) {
                    for (String line : all.split("\n")) {
                        if (line == null || line.isEmpty()) continue;
                        for (File so : libs) {
                            if (line.contains(so.getName())) {
                                App.log("SoBootstrap: LINKER " + line.trim());
                                InjectLog.w(ctx, "LINKER " + line.trim());
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) { App.log("SoBootstrap: LINKER 自检失败", t); }
        // 2) /proc/maps 视角
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"));
            String line;
            int hits = 0;
            while ((line = r.readLine()) != null) {
                for (File so : libs) {
                    String name = so.getName();
                    if (name != null && !name.isEmpty() && line.contains(name)) {
                        App.log("SoBootstrap: MAPS " + name + " -> " + line.trim());
                        InjectLog.w(ctx, "MAPS " + name + " -> " + line.trim());
                        hits++;
                        break;
                    }
                }
            }
            App.log("SoBootstrap: MAPS 自检命中 " + hits + " 行");
            checkIndependent(ctx, libs);
            dumpModulesTable(ctx);
            // 3) 每个库单独统计：几条映射 + inode，判断它是不是独立模块
            if (SoNative.ready) {
                for (File so : libs) {
                    try {
                        String mine = SoNative.mapsOf(so.getAbsolutePath());
                        int n = 0;
                        String inode = "?";
                        if (mine != null) {
                            for (String l : mine.split("\n")) {
                                if (l == null || l.trim().isEmpty()) continue;
                                n++;
                                String[] f = l.trim().split("\\s+");
                                if (f.length >= 5) inode = f[4];
                            }
                        }
                        App.log("SoBootstrap: SELF " + so.getName() + " segs=" + n + " inode=" + inode);
                        InjectLog.w(ctx, "SELF " + so.getName() + " segs=" + n + " inode=" + inode);
                    } catch (Throwable t) {
                        App.log("SoBootstrap: SELF 自检失败 " + so.getName(), t);
                    }
                }
            }
        } catch (Throwable t) {
            App.log("SoBootstrap: MAPS 自检失败", t);
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 独立性自检：把每个库自己的地址区间打出来，并算出与游戏主库（libminecraftpe.so 这类大库）的间距。
     * 间距为正 = 完全分开的独立模块；为负 = 真的被塞进了别人区间（那才是 bug）。
     */
    /**
     * 把进程里所有"文件支持的 .so"按模块聚合成一张表，清楚列出每个模块的名字、
     * 地址区间、大小、inode —— 直接放 cache/log/modules.txt，跟着日志一起导出。
     * 用来对照游戏内工具（GG 等）显示的列表：谁是谁、谁在里面、谁是独立的一段，一目了然。
     */
    private static void dumpModulesTable(Context ctx) {
        java.io.BufferedReader r = null;
        java.io.PrintWriter out = null;
        try {
            // path -> [start, end, inode, segCount]
            java.util.LinkedHashMap<String, long[]> mods = new java.util.LinkedHashMap<>();
            r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"));
            String line;
            while ((line = r.readLine()) != null) {
                // 形如：6ee402f000-6ee442f000 r-xp 00000000 fe:38 1232497   /path/libxxx.so
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                int dash = line.indexOf('-', 0);
                if (dash <= 0 || dash > sp) continue;
                String tail = line.substring(sp + 1).trim();
                String[] parts = tail.split("\\s+");
                if (parts.length < 5) continue;
                String path = parts[parts.length - 1];
                if (!path.startsWith("/") || !path.endsWith(".so")) continue;
                if (path.contains(" (deleted)")) continue;
                long start = Long.parseLong(line.substring(0, dash), 16);
                long end = Long.parseLong(line.substring(dash + 1, sp), 16);
                long inode = 0;
                try { inode = Long.parseLong(parts[4]); } catch (Throwable ignored) { }
                long[] v = mods.get(path);
                if (v == null) mods.put(path, new long[]{start, end, inode, 1});
                else { v[0] = Math.min(v[0], start); v[1] = Math.max(v[1], end); v[3]++; }
            }
            java.util.List<java.util.Map.Entry<String, long[]>> list =
                    new java.util.ArrayList<>(mods.entrySet());
            java.util.Collections.sort(list, (a, b) -> Long.compare(a.getValue()[0], b.getValue()[0]));

            java.io.File f = new java.io.File(LogStore.dir(ctx), "modules.txt");
            out = new java.io.PrintWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(f, false), "UTF-8"), false);
            out.println("# 该进程（pid=" + Process.myPid() + "）里所有文件支持的 .so 模块，按起始地址排序");
            out.println("# 列：起点-终点 大小(MB) inode segs 路径");
            for (java.util.Map.Entry<String, long[]> e : list) {
                long[] v = e.getValue();
                String mb = String.format(java.util.Locale.US, "%.1f", (v[1] - v[0]) / 1048576.0);
                out.println("0x" + Long.toHexString(v[0]) + "-0x" + Long.toHexString(v[1])
                        + "  " + mb + "MB  inode=" + v[2] + "  segs=" + v[3] + "  " + e.getKey());
            }
            out.flush();
            InjectLog.w(ctx, "MODS 模块表已写入 cache/log/modules.txt，共 " + list.size() + " 个模块");
        } catch (Throwable t) {
            App.log("SoBootstrap: MODS 模块表失败", t);
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
    }

    private static void checkIndependent(Context ctx, java.util.List<File> libs) {
        if (libs == null || libs.isEmpty()) return;
        long gameStart = Long.MAX_VALUE, gameEnd = 0;
        String gameName = null;
        java.util.HashMap<String, long[]> mine = new java.util.HashMap<>();
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"));
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 6) continue;
                long s, e;
                try {
                    String[] se = f[0].split("-");
                    s = Long.parseLong(se[0], 16);
                    e = Long.parseLong(se[1], 16);
                } catch (Throwable ignored) { continue; }
                String path = f[5];
                if (path.endsWith(".so")) {
                    // 进程里最大的、且不是我们自己的库 = 游戏主库
                    if (path.contains("/files/libso/") || path.contains("/libsoloader.so")) {
                        String nm = path.substring(path.lastIndexOf('/') + 1);
                        long[] v = mine.get(nm);
                        if (v == null) mine.put(nm, new long[]{s, e});
                        else { v[0] = Math.min(v[0], s); v[1] = Math.max(v[1], e); }
                    } else if (path.contains("/lib/arm64/") || path.contains("/lib/arm/")) {
                        if (e - s > 50L * 1024 * 1024) {   // 只认 50MB 以上的大库
                            if (s < gameStart) gameStart = s;
                            if (e > gameEnd) gameEnd = e;
                            gameName = path.substring(path.lastIndexOf('/') + 1);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            App.log("SoBootstrap: 独立性自检读 maps 失败", t);
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) { }
        }
        if (gameName == null) {
            App.log("SoBootstrap: INDP 未找到 50MB 以上的自带大库，跳过间距检查");
            return;
        }
        App.log("SoBootstrap: INDP 参照大库 " + gameName + " 0x" + Long.toHexString(gameStart)
                + "-0x" + Long.toHexString(gameEnd));
        for (java.util.Map.Entry<String, long[]> en : mine.entrySet()) {
            long[] v = en.getValue();
            long gap;
            String verdict;
            if (v[1] < gameStart) {
                gap = gameStart - v[1];
                verdict = "独立(在大库下方)";
            } else if (v[0] > gameEnd) {
                gap = v[0] - gameEnd;
                verdict = "独立(在大库上方)";
            } else {
                gap = 0;
                verdict = "!!! 与大库区间重叠";
            }
            String msg = "INDP " + en.getKey() + " 0x" + Long.toHexString(v[0]) + "-0x"
                    + Long.toHexString(v[1]) + " 间距=" + (gap / 1024 / 1024) + "MB " + verdict;
            App.log("SoBootstrap: " + msg);
            InjectLog.w(ctx, msg);
        }
    }

    /**
     * 加载完把当前进程完整 /proc/self/maps 存一份快照到 files/maps-&lt;包名&gt;.txt。
     * 目的：进程退出后再导出日志也能带上 maps（导出时活进程没了就回退用这份）。
     */
    private static void saveMapsSnapshot(Context ctx) {
        try {
            String pkg = "guest";
            try {
                pkg = ctx.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                        .getString("saved_package", "guest");
            } catch (Throwable ignored) { }
            if (pkg == null || pkg.trim().isEmpty()) pkg = "guest";
            File out = new File(ctx.getFilesDir(), "maps-" + pkg + ".txt");
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"));
            java.io.BufferedWriter w = new java.io.BufferedWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(out, false), "UTF-8"));
            try {
                w.write("# pid=" + Process.myPid() + " pkg=" + pkg + " (SoBootstrap 加载后快照)\n");
                String line;
                while ((line = r.readLine()) != null) w.write(line + "\n");
            } finally {
                try { w.close(); } catch (Throwable ignored) { }
                try { r.close(); } catch (Throwable ignored) { }
            }
            App.log("SoBootstrap: maps 快照已保存 " + out.getName() + " " + out.length() + "B");
        } catch (Throwable t) {
            App.log("SoBootstrap: 保存 maps 快照失败", t);
        }
    }

    private static int elfMachine(File so) {        FileInputStream in = null;
        try {
            byte[] h = new byte[20];
            in = new FileInputStream(so);
            int n = in.read(h);
            if (n <= 18) return -1;
            return (h[18] & 0xff) | ((h[19] & 0xff) << 8);
        } catch (Throwable t) {
            return -1;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 0xB7=AArch64 0x28=ARMv7 0x3E=x86_64 0x03=x86，与当前进程位数对齐 */
    private static boolean archMatches(int machine) {
        boolean is64;
        try { is64 = Process.is64Bit(); } catch (Throwable t) {
            is64 = machine == 0xB7 || machine == 0x3E;
        }
        if (is64 && (machine == 0xB7 || machine == 0x3E)) return true;
        if (!is64 && (machine == 0x28 || machine == 0x03)) return true;
        return false;
    }

    private static void describeElf(File so) {
        FileInputStream in = null;
        try {
            byte[] h = new byte[20];
            in = new FileInputStream(so);
            int n = in.read(h);
            String elfClass = n > 4 ? (h[4] == 1 ? "ELF32" : (h[4] == 2 ? "ELF64" : "?")) : "?";
            int machine = n > 18 ? ((h[18] & 0xff) | ((h[19] & 0xff) << 8)) : -1;
            String arch = machine == 0xB7 ? "AArch64" : machine == 0x28 ? "ARMv7"
                    : machine == 0x3E ? "x86_64" : machine == 0x03 ? "x86" : ("0x" + Integer.toHexString(machine));
            App.log("SoBootstrap: so=" + so.getAbsolutePath() + " size=" + so.length()
                    + " class=" + elfClass + " machine=" + arch
                    + " primaryAbi=" + Build.SUPPORTED_ABIS[0]
                    + " magic=" + (n > 3 ? String.format("%02x%02x%02x%02x", h[0], h[1], h[2], h[3]) : "?"));
        } catch (Throwable t) {
            App.log("SoBootstrap: describeElf FAILED", t);
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }
}
