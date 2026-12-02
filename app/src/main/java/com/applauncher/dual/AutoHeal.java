package com.applauncher.dual;

import android.content.Context;

/**
 * 发布版：已移除「自动修复 / 崩溃自愈」。
 * 保留空实现仅用于兼容旧调用点，全部返回「不干预」。
 */
public final class AutoHeal {

    public static final int LVL_FULL = 0;

    private AutoHeal() { }

    public static int level(Context c, String pkg) { return LVL_FULL; }

    public static String describe(int level) { return "完整注入"; }

    public static boolean allowModules(Context c, String pkg) { return true; }

    public static boolean allowSo(Context c, String pkg) { return true; }

    public static boolean nowNoModules(Context c) { return false; }

    public static boolean nowNoSo(Context c) { return false; }
}
