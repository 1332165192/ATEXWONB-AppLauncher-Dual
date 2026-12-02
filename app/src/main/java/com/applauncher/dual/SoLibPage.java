package com.applauncher.dual;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.carlos.R;
import com.carlos.common.App;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 「加载动态库」页（嵌在 LauncherActivity 里，不再单独开 Activity）。
 *  - 「+」→ 底部弹出「内置文件管理器 / 系统文件管理器」
 *  - 每行 ↑ ↓ ✕，顺序即加载顺序，最多 20 个
 */
public class SoLibPage {

    private final Activity act;
    private final View root;
    private final List<SoStore.Entry> items = new ArrayList<>();
    private LibAdapter adapter;
    private TextView tvTitle, tvEmpty;
    private boolean inited;

    public SoLibPage(Activity a, View pageRoot) {
        act = a;
        root = pageRoot;
    }

    public void init() {
        if (inited) { reload(); return; }
        inited = true;
        tvTitle = root.findViewById(R.id.tv_title);
        tvEmpty = root.findViewById(R.id.tv_empty);
        ListView list = root.findViewById(R.id.list_so);
        View add = root.findViewById(R.id.btn_add);
        adapter = new LibAdapter();
        list.setAdapter(adapter);
        add.setOnClickListener(v -> showAddSheet());
        // 顶部「隐藏已加载库」：默认不勾选
        android.widget.CheckBox cb = root.findViewById(R.id.cb_hide_maps);
        if (cb != null) {
            cb.setChecked(act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                    .getBoolean("so_hide_maps", false));
            cb.setOnCheckedChangeListener((b, on) -> {
                act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean("so_hide_maps", on).apply();
                App.log("so_hide_maps -> " + on);
                LauncherActivity.toastOn(act, on ? "下次启动：加载后删除库文件（maps 里只留 deleted 记录）"
                        : "下次启动：库文件保留（maps 里能看到完整路径）");
            });
            View row = root.findViewById(R.id.row_hide_maps);
            if (row != null) row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
        }
        bindEngineSwitch();
        reload();
    }

