package com.applauncher.dual;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.carlos.R;
import com.carlos.common.App;

import java.io.File;
import java.util.Locale;

/**
 * 「设置」页（嵌在 LauncherActivity 里）：数据目录 / 延迟 / 风险提示 / 关于 / 日志。
 */
public class SettingsPage {

    private static final String PREFS = "launcher_prefs";

    private final Activity act;
    private final View root;
    private final SharedPreferences prefs;
    private TextView indData, indMedia, tvDirCustom, tvDelay, tvStealth, tvLogPath, tvLoadMode,
            tvVlocSum, tvLogSize, tvAutofix, tvDonorsState;
    private LinearLayout donorsList;
    private boolean inited;

    public SettingsPage(Activity a, View pageRoot) {
        act = a;
        root = pageRoot;
        prefs = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public void init() {
        if (inited) { refresh(); return; }
        inited = true;
        indData = root.findViewById(R.id.ind_data);
        indMedia = root.findViewById(R.id.ind_media);
        tvDirCustom = root.findViewById(R.id.tv_dir_custom);
        tvDelay = root.findViewById(R.id.tv_delay);
        tvStealth = root.findViewById(R.id.tv_stealth);
        tvLogPath = root.findViewById(R.id.tv_log_path);
        tvLoadMode = root.findViewById(R.id.tv_load_mode);
        tvLogPath.setText(new File(act.getFilesDir(), "inject.log").getAbsolutePath());
        tvDonorsState = root.findViewById(R.id.tv_donors_state);
        donorsList = root.findViewById(R.id.donors_list);
        renderDonors();

        root.findViewById(R.id.row_dir_data).setOnClickListener(v -> setMediaMode(false));
        root.findViewById(R.id.row_dir_media).setOnClickListener(v -> setMediaMode(true));
        root.findViewById(R.id.row_dir_custom).setOnClickListener(v -> askCustomDir());
        root.findViewById(R.id.row_delay).setOnClickListener(v -> askDelay());
        root.findViewById(R.id.row_load_mode).setOnClickListener(v -> askLoadMode());
        root.findViewById(R.id.row_stealth).setOnClickListener(v -> toggleStealth());
        root.findViewById(R.id.row_about).setOnClickListener(v -> {
            try { act.startActivity(new Intent(act, AboutActivity.class)); }
            catch (Throwable t) { App.log("open about failed", t); }
        });
        root.findViewById(R.id.row_log).setOnClickListener(v -> {
            LauncherActivity.toastOn(act, "正在打包日志…");
            new Thread(this::exportLog, "export-log").start();
        });
        tvVlocSum = root.findViewById(R.id.tv_vloc_sum);
        tvLogSize = root.findViewById(R.id.tv_log_size);
        root.findViewById(R.id.row_vloc).setOnClickListener(v -> {
            try {
                act.startActivity(new Intent(act, VirtualLocationActivity.class));
            } catch (Throwable t) {
                App.log("open vloc failed", t);
                LauncherActivity.toastOn(act, "打开失败：" + t);
            }
        });
        root.findViewById(R.id.row_clear_log).setOnClickListener(v -> askClearLog());
        tvAutofix = root.findViewById(R.id.tv_autofix_sum);
        root.findViewById(R.id.row_autofix).setOnClickListener(v -> showAutoFix());

        refresh();
    }

    public void refresh() {
        if (!inited) return;
        boolean media = prefs.getBoolean("ext_media_dir", false);
        indData.setText(media ? "" : "当前");
        indMedia.setText(media ? "当前" : "");
        String custom = prefs.getString("ext_media_custom_path", "");
        String root = ExtRoot.resolve(act);
        if (custom == null || custom.trim().isEmpty()) {
            tvDirCustom.setText("当前生效：" + root);
            tvDirCustom.setTextColor(0xFF6AA6FF);
        } else {
            tvDirCustom.setText(custom + "\n当前生效：" + root);
            tvDirCustom.setTextColor(0xFF6AA6FF);
        }
        int delay = prefs.getInt("inject_delay_ms", 3000);
        tvDelay.setText(String.format(Locale.US, "%.1fs", delay / 1000f));
        String mode = prefs.getString("so_load_mode", "seq");
        tvLoadMode.setText("seq".equals(mode) ? "顺序" : ("chain".equals(mode) ? "成功后再下一个" : "同时加载"));
        boolean warn = prefs.getBoolean("tencent_warn", true);
        tvStealth.setText(warn ? "开" : "关");
        tvStealth.setTextColor(warn ? 0xFF6AA6FF : 0xFF7B828B);

        if (tvVlocSum != null) {
            boolean von = prefs.getBoolean("vloc_enabled", true);
            double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
            double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
            String coords = (lat == 0 && lng == 0) ? "未设置"
                    : String.format(Locale.US, "%.6f, %.6f", lat, lng);
            tvVlocSum.setText((von ? "总开关开" : "总开关关") + " · " + coords + (lat == 0 && lng == 0 ? "" : "（点我修改）"));
        }
        if (tvLogSize != null) tvLogSize.setText("当前 " + human(logFilesTotal()));
        if (tvAutofix != null) {
            java.util.List<AutoHeal.Profile> ps = AutoHeal.all(act);
            int fixed = 0;
            for (AutoHeal.Profile pr : ps) if (pr.level != AutoHeal.LVL_FULL) fixed++;
            tvAutofix.setText(ps.isEmpty()
                    ? "暂无记录 · 崩溃后自动降级注入并重启"
                    : ("已记录 " + ps.size() + " 个应用，其中 " + fixed + " 个已降级 · 点我查看/恢复"));
        }
    }

    /** 自动修复档案：列出每个包名被降到哪一级、什么特征，支持一键恢复完整注入 */
    private void showAutoFix() {
        java.util.List<AutoHeal.Profile> ps = AutoHeal.all(act);
        StringBuilder sb = new StringBuilder();
        if (ps.isEmpty()) {
            sb.append("还没有记录。\n\n"
                    + "机制：启动成功后盯 30 秒，一旦发现 guest 进程崩了（含 :子进程），"
                    + "按崩溃特征自动把该应用的注入降一档（先摘 LSP 模块 / 再摘 native 库 / 最后纯净启动），"
                    + "然后自动重启，直到能起来为止；结果按包名记住，下次直接按这个级别启动。");
        } else {
            for (AutoHeal.Profile pr : ps) sb.append("· ").append(pr.toString()).append("\n\n");
            sb.append("说明：级别越低注入越少（完整注入 L0 ←→ 纯净 L3）。"
                    + "想重新试完整注入就点下面的「全部恢复」。");
        }
        new AlertDialog.Builder(act)
                .setTitle("自动修复记录")
                .setMessage(sb.toString().trim())
                .setPositiveButton("全部恢复完整注入", (d, w) -> {
                    AutoHeal.resetAll(act);
                    LauncherActivity.toastOn(act, "已恢复：下次启动按完整注入");
                    refresh();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static String human(long b) {
        if (b >= 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f GB", b / 1073741824f);
        if (b >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", b / 1048576f);
        if (b >= 1024L) return String.format(Locale.US, "%.0f KB", b / 1024f);
        return b + " B";
    }

    /** 待清理的日志文件集合：cache/log 下的全部 + 老位置兜底 */
    private java.util.List<File> logFiles() {
        java.util.List<File> fs = new java.util.ArrayList<>();
        File dir = LogStore.dir(act);
        File[] inside = dir.listFiles();
        if (inside != null) for (File f : inside) fs.add(f);
        // 老版本遗留（升级上来的设备还在 files/ 里）
        fs.add(new File(act.getFilesDir(), "inject.log"));
        fs.add(new File("/data/user/0/com.applauncher.dual/files/log.txt"));
        // 之前导出的 zip（缓存目录）
        try {
            File cache = act.getExternalCacheDir();
            File[] zips = cache == null ? null : cache.listFiles();
            if (zips != null) for (File z : zips)
                if (z.getName().startsWith("launcher-log-") && z.getName().endsWith(".zip")) fs.add(z);
        } catch (Throwable ignored) { }
        return fs;
    }

    private long logFilesTotal() {
        long sum = 0;
        for (File f : logFiles()) {
            try { if (f != null && f.isFile()) sum += f.length(); } catch (Throwable ignored) { }
        }
        return sum;
    }

    private void askClearLog() {
        long before = logFilesTotal();
        new AlertDialog.Builder(act)
                .setTitle("清除所有日志")
                .setMessage("会删除 inject.log、log.txt 以及之前导出的日志 zip（" + human(before)
                        + "）。删掉后如果还有问题就不好查了，建议先导出再清。")
                .setPositiveButton("清除", (d, w) -> {
                    int n = 0;
                    for (File f : logFiles()) {
                        try {
                            if (f != null && f.isFile() && f.delete()) n++;
                        } catch (Throwable ignored) { }
                    }
                    refresh();
                    LauncherActivity.toastOn(act, "已清除 " + n + " 个文件，释放 " + human(before));
                    App.log("clear all logs: " + n + " files, freed " + before);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setMediaMode(boolean media) {
        prefs.edit().putBoolean("ext_media_dir", media)
                .remove("ext_media_custom_path").apply();
        refresh();
        LauncherActivity.toastOn(act, (media ? "已切到 Android/media：" : "已切回 Android/data：")
                + ExtRoot.resolve(act) + "\n下一次分身启动生效（旧数据不会自动搬家）");
    }

    private void askCustomDir() {
        EditText et = new EditText(act);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setHint("/storage/emulated/0/Android/media/com.applauncher.dual");
        et.setText(prefs.getString("ext_media_custom_path", ""));
        new AlertDialog.Builder(act)
                .setTitle("自定义数据目录")
                .setMessage("填一个可访问的绝对路径，设置后立即写盘、下一次分身启动即用（无需重启启动器）；留空 = 按上面开关")
                .setView(et)
                .setPositiveButton("保存", (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (p.isEmpty()) {
                        prefs.edit().remove("ext_media_custom_path").apply();
                        refresh();
                        LauncherActivity.toastOn(act, "已清除自定义目录，按开关走");
                        return;
                    }
                    if (!p.startsWith("/")) { LauncherActivity.toastOn(act, "必须是绝对路径"); return; }
                    File f = new File(p);
                    if (!(f.isDirectory() || f.mkdirs())) {
                        LauncherActivity.toastOn(act, "目录不可用：" + p);
                        return;
                    }
                    prefs.edit().putString("ext_media_custom_path", p).apply();
                    refresh();
                    LauncherActivity.toastOn(act, "已保存，下一次分身启动即用");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askLoadMode() {
        String[] labels = {"顺序加载（失败也继续）", "等上一个加载成功再下一个", "同时加载（多线程并发）"};
        String[] keys = {"seq", "chain", "par"};
        String cur = prefs.getString("so_load_mode", "seq");
        int checked = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(cur)) checked = i;
        new AlertDialog.Builder(act)
                .setTitle("库加载方式")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    prefs.edit().putString("so_load_mode", keys[which]).apply();
                    d.dismiss();
                    refresh();
                    LauncherActivity.toastOn(act, "已设为：" + labels[which]);
                })
                .show();
    }

    private void askDelay() {
        final int[] opts = {2000, 3000, 4000, 5000, 7000};
        String[] labels = {"2.0s", "3.0s（默认）", "4.0s", "5.0s", "7.0s"};
        int checked = 1;
        for (int i = 0; i < opts.length; i++) if (opts[i] == prefs.getInt("inject_delay_ms", 3000)) checked = i;
        new AlertDialog.Builder(act)
                .setTitle("库加载延迟")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    prefs.edit().putInt("inject_delay_ms", opts[which]).apply();
                    d.dismiss();
                    refresh();
                })
                .show();
    }

    private void toggleStealth() {
        boolean on = !prefs.getBoolean("tencent_warn", true);
        prefs.edit().putBoolean("tencent_warn", on).apply();
        refresh();
        LauncherActivity.toastOn(act, on ? "腾讯系启动提醒：开" : "腾讯系启动提醒：关");
    }

    /**
     * 把正在跑的双开进程的 /proc/&lt;pid&gt;/maps 落成 cache/log/&lt;包名&gt;.txt（每次启动覆盖）。
     * 识别方式：遍历 /proc/&lt;pid&gt;/cmdline，cmdline 等于目标包名（如 com.mojang.minecraftpe），
     * 或者形如 宿主包名:pN，两者都认；进程已经退出就跳过（启动成功时已经存过一次）。
     */
    File dumpGuestMaps() {
        try {
            String pkg = act.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                    .getString("saved_package", null);
            if (pkg == null || pkg.trim().isEmpty()) pkg = "guest";
            int pid = findPidByCmdline(pkg);
            if (pid <= 0) {
                App.log("dumpGuestMaps: 目标进程未运行（用启动 5s 后存的快照）pkg=" + pkg);
                File old = LogStore.mapsFile(act, pkg);
                return old.isFile() && old.length() > 0 ? old : null;
            }
            long age = LogStore.procAgeSec(pid);
            if (age >= 0 && age < 6) {
                // 刚起来几秒，游戏主库还没 map 进来，抓了也是稀薄快照，别覆盖之前那份完整的
                App.log("dumpGuestMaps: 进程才活了 " + age + "s，跳过实时抓取（保留已有快照）");
                File old = LogStore.mapsFile(act, pkg);
                return old.isFile() && old.length() > 0 ? old : null;
            }
            int lines = LogStore.saveMaps(act, pkg, pid, "导出时实时抓");
            return lines > 0 ? LogStore.mapsFile(act, pkg) : null;
        } catch (Throwable t) {
            App.log("dumpGuestMaps failed", t);
            return null;
        }
    }

    /** 遍历 /proc/&lt;pid&gt;/cmdline，命中目标包名或宿主虚拟进程返回 pid */
    private int findPidByCmdline(String pkg) {
        File[] dirs = new File("/proc").listFiles();
        if (dirs == null) return -1;
        for (File d : dirs) {
            String n = d.getName();
            if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
            java.io.FileInputStream in = null;
            try {
                in = new java.io.FileInputStream(new File(d, "cmdline"));
                byte[] b = new byte[256];
                int len = in.read(b);
                if (len <= 0) continue;
                String cmd = new String(b, 0, len, "UTF-8");
                int z = cmd.indexOf(0);
                if (z > 0) cmd = cmd.substring(0, z);
                cmd = cmd.trim();
                if (cmd.equals(pkg) || cmd.startsWith(pkg + ":")) return Integer.parseInt(n);
                if (cmd.startsWith("com.applauncher.dual:p")) return Integer.parseInt(n);
            } catch (Throwable ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignored) { }
            }
        }
        return -1;
    }

    /** 点一下日志行：把 cache/log 下的日志 + maps 打成 zip（仅存储、不压缩），再走系统分享 */
    private void exportLog() {
        java.util.List<File> srcs = new java.util.ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        File dir = LogStore.dir(act);
        File[] inside = dir.listFiles();
        if (inside != null) for (File f : inside) {
            if (f.isFile() && f.length() > 0 && names.add(f.getName())) srcs.add(f);
        }
        // 兜底：软链接没建成的老版本 files/log.txt（和 cache/log/log.txt 是同一个文件时跳过，否则 zip 会重名爆掉）
        File legacyLog = new File(act.getFilesDir(), "log.txt");
        if (legacyLog.isFile() && legacyLog.length() > 0 && !names.contains(legacyLog.getName())) {
            try {
                File cached = LogStore.logTxt(act);
                if (!legacyLog.getCanonicalPath().equals(cached.getCanonicalPath())) {
                    srcs.add(legacyLog);
                    names.add(legacyLog.getName());
                }
            } catch (Throwable t) {
                App.log("exportLog: 比较 legacy log 路径失败", t);
            }
        }
        // 正在跑就实时抓 /proc/<pid>/maps；已经退出就用刚才存下的快照；都落成「包名.txt」
        try { dumpGuestMaps(); } catch (Throwable ignored) { }
        try {
            String pkg = act.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
                    .getString("saved_package", null);
            if (pkg != null) {
                File m = LogStore.mapsFile(act, pkg);
                if (m.isFile() && m.length() > 0 && names.add(m.getName())) srcs.add(m);
            }
        } catch (Throwable ignored) { }

        // 原生崩溃记录（libsoloader 的 crash.c 写的），在 files/ 里，不在 cache/log
        try {
            File nc = new File(act.getFilesDir(), "native-crash.txt");
            if (nc.isFile() && nc.length() > 0) {
                File dst = new File(LogStore.dir(act), "native-crash.txt");
                copyFile(nc, dst);
                if (dst.isFile() && dst.length() > 0 && names.add(dst.getName())) srcs.add(dst);
            }
        } catch (Throwable t) {
            App.log("exportLog: 拷 native-crash.txt 失败", t);
        }
        if (srcs.isEmpty()) {
            LauncherActivity.toastOn(act, "还没有日志（先启动一次分身）");
            return;
        }

        File out = null;
        try {
            String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(new java.util.Date());
            File base = act.getExternalCacheDir();
            if (base == null) base = act.getCacheDir();     // 个别机型外置缓存不可用
            if (base != null && !base.isDirectory()) base.mkdirs();
            out = new File(base, "launcher-log-" + ts + ".zip");
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    new java.io.FileOutputStream(out, false));
            try {
                zos.setMethod(java.util.zip.ZipOutputStream.STORED);   // 仅存储，不压缩
                java.util.Set<String> written = new java.util.HashSet<>();
                for (File f : srcs) {
                    String name = f.getName();
                    if (!written.add(name)) continue;              // 同名只放一份，否则 zip 会抛 duplicate entry
                    byte[] data = readAll(f);
                    if (data == null || data.length == 0) continue;
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    crc.update(data);
                    java.util.zip.ZipEntry e = new java.util.zip.ZipEntry(name);
                    e.setMethod(java.util.zip.ZipEntry.STORED);
                    e.setSize(data.length);
                    e.setCompressedSize(data.length);
                    e.setCrc(crc.getValue());
                    e.setTime(f.lastModified());
                    zos.putNextEntry(e);
                    zos.write(data);
                    zos.closeEntry();
                }
            } finally {
                try { zos.finish(); } catch (Throwable ignored) { }
                try { zos.close(); } catch (Throwable ignored) { }
            }
            App.log("exportLog: " + out.getAbsolutePath() + " " + out.length() + "B entries=" + srcs.size());
        } catch (Throwable t) {
            App.log("exportLog: 打 zip 失败 out=" + out, t);
            toastExportFail("打包失败：" + t + "  out=" + (out == null ? "null" : out.getAbsolutePath()));
            return;
        }

        final File fout = out;
        act.runOnUiThread(() -> {
            // 分享；分享失败也把路径告诉用户，不至于“导出失败”一头雾水
            try {
                android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(act,
                        act.getPackageName() + ".provider", fout);
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("application/zip");
                share.putExtra(Intent.EXTRA_STREAM, uri);
                share.putExtra(Intent.EXTRA_SUBJECT, fout.getName());
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                act.startActivity(Intent.createChooser(share, "导出日志（" + (fout.length() / 1024) + " KB）"));
            } catch (Throwable t) {
                App.log("exportLog: 分享失败，zip 已生成", t);
                toastExportFail("已生成 " + fout.getName() + "（" + (fout.length() / 1024)
                        + " KB），分享失败：" + t);
            }
        });
    }

    private void toastExportFail(final String msg) {
        try {
            act.runOnUiThread(() -> {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            act.getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("log", msg));
                } catch (Throwable ignored) { }
                LauncherActivity.toastOn(act, msg + "\n路径已复制到剪贴板");
            });
        } catch (Throwable ignored) { }
    }

    private static void copyFile(File src, File dst) {
        java.io.FileInputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            in = new java.io.FileInputStream(src);
            out = new java.io.FileOutputStream(dst, false);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Throwable t) {
            App.log("copyFile failed " + src, t);
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
            if (out != null) try { out.close(); } catch (Throwable ignored) { }
        }
    }

    private static byte[] readAll(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toByteArray();
        } catch (Throwable t) {
            App.log("readAll failed " + f, t);
            return null;
        }
    }

    // ---------------- 捐赠者名单 ----------------

    private void renderDonors() {
        if (donorsList == null) return;
        java.util.List<Donors.Donor> list = Donors.cached(act);
        donorsList.removeAllViews();
        if (list == null || list.isEmpty()) {
            if (tvDonorsState != null) tvDonorsState.setText("正在获取名单…");
        } else {
            if (tvDonorsState != null) {
                tvDonorsState.setText("共 " + list.size() + " 位 · 每次打开 App 自动更新");
            }
            for (Donors.Donor d : list) donorsList.addView(buildDonorRow(d));
        }
        // 名单只拉一次：App 启动时已经刷过，缓存为空时才补一次
        if (list == null || list.isEmpty()) {
            Donors.refresh(act, () -> act.runOnUiThread(this::renderDonorsOnce));
        }
    }

    private boolean donorsRenderedOnce;

    /** 只重绘一次，避免回调再触发刷新形成循环 */
    private void renderDonorsOnce() {
        if (donorsRenderedOnce) return;
        donorsRenderedOnce = true;
        renderDonors();
    }

    private View buildDonorRow(Donors.Donor d) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        ImageView iv = new ImageView(act);
        int s = dp(34);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.setMarginEnd(dp(10));
        iv.setLayoutParams(lp);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setClipToOutline(true);
        iv.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        iv.setBackgroundColor(0xFF23262B);
        row.addView(iv);
        Donors.loadAvatar(act, d, iv);

        LinearLayout text = new LinearLayout(act);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(act);
        name.setText(d.name);
        name.setTextColor(0xFFEDEFF2);
        name.setTextSize(14);
        text.addView(name);

        TextView sub = new TextView(act);
        String qq = d.qq == null ? "" : d.qq.trim();
        sub.setText(qq.length() >= 6
                ? "QQ " + qq.substring(0, 3) + "****" + qq.substring(qq.length() - 2)
                : "感谢支持");
        sub.setTextColor(0xFF7B828B);
        sub.setTextSize(11);
        text.addView(sub);

        row.addView(text);
        return row;
    }

    private int dp(int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }
}
