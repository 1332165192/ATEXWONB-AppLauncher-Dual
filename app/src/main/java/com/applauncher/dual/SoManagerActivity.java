package com.applauncher.dual;

import com.carlos.R;
import com.carlos.common.App;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 动态库管理页（多库）：
 *  - 顶部「+」→ 底部弹出层选择「内置文件管理器 / 系统文件管理器」
 *  - 列表里可以上移、下移、删除，顺序就是分身进程里的加载顺序（最多 20 个）
 *  - 底部导航第三项是 LSP 模块，复用 LspModuleActivity
 */
public class SoManagerActivity extends Activity {

    private static final int REQ_PICK_BUILTIN = 4101;
    private static final int REQ_PICK_SYSTEM = 4102;

    private ListView listView;
    private TextView tvTitle, tvEmpty;
    private final List<SoStore.Entry> items = new ArrayList<>();
    private LibAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_so_manager);

        tvTitle = findViewById(R.id.tv_title);
        tvEmpty = findViewById(R.id.tv_empty);
        listView = findViewById(R.id.list_so);
        Button btnAdd = findViewById(R.id.btn_add);

        adapter = new LibAdapter();
        listView.setAdapter(adapter);

        btnAdd.setOnClickListener(v -> showAddSheet());
        Tabs.bind(this, Tabs.LIBS);

        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
    }

    private void load() {
        items.clear();
        try { items.addAll(SoStore.list(this)); } catch (Throwable t) { App.log("SoManager load failed", t); }
        if (adapter != null) adapter.notifyDataSetChanged();
        tvTitle.setText("已选 " + items.size() + "/" + SoStore.MAX + " · 启动 3s 后按序加载");
        tvEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        App.log("SoManager load " + items.size() + " libs");
    }

    /** 底部弹出：选择库文件来源 */
    private void showAddSheet() {
        if (items.size() >= SoStore.MAX) {
            toast("最多 20 个库，先删一个再加");
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_add_so);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.5f;
            w.setAttributes(lp);
        }
        dlg.findViewById(R.id.opt_builtin).setOnClickListener(v -> {
            dlg.dismiss();
            try { startActivityForResult(new Intent(this, SoPickerActivity.class), REQ_PICK_BUILTIN); }
            catch (Throwable t) { App.log("open builtin picker failed", t); toast("打开内置选择器失败"); }
        });
        dlg.findViewById(R.id.opt_system).setOnClickListener(v -> {
            dlg.dismiss();
            openSystemPicker();
        });
        dlg.findViewById(R.id.opt_cancel).setOnClickListener(v -> dlg.dismiss());
        dlg.show();
    }

    private void openSystemPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_PICK_SYSTEM);
        } catch (Throwable t) {
            App.log("open system picker failed", t);
            toast("打不开系统文件管理器，改用内置");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_PICK_BUILTIN) {
            String path = data.getStringExtra(SoPickerActivity.EXTRA_SO_PATH);
            if (path == null || path.isEmpty()) return;
            addFromPath(path);
        } else if (req == REQ_PICK_SYSTEM) {
            Uri uri = data.getData();
            if (uri == null) return;
            addFromUri(uri);
        }
    }

    private void addFromPath(final String path) {
        final File src = new File(path);
        final String name = src.getName();
        if (!name.toLowerCase(Locale.US).endsWith(".so")) { toast("只能选 .so 动态库"); return; }
        new Thread(() -> {
            String f = SoStore.add(getApplicationContext(), path, name);
            runOnUiThread(() -> {
                if (f == null) { toast("添加失败：已满 20 个或文件不可读"); return; }
                load();
                toast("已添加 " + name);
            });
        }, "so-add").start();
    }

    private void addFromUri(final Uri uri) {
        final String name = displayName(uri);
        if (!name.toLowerCase(Locale.US).endsWith(".so")) { toast("只能选 .so 动态库"); return; }
        new Thread(() -> {
            String f = SoStore.addFromUri(getApplicationContext(), uri, name);
            runOnUiThread(() -> {
                if (f == null) { toast("添加失败：已满 20 个或读取失败"); return; }
                load();
                toast("已添加 " + name);
            });
        }, "so-add-uri").start();
    }

    private String displayName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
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

    private void toast(String msg) {
        App.log("SoManager TOAST: " + msg);
        try {
            TextView tv = new TextView(this);
            tv.setText(msg);
            tv.setTextColor(0xFFECEFF1);
            tv.setTextSize(15);
            tv.setPadding(30, 20, 30, 20);
            tv.setBackgroundColor(android.graphics.Color.argb(240, 32, 32, 32));
            Toast t = new Toast(this);
            t.setDuration(Toast.LENGTH_SHORT);
            t.setView(tv);
            t.show();
        } catch (Throwable t) {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        }
    }

    private class LibAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) v = LayoutInflater.from(SoManagerActivity.this).inflate(R.layout.item_so_lib, parent, false);
            SoStore.Entry e = items.get(pos);
            TextView idx = v.findViewById(R.id.tv_index);
            TextView nm = v.findViewById(R.id.tv_name);
            TextView detail = v.findViewById(R.id.tv_detail);
            idx.setText(String.valueOf(pos + 1));
            nm.setText(e.name);
            File f = new File(SoStore.soDir(SoManagerActivity.this), e.file);
            long len = f.isFile() ? f.length() : 0;
            detail.setText((len / 1024) + " KB · " + e.file);
            v.findViewById(R.id.btn_up).setOnClickListener(x -> {
                SoStore.move(SoManagerActivity.this, pos, pos - 1);
                load();
            });
            v.findViewById(R.id.btn_down).setOnClickListener(x -> {
                SoStore.move(SoManagerActivity.this, pos, pos + 1);
                load();
            });
            v.findViewById(R.id.btn_del).setOnClickListener(x -> {
                SoStore.remove(SoManagerActivity.this, pos);
                load();
                toast("已删除 " + e.name);
            });
            v.findViewById(R.id.btn_up).setEnabled(pos > 0);
            v.findViewById(R.id.btn_down).setEnabled(pos < items.size() - 1);
            return v;
        }
    }
}
