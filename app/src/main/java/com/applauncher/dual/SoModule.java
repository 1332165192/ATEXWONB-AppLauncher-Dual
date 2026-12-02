package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import com.carlos.common.App;

/**
 * 内置模块：动态库加载器。
 *
 * 它不作为一个独立 APK 安装，而是编在直装分身里，作为「内置模块」在
 * LSP（NPatch/Vector）注入目标进程的那一刻执行：
 *
 *   VClient#bindApplicationMainThread（字节码补丁）
 *     -> LspVector.onBindApplicationStart(pkg, proc)
 *       -> SoModule.bootstrap(host, pkg)      <-- 这里
 *         -> SoBootstrap 在 guest 进程内按顺序/并发加载 files/libso/*.so
 *
 * 因此：
 *   1) 加载发生在目标进程里，库天然就在「当前用户组进程」中，不需要任何外部工具；
 *   2) 总开关 lsp_enabled 关闭时整个链路不执行，动态库就一个都不会被加载；
 *   3) 哪个包被启动就只给哪个包加载（按 saved_package 对齐）。
 */
public final class SoModule {

    private static final String TAG = "SoModule";
    private static final String PREFS = "launcher_prefs";

    private static volatile boolean sClaimed;
    private static volatile String sPkg;

    private SoModule() { }

    public static boolean isClaimed() { return sClaimed; }

    public static String claimedPackage() { return sPkg; }

    /**
     * 由 LspVector 在 guest Application 创建之前调用。
     * 只做判定和交接，真正的加载转到后台线程（不阻塞进程启动）。
     */
    public static synchronized void bootstrap(Context host, String pkg) {
        if (sClaimed) {
            App.log("SoModule: already claimed in this process, skip");
            return;
        }
        if (host == null) {
            App.log("SoModule: host context null, skip");
            return;
        }
        SharedPreferences p;
        try {
            p = host.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            App.log("SoModule: prefs unavailable", t);
            return;
        }

        // 总开关：LSP 模块加载关闭 => 动态库加载整体失效
        boolean lspOn = true;
        try { lspOn = p.getBoolean("lsp_enabled", true); } catch (Throwable ignored) { }
        if (!lspOn) {
            App.log("SoModule: lsp_enabled=false -> 不加载任何动态库");
            InjectLog.w(host, "SoModule: LSP 总开关关闭，跳过动态库加载 pkg=" + pkg);
            return;
        }
        // 自动修复档案：这一级要求「不加载 native 库」时直接跳过（抖音这类有自家 inline hook 的应用需要）
        if (AutoHeal.nowNoSo(host)) {
            App.log("SoModule: AutoHeal -> 本次不加载任何动态库 pkg=" + pkg);
            InjectLog.w(host, "SoModule: 自动修复级别=" + AutoHeal.describe(AutoHeal.level(host, pkg))
                    + " -> 跳过动态库加载 pkg=" + pkg);
            return;
        }
        // 选了「外挂方案」时不走内置模块，由 SoBootstrap 的兜底线程用 dlopen 加载
        if (!SoBootstrap.isLspEngine(host)) {
            App.log("SoModule: 当前为外挂方案，内置模块不接管");
            return;
        }

        // 只给「当前启动的这个包」加载
        String target = null;
        try { target = p.getString("saved_package", null); } catch (Throwable ignored) { }
        if (target != null && !target.isEmpty() && pkg != null && !target.equals(pkg)) {
            App.log("SoModule: pkg=" + pkg + " 不是当前目标(" + target + ")，跳过");
            return;
        }

        sClaimed = true;
        sPkg = pkg;
        App.log("SoModule: 内置动态库模块接管 pid=" + android.os.Process.myPid()
                + " pkg=" + pkg + " lsp=on");
        InjectLog.w(host, "SoModule: 内置模块接管 pid=" + android.os.Process.myPid() + " pkg=" + pkg);

        // 交给 SoBootstrap 在后台按设置（延迟/顺序/并发）加载
        SoBootstrap.loadInGuest(host, pkg);
    }
}
