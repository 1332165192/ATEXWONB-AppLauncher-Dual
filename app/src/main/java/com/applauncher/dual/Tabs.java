package com.applauncher.dual;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;

import com.carlos.R;
import com.carlos.common.App;

/**
 * 旧的「整页切换」导航（保留给独立 Activity 用）。
 * 主界面 LauncherActivity 已改成内嵌四页 + 固定导航，不再用这里。
 */
public final class Tabs {

    public static final String LAUNCH = "launch";
    public static final String LIBS = "libs";
    public static final String LSP = "lsp";
    public static final String SETTINGS = "settings";

    private static final int COLOR_ON = 0xFFEDEFF2;
    private static final int COLOR_OFF = 0xFF7B828B;

    private Tabs() { }

    public static void bind(final Activity a, String current) {
        View tabLaunch = a.findViewById(R.id.tab_launch);
        View tabLibs = a.findViewById(R.id.tab_libs);
        View tabLsp = a.findViewById(R.id.tab_lsp);
        View tabSettings = a.findViewById(R.id.tab_settings);
        if (tabLaunch != null) tabLaunch.setOnClickListener(v -> go(a, LAUNCH));
        if (tabLibs != null) tabLibs.setOnClickListener(v -> go(a, LIBS));
        if (tabLsp != null) tabLsp.setOnClickListener(v -> go(a, LSP));
        if (tabSettings != null) tabSettings.setOnClickListener(v -> go(a, SETTINGS));

        paint(a, R.id.lbl_launch, LAUNCH.equals(current));
        paint(a, R.id.lbl_libs, LIBS.equals(current));
        paint(a, R.id.lbl_lsp, LSP.equals(current));
        paint(a, R.id.lbl_settings, SETTINGS.equals(current));
    }

    public static void go(Activity a, String target) {
        Class<?> cls;
        if (LAUNCH.equals(target)) cls = LauncherActivity.class;
        else if (LIBS.equals(target)) cls = SoManagerActivity.class;
        else if (LSP.equals(target)) cls = LspModuleActivity.class;
        else if (SETTINGS.equals(target)) cls = SettingsActivity.class;
        else return;
        if (a.getClass() == cls) return;
        try {
            Intent i = new Intent(a, cls);
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            a.startActivity(i);
        } catch (Throwable t) {
            App.log("Tabs.go failed " + target, t);
        }
    }

    private static void paint(Activity a, int labelId, boolean on) {
        TextView lbl = a.findViewById(labelId);
        if (lbl == null) return;
        lbl.setTextColor(on ? COLOR_ON : COLOR_OFF);
        lbl.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }
}