    /** 左右两个方案：LSP 模块加载（默认）/ 外挂方案加载（dlopen/xDL 直接插） */
    private void bindEngineSwitch() {
        final android.content.SharedPreferences sp =
                act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE);
        android.widget.TextView lsp = root.findViewById(R.id.seg_lsp);
        android.widget.TextView xdl = root.findViewById(R.id.seg_xdl);
        if (lsp == null || xdl == null) return;
        paintEngine(sp.getString("so_engine", "lsp"), lsp, xdl);
        lsp.setOnClickListener(v -> {
            sp.edit().putString("so_engine", "lsp").apply();
            paintEngine("lsp", lsp, xdl);
            App.log("so_engine -> lsp");
            updateNote();
        });
        xdl.setOnClickListener(v -> {
            sp.edit().putString("so_engine", "xdl").apply();
            paintEngine("xdl", lsp, xdl);
            App.log("so_engine -> xdl");
            updateNote();
        });
    }

    private void paintEngine(String cur, android.widget.TextView lsp, android.widget.TextView xdl) {
        boolean isLsp = !"xdl".equals(cur);
        lsp.setTextColor(isLsp ? 0xFFEDEFF2 : 0xFF8B96A3);
        lsp.setBackgroundColor(isLsp ? 0xFF2A3B55 : 0xFF1B1D22);
        xdl.setTextColor(!isLsp ? 0xFFEDEFF2 : 0xFF8B96A3);
        xdl.setBackgroundColor(!isLsp ? 0xFF2A3B55 : 0xFF1B1D22);
    }

    /** 顶部说明：动态库走内置 LSP 模块，总开关关闭时整条链路不生效 */
    private void updateNote() {
        android.widget.TextView note = root.findViewById(R.id.tv_lsp_note);
        if (note == null) return;
        boolean lspOn = act.getSharedPreferences("launcher_prefs", android.content.Context.MODE_PRIVATE)
                .getBoolean("lsp_enabled", true);
        boolean isLsp = !"xdl".equals(act.getSharedPreferences("launcher_prefs",
                android.content.Context.MODE_PRIVATE).getString("so_engine", "lsp"));
        if (!isLsp) {
            note.setText("当前为外挂方案：由 dlopen/xDL 直接把库插进目标进程，不受 LSP 总开关限制");
            note.setTextColor(0xFFFFD479);
            return;
        }
        note.setText(lspOn
                ? "动态库由内置 LSP 模块在目标进程里加载（无需外部工具）"
                : "LSP 总开关已关闭：动态库不会加载，也不会进入目标进程");
        note.setTextColor(lspOn ? 0xFF7C8894 : 0xFFE05A5A);
    }

    public void reload() {
        if (!inited) return;
        updateNote();
        items.clear();
        try { items.addAll(SoStore.list(act)); } catch (Throwable t) { App.log("SoLibPage load failed", t); }
        adapter.notifyDataSetChanged();
        int on = 0;
        for (SoStore.Entry e : items) if (e.enabled) on++;
        tvTitle.setText("已选 " + items.size() + "/" + SoStore.MAX + " · 启用 " + on + " · 启动 3s 后加载");
        tvEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** 底部弹出：选择库文件来源 */
    private void showAddSheet() {
        if (items.size() >= SoStore.MAX) {
            LauncherActivity.toastOn(act, "最多 20 个库，先删一个再加");
            return;
        }
        final Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_add_so);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.5f;
            w.setAttributes(lp);
        }
        dlg.findViewById(R.id.opt_builtin).setOnClickListener(v -> {
            dlg.dismiss();
            try { act.startActivityForResult(new Intent(act, SoPickerActivity.class), LauncherActivity.REQ_PICK_SO); }
            catch (Throwable t) { App.log("open builtin picker failed", t); }
        });
        dlg.findViewById(R.id.opt_system).setOnClickListener(v -> {
            dlg.dismiss();
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                act.startActivityForResult(i, LauncherActivity.REQ_PICK_SO_SYSTEM);
            } catch (Throwable t) {
                App.log("open system picker failed", t);
                LauncherActivity.toastOn(act, "打不开系统文件管理器，改用内置");
            }
        });
        dlg.findViewById(R.id.opt_cancel).setOnClickListener(v -> dlg.dismiss());
        dlg.show();
    }

    /** 内置文件管理器返回的绝对路径 */
    public void addFromPath(String path) {
        if (path == null || path.isEmpty()) return;
        final String name = new File(path).getName();
        if (!name.toLowerCase(Locale.US).endsWith(".so")) {
            LauncherActivity.toastOn(act, "只能选 .so 动态库");
            return;
        }
        new Thread(() -> {
            String f = SoStore.add(act.getApplicationContext(), path, name);
            act.runOnUiThread(() -> {
                if (f == null) { LauncherActivity.toastOn(act, "添加失败：已满 20 个或文件不可读"); return; }
                reload();
                LauncherActivity.toastOn(act, "已添加 " + name);
            });
        }, "so-add").start();
    }

    /** 系统文件选择器返回的 uri */
    public void addFromUri(Uri uri) {
        if (uri == null) return;
        final String name = displayName(uri);
        if (!name.toLowerCase(Locale.US).endsWith(".so")) {
            LauncherActivity.toastOn(act, "只能选 .so 动态库");
            return;
        }
        new Thread(() -> {
            String f = SoStore.addFromUri(act.getApplicationContext(), uri, name);
            act.runOnUiThread(() -> {
                if (f == null) { LauncherActivity.toastOn(act, "添加失败：已满 20 个或读取失败"); return; }
                reload();
                LauncherActivity.toastOn(act, "已添加 " + name);
            });
        }, "so-add-uri").start();
    }

    private String displayName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = act.getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx);
                c.close();
            }
        } catch (Throwable ignored) { }
        if (name == null) {
            String p = uri.getPath();
            name = p == null ? "lib.so" : new File(p).getName();
        }
        return name;
    }

    private class LibAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) v = LayoutInflater.from(act).inflate(R.layout.item_so_lib, parent, false);
            SoStore.Entry e = items.get(pos);
            ((TextView) v.findViewById(R.id.tv_index)).setText(String.valueOf(pos + 1));
            TextView tvName = v.findViewById(R.id.tv_name);
            TextView tvDetail = v.findViewById(R.id.tv_detail);
            String tag = e.isBuiltin() ? "内置 · 默认加载" : e.file;
            if (e.isBuiltin()) {
                File bf = new File(SoStore.soDir(act), e.file);
                long len = bf.isFile() ? bf.length() : BuiltinSo.file(act).length();
                tvDetail.setText("内置库 · " + (len / 1024) + " KB · " + SoStore.DIR_NAME + "/");
            } else {
                File f = new File(SoStore.soDir(act), e.file);
                long len = f.isFile() ? f.length() : 0;
                tvDetail.setText((len / 1024) + " KB · " + tag);
            }
            tvName.setText(e.name);
            tvName.setTextColor(e.enabled ? 0xFFEDEFF2 : 0xFF7B828B);

            TextView tg = v.findViewById(R.id.btn_toggle);
            tg.setText(e.enabled ? "开" : "关");
            tg.setTextColor(e.enabled ? 0xFF6AA6FF : 0xFF7B828B);
            tg.setOnClickListener(x -> {
                SoStore.setEnabled(act, pos, !e.enabled);
                reload();
                LauncherActivity.toastOn(act, (e.enabled ? "已启用 " : "已禁用 ") + e.name);
            });

            v.findViewById(R.id.btn_up).setOnClickListener(x -> { SoStore.move(act, pos, pos - 1); reload(); });
            v.findViewById(R.id.btn_down).setOnClickListener(x -> { SoStore.move(act, pos, pos + 1); reload(); });
            TextView del = v.findViewById(R.id.btn_del);
            if (e.isBuiltin()) {
                del.setText("—");
                del.setTextColor(0xFF3A3F45);
                del.setOnClickListener(x -> LauncherActivity.toastOn(act, "内置库不能删除，用「关」禁用即可"));
            } else {
                del.setText("✕");
                del.setTextColor(0xFFE08C82);
                del.setOnClickListener(x -> {
                    SoStore.remove(act, pos);
                    reload();
                    LauncherActivity.toastOn(act, "已删除 " + e.name);
                });
            }
            v.findViewById(R.id.btn_up).setEnabled(pos > 0);
            v.findViewById(R.id.btn_down).setEnabled(pos < items.size() - 1);
            return v;
        }
    }
}
