package com.applauncher.dual;

import android.util.Log;

/**
 * 虚拟核心进程（:va_core）的兜底异常处理。
 *
 * 为什么需要：VA 的这套框架是按 compileSdk 26 编的，里面几十个 xxx.Stub 都只实现了低版本接口。
 * 现代系统（A13/A14）会在 binder 线程回调新加的抽象方法（IJobService.onNetworkChanged、
 * IJobCallback.handleAbandonedJob、各种 IXxxManager 的新接口……），一调就是
 * java.lang.AbstractMethodError。这是 Error 不是 Exception，binder 线程没人接，
 * 直接走默认 handler → 整个 :va_core 被杀 → 分身进程收到 "Server was dead" 自杀 → 用户看到闪退。
 *
 * 做法：在 :va_core 装一个默认 uncaught handler，非主线程的异常只记日志不杀进程。
 * 代价是这一次 IPC 调用失败（调用方拿到空回复），但进程和游戏能继续跑。
 */
public final class CrashGuard {

    private static final String TAG = "VACrashGuard";
    private static volatile boolean installed = false;

    private CrashGuard() { }

    public static void install() {
        if (installed) return;
        installed = true;
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    String tn = t == null ? "?" : t.getName();
                    String stack = Log.getStackTraceString(e);
                    Log.e(TAG, "uncaught in thread " + tn + " (pid " + android.os.Process.myPid() + "): " + stack);
                    try {
                        InjectLog.w(null, "[CrashGuard] swallowed uncaught in " + tn + ": " + e
                                + " @ " + firstFrame(stack));
                    } catch (Throwable ignored) { }
                    boolean isMain = "main".equals(tn)
                            || (t != null && t == android.os.Looper.getMainLooper().getThread());
                    if (isMain) {
                        // 主线程异常保持原行为（该退就退，避免界面卡死）
                        if (prev != null) prev.uncaughtException(t, e);
                        else android.os.Process.killProcess(android.os.Process.myPid());
                    }
                    // 其余线程（binder/IO/定时器）吞掉，保住进程
                }
            });
            Log.e(TAG, "installed ok, pid=" + android.os.Process.myPid());
            InjectLog.w(null, "[CrashGuard] installed in pid=" + android.os.Process.myPid());
        } catch (Throwable t) {
            Log.e(TAG, "install failed: " + Log.getStackTraceString(t));
        }
    }

    private static String firstFrame(String stack) {
        if (stack == null) return "";
        int i = stack.indexOf("at ");
        if (i < 0) return "";
        int nl = stack.indexOf('\n', i);
        return nl > 0 ? stack.substring(i, nl).trim() : stack.substring(i).trim();
    }
}
