package com.applauncher.dual;

import android.app.Activity;
import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;

import com.carlos.R;
import com.carlos.common.App;

import java.util.ArrayList;
import java.util.HashSet;

/**
 * 「LSP 模块」页（嵌在 LauncherActivity 里）：进页面后台扫描模块，勾选立刻落盘。
 * 复用原来的 LspHooks / LspModuleScanner / LspPrefs，逻辑不变。
 */
public class LspPage {

    private final Activity act;
    private final View root;
    private final ArrayList<LspModuleScanner.ModuleInfo> data = new ArrayList<>();
    private final HashSet<String> selected = new HashSet<>();
    private ModuleAdapter adapter;
    private TextView tvCount;
    private boolean inited;
    private boolean scanning;

    public LspPage(Activity a, View pageRoot) {
        act = a;
        root = pageRoot;
    }

    public void init() {
        if (inited) return;
        inited = true;
        tvCount = root.findViewById(R.id.tv_count);
        ListView list = root.findViewById(R.id.list);
        adapter = new ModuleAdapter();
        list.setAdapter(adapter);
        root.findViewById(R.id.btn_all).setOnClickListener(v -> selectAll(true));
        root.findViewById(R.id.btn_none).setOnClickListener(v -> selectAll(false));
        selected.addAll(LspHooks.selected(act));
        updateCount();
        scan();
    }

    /** 每次切回该页刷新一次计数（勾选状态可能在别的页面变过） */
    public void onShow() {
        if (!inited) { init(); return; }
        HashSet<String> now = new HashSet<>(LspHooks.selected(act));
        if (!now.equals(selected)) {
            selected.clear();
            selected.addAll(now);
            adapter.notifyDataSetChanged();
        }
        updateCount();
        if (data.isEmpty() && !scanning) scan();
    }

    private void scan() {
        scanning = true;
        if (act instanceof LauncherActivity) ((LauncherActivity) act).showBusy("正在加载模块列表…");
        new Thread(() -> {
            final ArrayList<LspModuleScanner.ModuleInfo> found;
            try { found = LspModuleScanner.scan(act); }
            catch (Throwable t) {
                App.log("LspPage scan failed", t); scanning = false;
                if (act instanceof LauncherActivity) ((LauncherActivity) act).hideBusy();
                return;
            }
            act.runOnUiThread(() -> {
                scanning = false;
                if (act instanceof LauncherActivity) ((LauncherActivity) act).hideBusy();
                if (!inited) return;
                data.clear();
                data.addAll(found);
                adapter.notifyDataSetChanged();
                updateCount();
            });
        }, "lsp-scan").start();
    }

    private void selectAll(boolean on) {
        if (on) {
            act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("lsp_enabled", true).apply();
        }
        for (LspModuleScanner.ModuleInfo m : data) {
            if (!m.selectable) continue;
            if (on) selected.add(m.pkg);
            else { selected.remove(m.pkg); LspHooks.disable(m.pkg); }
        }
        LspHooks.saveSelection(act, selected);
        adapter.notifyDataSetChanged();
        updateCount();
        App.log("LspPage selectAll=" + on + ", now=" + selected.size());
    }

    private void toggle(String pkg, boolean on) {
        if (on) {
            selected.add(pkg);
            // 勾了模块就顺手把总开关打开：之前经常出现"勾了但没开总开关，启动时直接 skip"
            act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("lsp_enabled", true).apply();
        } else {
            selected.remove(pkg);
            LspHooks.disable(pkg);
            LspPrefs.clearActivated(act, pkg);   // 取消勾选同时清掉「已加载」标记
        }
        LspHooks.saveSelection(act, selected);
        updateCount();
        adapter.notifyDataSetChanged();          // 立刻重绘，状态徽标跟着变
    }

    private void updateCount() {
        int selectable = 0, unsupported = 0, chosen = 0;
        for (LspModuleScanner.ModuleInfo m : data) {
            if (m.selectable) {
                selectable++;
                if (selected.contains(m.pkg)) chosen++;
            } else unsupported++;
        }
        tvCount.setText("已选 " + selected.size() + " 个"
                + (data.isEmpty() ? "（扫描中…）" : "（可加载 " + selectable + " / 不支持 " + unsupported + "）"));
    }

    private final java.util.HashMap<String, android.graphics.drawable.Drawable> iconCache
            = new java.util.HashMap<>();

    /** 模块图标：缓存一下，列表里模块数量少，同步取不会卡 */
    private android.graphics.drawable.Drawable iconOf(String pkg) {
        android.graphics.drawable.Drawable d = iconCache.get(pkg);
        if (d != null) return d;
        try {
            d = act.getPackageManager().getApplicationIcon(pkg);
        } catch (Throwable ignored) {
            d = act.getResources().getDrawable(android.R.drawable.sym_def_app_icon);
        }
        iconCache.put(pkg, d);
        return d;
    }

    private class ModuleAdapter extends BaseAdapter {
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int i) { return data.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) v = LayoutInflater.from(act).inflate(R.layout.lsp_module_item, parent, false);
            final LspModuleScanner.ModuleInfo m = data.get(position);
            TextView tvLabel = v.findViewById(R.id.tv_label);
            TextView tvPkg = v.findViewById(R.id.tv_pkg);
            TextView tvNote = v.findViewById(R.id.tv_note);
            TextView tvStatus = v.findViewById(R.id.tv_status);
            android.widget.ImageView ivIcon = v.findViewById(R.id.iv_icon);
            CheckBox cb = v.findViewById(R.id.cb_module);

            tvLabel.setText(m.label);
            tvLabel.setTextColor(m.selectable ? 0xFFEDEFF2 : 0xFF6E757E);
            // 第二行只显示 API 版本，不再铺一长串黄色说明（详情页里才看完整说明）
            if (m.selectable) {
                tvPkg.setText("API " + (m.api > 0 ? m.api : 94));
                tvPkg.setTextColor(0xFF78909C);
            } else {
                tvPkg.setText("不支持（无模块入口）");
                tvPkg.setTextColor(0xFF8A6A4A);
            }
            tvNote.setVisibility(View.GONE);
            if (ivIcon != null) ivIcon.setImageDrawable(iconOf(m.pkg));

            boolean on = m.selectable && selected.contains(m.pkg);
            boolean active = on && LspPrefs.isActivated(act, m.pkg);
            if (active) {
                tvStatus.setText("已激活（已加载）");
                tvStatus.setTextColor(0xFF6AA6FF);
                tvStatus.setVisibility(View.VISIBLE);
            } else if (on) {
                tvStatus.setText("已勾选，未跑过");
                tvStatus.setTextColor(0xFFB0B7BF);
                tvStatus.setVisibility(View.VISIBLE);
            } else {
                tvStatus.setVisibility(View.GONE);
            }

            v.setOnClickListener(m.selectable ? view -> openDetail(m) : null);
            cb.setOnCheckedChangeListener(null);
            cb.setEnabled(m.selectable);
            cb.setChecked(on);
            if (m.selectable) cb.setOnCheckedChangeListener((btn, checked) -> toggle(m.pkg, checked));
            return v;
        }

        void openDetail(LspModuleScanner.ModuleInfo m) {            try {
                Intent it = new Intent(act, LspModuleDetailActivity.class);
                it.putExtra(LspModuleDetailActivity.EXTRA_PKG, m.pkg);
                it.putExtra("label", m.label);
                act.startActivity(it);
            } catch (Throwable t) { App.log("LspPage openDetail failed", t); }
        }
    }
}
