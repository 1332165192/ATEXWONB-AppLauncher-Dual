package com.applauncher.dual;

/**
 * 最小 Xposed 模块：只为把 ExtStorageHook 装进 guest 进程。
 *
 * 存在的意义：Vector/LSPosed 的 Java hook 只有在「载荷按模块流程初始化」之后才真正生效，
 * 所以即使一个模块都没勾，也要把我们自己当成一个模块喂给驱动（见 LspVector#ensureSelfModule）。
 */
public final class ExtStorageModule implements de.robv.android.xposed.IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam lpparam) {
        String pkg = System.getProperty("applauncher.vs.pkg");
        String root = System.getProperty("applauncher.vs.root");
        if (pkg == null || root == null) return;
        ExtStorageHook.install(pkg, root);
    }
}
