package com.applauncher.dual;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.carlos.R;
import com.carlos.common.App;

import java.io.File;

/**
 * 设置页（底部导航第四项）：启动器全部配置集中在此。
 *  - 分身数据目录：Android/data（默认）/ Android/media / 自定义绝对路径
 *  - 库加载延迟
 *  - 腾讯系风险提示开关
 *  - 关于/引用与许可、注入日志路径
 */
public class SettingsActivity extends Activity {

    private static final String PREFS = "launcher_prefs";
    private SharedPreferences prefs;

    private View indData, indMedia;
    private TextView tvDirCustom, tvDelay, tvStealth, tvLogPath;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        indData = findViewById(R.id.ind_data);
        indMedia = findViewById(R.id.ind_media);
        tvDirCustom = findViewById(R.id.tv_dir_custom);
        tvDelay = findViewById(R.id.tv_delay);
        tvStealth = findViewById(R.id.tv_stealth);
        tvLogPath = findViewById(R.id.tv_log_path);

        findViewById(R.id.row_dir_data).setOnClickListener(v -> setMediaMode(false));
        findViewById(R.id.row_dir_media).setOnClickListener(v -> setMediaMode(true));
        findViewById(R.id.row_dir_custom).setOnClickListener(v -> askCustomDir());
        findViewById(R.id.row_delay).setOnClickListener(v -> askDelay());
        findViewById(R.id.row_stealth).setOnClickListener(v -> toggleStealth());
        findViewById(R.id.row_about).setOnClickListener(v -> {
            try { startActivity(new Intent(this, AboutActivity.class)); }
            catch (Throwable t) { App.log("open about failed", t); }
        });
        findViewById(R.id.row_log).setOnClickListener(v -> copyLogPath());

        tvLogPath.setText(new File(getFilesDir(), "inject.log").getAbsolutePath());
        Tabs.bind(this, Tabs.SETTINGS);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean media = prefs.getBoolean("ext_media_dir", false);
        indData.setVisibility(media ? View.INVISIBLE : View.VISIBLE);
        indMedia.setVisibility(media ? View.VISIBLE : View.INVISIBLE);
        String custom = prefs.getString("ext_media_custom_path", "");
        String root = ExtRoot.resolve(this);
        if (custom == null || custom.isEmpty()) {
            tvDirCustom.setText("当前生效：" + root
                    + (media ? "（Android/media 默认）" : "（Android/data 默认）"));
            tvDirCustom.setTextColor(0xFF8FE3F0);
        } else {
            tvDirCustom.setText(custom + "\n当前生效：" + root);
            tvDirCustom.setTextColor(0xFF8FE3F0);
        }
        int delay = prefs.getInt("inject_delay_ms", 3000);
        tvDelay.setText(String.format(java.util.Locale.US, "%.1fs", delay / 1000f));
        tvStealth.setText(prefs.getBoolean("tencent_warn", true) ? "开" : "关");
        tvStealth.setTextColor(prefs.getBoolean("tencent_warn", true) ? 0xFF00E5FF : 0xFF5E7385);
    }

    private void setMediaMode(boolean media) {
        prefs.edit().putBoolean("ext_media_dir", media).apply();
        App.log("settings: ext_media_dir=" + media);
        refresh();
        toast(media ? "已切到 Android/media，重启分身后生效" : "已切回 Android/data，重启分身后生效");
    }

    private void askCustomDir() {
        if (!prefs.getBoolean("ext_media_dir", false)) {
            toast("先切到 Android/media 模式，自定义目录才会生效");
            return;
        }
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setHint("/storage/emulated/0/Android/media/com.applauncher.dual");
        et.setText(prefs.getString("ext_media_custom_path", ""));
        et.setTextColor(0xFFECEFF1);
        et.setHintTextColor(0xFF607D8B);
        new AlertDialog.Builder(this)
                .setTitle("自定义数据目录")
                .setMessage("填一个能访问到的绝对路径；留空 = 用默认 Android/media/<包名>")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (p.isEmpty()) {
                        prefs.edit().remove("ext_media_custom_path").apply();
                        toast("已恢复默认 media 目录");
                        refresh();
                        return;
                    }
                    if (!p.startsWith("/")) { toast("必须是绝对路径"); return; }
                    File f = new File(p);
                    boolean okDir = f.isDirectory() || f.mkdirs();
                    if (!okDir) { toast("目录不可用（无权限或不能创建）：" + p); return; }
                    prefs.edit().putString("ext_media_custom_path", p).apply();
                    App.log("settings: ext_media_custom_path=" + p);
                    refresh();
                    toast("已保存：" + p + "（重启分身生效）");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askDelay() {
        final int[] opts = {2000, 3000, 4000, 5000, 7000};
        String[] labels = {"2.0s（激进）", "3.0s（默认）", "4.0s", "5.0s", "7.0s（保守）"};
        int checked = 1;
        for (int i = 0; i < opts.length; i++) if (opts[i] == prefs.getInt("inject_delay_ms", 3000)) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("库加载延迟")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    prefs.edit().putInt("inject_delay_ms", opts[which]).apply();
                    App.log("settings: inject_delay_ms=" + opts[which]);
                    d.dismiss();
                    refresh();
                })
                .show();
    }

    private void toggleStealth() {
        boolean on = !prefs.getBoolean("tencent_warn", true);
        prefs.edit().putBoolean("tencent_warn", on).apply();
        refresh();
        toast(on ? "腾讯系启动提示：开" : "腾讯系启动提示：关");
    }

    private void copyLogPath() {
        String p = tvLogPath.getText().toString();
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("inject.log", p));
            toast("路径已复制：" + p);
        } catch (Throwable t) {
            toast(p);
        }
    }

    private void toast(String msg) {
        App.log("Settings TOAST: " + msg);
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextColor(0xFFECEFF1);
        tv.setTextSize(14);
        tv.setPadding(32, 22, 32, 22);
        tv.setBackgroundColor(android.graphics.Color.argb(240, 18, 26, 34));
        Toast t = new Toast(this);
        t.setDuration(Toast.LENGTH_SHORT);
        t.setView(tv);
        t.show();
    }
}
