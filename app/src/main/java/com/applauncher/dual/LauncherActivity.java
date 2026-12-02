package com.applauncher.dual;

import com.carlos.R;
import com.carlos.common.App;
import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.client.ipc.VPackageManager;
import com.lody.virtual.os.VUserManager;
import com.lody.virtual.remote.InstalledAppInfo;
import com.lody.virtual.remote.VAppInstallerParams;
import com.lody.virtual.remote.VAppInstallerResult;

/**
 * 启动器主界面：
 *  - 记住上次选择的 App 和 SO，进入即可直接点“启动双开”
 *  - 单分身：只启动 user0 一个虚拟进程，绝不创建 user1 / 第二个克隆
 *  - 启动后延迟执行 SO 热加载（root: TInjector ptrace；无 root: VA 进程内 System.load 降级）
 *  - Toast 只在最终结果弹一次，中间过程全部写 files/log.txt
 */
public class LauncherActivity extends Activity {

    private static final int REQ_SELECT_APP = 2001;
    private static final int REQ_SELECT_SO = 2002;
    public static final int REQ_PICK_SO = 2003;
    public static final int REQ_PICK_SO_SYSTEM = 2004;
    private static final int REQ_PERMS = 3001;
    private static final String PKG = "com.mojang.minecraftpe";
    private static final String PREFS = "launcher_prefs";
    private static final String KEY_PKG = "saved_package";
    private static final String KEY_LABEL = "saved_label";
    private static final String KEY_SO_NAME = "saved_so_name";
    private static final String KEY_APK_PATH = "saved_apk_path";
    private static final String KEY_DISCLAIMER = "disclaimer_accepted";

    private TextView tvSelected, tvSo, tvInfo, tvInjectState, tvLspState, tvVlocState;
    private View busyOverlay; private TextView tvBusy;
    private View launchOverlay; private TextView tvLaunchStatus, tvLaunchSub;
    private LogTickerView tvLaunchLog;
    private android.widget.ScrollView svLaunchLog; // 旧的 ScrollView 容器已废弃（改为自绘 LogTickerView）
    private volatile boolean consoleRunning;
    private Thread consoleThread;
    private Button btnLaunch;
    private View rowInject, rowLspSwitch;
    private final AtomicBoolean launchInFlight = new AtomicBoolean(false);
    /** 本次启动临时不加载库（库把游戏干崩时的兜底纯净启动） */
    private volatile boolean skipInjectThisLaunch = false;
    private volatile long lastLaunchAt = 0L;
    private String selectedPkg, selectedLabel, soName;
    private SharedPreferences prefs;

    // ===== 内嵌四页 + 固定底部导航 =====
    private static final int PAGE_LAUNCH = 0, PAGE_LIBS = 1, PAGE_LSP = 2, PAGE_SETTINGS = 3;
    private View[] pages;
    private int currentPage = PAGE_LAUNCH;
    private SoLibPage soLibPage;
    private LspPage lspPage;
    private SettingsPage settingsPage;

    /** 整个界面（尤其启动日志滚动）用设备支持的最高刷新率 */
    private void enableMaxRefreshRate() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return;
            android.view.Window w = getWindow();
            android.view.Display d = w.getWindowManager().getDefaultDisplay();
            android.view.Display.Mode best = null;
            android.view.Display.Mode[] modes = d.getSupportedModes();
            float bestRate = 0f;
            if (modes != null) {
                for (android.view.Display.Mode m : modes) {
                    if (m.getRefreshRate() > bestRate) { bestRate = m.getRefreshRate(); best = m; }
                }
            }
            if (best == null) bestRate = d.getRefreshRate();
            if (android.os.Build.VERSION.SDK_INT >= 23 && best != null) {
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                w.setAttributes(lp);
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                // View#setFrameRate 是 API 30 的隐藏/新方法，编译期没有符号，用反射兜底
                final float rate = Math.max(bestRate, 60f);
                final android.view.View decor = w.getDecorView();
                new Thread(() -> {
                    try {
                        java.lang.reflect.Method m = android.view.View.class
                                .getDeclaredMethod("setFrameRate", float.class, int.class);
                        m.setAccessible(true);
                        m.invoke(decor, rate, 1);
                        App.log("display: decor.setFrameRate(" + rate + ") ok");
                    } catch (Throwable ignore) {
                        App.log("display: decor.setFrameRate 不可用，仅依赖 preferredDisplayModeId");
                    }
                }).start();
            }
            App.log("display: maxRefreshRate=" + bestRate + "Hz");
        } catch (Throwable t) {
            App.log("display: 设置最高刷新率失败（不影响功能）", t);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.launcher_main);
        enableMaxRefreshRate();
        LogStore.ensure(this);
        // 每次打开 App 刷新一次捐赠者名单（后台线程，走国内镜像）
        Donors.refresh(this, null);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        // 多库加载：只有初始化过才用 3 秒默认，用户在设置里改过的值要保留
        if (!prefs.contains("inject_delay_ms")) {
            prefs.edit().putInt("inject_delay_ms", 3000).apply();
        }
        App.log("LauncherActivity env: " + Compat.deviceLine());

        tvSelected = findViewById(R.id.tv_selected);
        tvSo = findViewById(R.id.tv_so);
        tvInfo = findViewById(R.id.tv_info);
        tvInjectState = findViewById(R.id.tv_inject_state);
        tvLspState = findViewById(R.id.tv_lsp_state);
        btnLaunch = findViewById(R.id.btn_launch);
        rowInject = findViewById(R.id.row_inject);
        rowLspSwitch = findViewById(R.id.row_lsp_switch);
        Button btnSelect = findViewById(R.id.btn_select);

        // 恢复上次选择
        selectedPkg = prefs.getString(KEY_PKG, null);
        selectedLabel = prefs.getString(KEY_LABEL, null);
        soName = prefs.getString(KEY_SO_NAME, null);
        if (selectedPkg == null) selectedPkg = PKG;
        // 老版本 files/so 的库搬到 files/libso（目录即清单），并把内置库也放进去
        SoStore.migrateLegacy(getApplicationContext());
        BuiltinSo.ensure(getApplicationContext());
        if (!BuiltinSo.isCustom(this)) {
            // 默认就用 apk 里内置的 libchook，用户不选也能直接启动
            soName = BuiltinSo.DISPLAY;
            ensureBuiltinSoAsync(false);
        }
        updateInjectUI();
        if (rowInject != null) rowInject.setOnClickListener(v -> setInjectEnabled(!injectEnabled()));
        if (rowLspSwitch != null) rowLspSwitch.setOnClickListener(v -> {
            boolean on = !lspEnabled();
            prefs.edit().putBoolean("lsp_enabled", on).apply();
            App.log("launcher: lsp_enabled=" + on);
            updateLspSwitchUI();
        });
        updateLspSwitchUI();
        tvVlocState = findViewById(R.id.tv_vloc_state);
        View rowVloc = findViewById(R.id.row_vloc_switch);
        if (rowVloc != null) rowVloc.setOnClickListener(v -> {
            boolean on = !prefs.getBoolean("vloc_enabled", true);
            prefs.edit().putBoolean("vloc_enabled", on).apply();
            App.log("vloc_enabled -> " + on);
            updateVlocSwitchUI();
            toastOnce(on ? "模拟定位已开启（已保存的坐标启动时生效）" : "模拟定位已关闭（所有坐标不生效）");
        });
        updateVlocSwitchUI();
        busyOverlay = findViewById(R.id.busy_overlay);
        tvBusy = findViewById(R.id.tv_busy);
        launchOverlay = findViewById(R.id.launch_overlay);
        tvLaunchStatus = null;   // 启动界面只剩整屏日志，状态文字/转圈已移除
        tvLaunchSub = null;
        tvLaunchLog = findViewById(R.id.tv_launch_log);
        svLaunchLog = null;
        if (launchOverlay != null) {
            // 启动失败时点一下就能收起，回到启动页
            launchOverlay.setOnClickListener(v -> {
                if (launchFailed) hideLaunchOverlay();
            });
        }
        updateUI();

        setupPagesAndNav();

        btnSelect.setOnClickListener(v -> {
            Intent i = new Intent(this, LauncherAppListActivity.class);
            startActivityForResult(i, REQ_SELECT_APP);
        });
        btnLaunch.setOnClickListener(v -> { healDepth = 0; launchDual(false); });
        // 长按 = 明确要重启分身；普通点击永远只保留一个
        btnLaunch.setOnLongClickListener(v -> { healDepth = 0; launchDual(true); return true; });

        requestPermissionsIfNeeded();
        showDisclaimerIfNeeded();
    }

    /** 四个页面叠在 FrameLayout 里，底部导航固定不动，切换只做淡入淡出 */
    private void setupPagesAndNav() {
        pages = new View[]{
                findViewById(R.id.page_launch),
                findViewById(R.id.page_libs),
                findViewById(R.id.page_lsp),
                findViewById(R.id.page_settings)
        };
        soLibPage = new SoLibPage(this, pages[PAGE_LIBS]);
        lspPage = new LspPage(this, pages[PAGE_LSP]);
        settingsPage = new SettingsPage(this, pages[PAGE_SETTINGS]);

        View[] tabs = new View[]{
                findViewById(R.id.tab_launch),
                findViewById(R.id.tab_libs),
                findViewById(R.id.tab_lsp),
                findViewById(R.id.tab_settings)
        };
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            if (tabs[i] != null) tabs[i].setOnClickListener(v -> showPage(idx));
        }
        showPage(PAGE_LAUNCH);
    }

    /** 只改可见性 + 160ms 淡入淡出，不重建页面、不整屏翻转 */
    private void showPage(int idx) {
        if (pages == null || idx < 0 || idx >= pages.length) return;
        if (!pages[idx].isShown() || currentPage != idx) {
            View cur = pages[currentPage];
            View next = pages[idx];
            if (cur == next) return;
            next.setAlpha(0f);
            next.setVisibility(View.VISIBLE);
            next.animate().alpha(1f).setDuration(160).start();
            cur.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                cur.setVisibility(View.GONE);
                cur.setAlpha(1f);
            });
        }
        currentPage = idx;
        paintNav(idx);
        onPageShown(idx);
    }

    private void onPageShown(int idx) {
        switch (idx) {
            case PAGE_LAUNCH:
                try { updateInjectUI(); updateUI(); } catch (Throwable ignored) { }
                break;
            case PAGE_LIBS:
                try { soLibPage.init(); } catch (Throwable t) { App.log("libs page init failed", t); }
                break;
            case PAGE_LSP:
                try { lspPage.onShow(); } catch (Throwable t) { App.log("lsp page init failed", t); }
                break;
            case PAGE_SETTINGS:
                try { settingsPage.init(); } catch (Throwable t) { App.log("settings page init failed", t); }
                break;
            default:
                break;
        }
    }

    private void paintNav(int idx) {
        int[] labels = {R.id.lbl_launch, R.id.lbl_libs, R.id.lbl_lsp, R.id.lbl_settings};
        for (int i = 0; i < labels.length; i++) {
            TextView lbl = findViewById(labels[i]);
            if (lbl == null) continue;
            lbl.setTextColor(i == idx ? 0xFFEDEFF2 : 0xFF7B828B);
            lbl.setTypeface(null, i == idx ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
        }
    }

    @Override
    public void onBackPressed() {
        if (currentPage != PAGE_LAUNCH) {
            showPage(PAGE_LAUNCH);
            return;
        }
        super.onBackPressed();
    }

    /** 全类共用的轻提示（自定义 Toast 样式，深色底） */
    static void toastOn(android.content.Context ctx, String msg) {
        App.log("TOAST: " + msg);
        if (ctx instanceof Activity) {
            Activity a = (Activity) ctx;
            a.runOnUiThread(() -> {
                try {
                    TextView tv = new TextView(a);
                    tv.setText(msg);
                    tv.setTextColor(0xFFEDEFF2);
                    tv.setTextSize(14);
                    tv.setPadding(36, 24, 36, 24);
                    tv.setBackgroundColor(android.graphics.Color.argb(238, 27, 30, 34));
                    android.widget.Toast t = new android.widget.Toast(a);
                    t.setDuration(android.widget.Toast.LENGTH_SHORT);
                    t.setView(tv);
                    t.show();
                } catch (Throwable th) {
                    android.widget.Toast.makeText(a, msg, android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        try { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show(); }
        catch (Throwable ignored) { }
    }

    private boolean lspEnabled() {
        return prefs.getBoolean("lsp_enabled", true);
    }

    private void updateLspSwitchUI() {
        if (tvLspState == null) return;
        boolean on = lspEnabled();
        int n = 0;
        try { n = LspHooks.selectedCount(this); } catch (Throwable ignored) { }
        tvLspState.setText(on ? "已开启（" + n + "）" : "已关闭");
        tvLspState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
    }

    /** 首次进入：强制阅读免责声明，10 秒倒计时结束后「确定」才从灰变蓝可点 */
    private void showDisclaimerIfNeeded() {
        if (prefs.getBoolean(KEY_DISCLAIMER, false)) {
            maybeAskAppListPermission();
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_disclaimer);
        dlg.setCancelable(false);
        dlg.setCanceledOnTouchOutside(false);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.92f);
            w.setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.CENTER);
        }

        final Button agree = dlg.findViewById(R.id.btn_disc_agree);
        styleAgreeButton(agree, false);
        final android.os.Handler handler = new android.os.Handler(Looper.getMainLooper());
        final int[] left = {10};
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || !dlg.isShowing()) return;
                if (left[0] > 0) {
                    agree.setText("确定（" + left[0] + " 秒）");
                    left[0]--;
                    handler.postDelayed(this, 1000);
                } else {
                    agree.setText("确定");
                    agree.setEnabled(true);
                    styleAgreeButton(agree, true);
                }
            }
        };
        handler.post(tick);

        agree.setOnClickListener(v -> {
            prefs.edit().putBoolean(KEY_DISCLAIMER, true).apply();
            try { dlg.dismiss(); } catch (Throwable ignored) { }
            maybeAskAppListPermission();
        });
        try {
            dlg.show();
        } catch (Throwable t) {
            // 弹窗失败不能把用户卡死在首屏：直接放行，下次启动再尝试
            App.log("disclaimer show failed", t);
            maybeAskAppListPermission();
        }
    }

    private void styleAgreeButton(Button b, boolean enabled) {
        if (b == null) return;
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(getResources().getDisplayMetrics().density * 10);
        g.setColor(enabled ? 0xFF1E88E5 : 0xFF3C3C3C);
        b.setBackground(g);
        b.setTextColor(enabled ? 0xFFFFFFFF : 0xFF9E9E9E);
    }

    /** 首次进来自检「获取应用列表」权限，只问一次；拒绝也不影响其它功能 */
    private void maybeAskAppListPermission() {
        if (prefs.getBoolean("asked_applist_perm", false)) return;
        if (AppListPermission.canSeeOthers(this)) {
            prefs.edit().putBoolean("asked_applist_perm", true).apply();
            return;
        }
        prefs.edit().putBoolean("asked_applist_perm", true).apply();
        new android.app.AlertDialog.Builder(this)
                .setTitle("需要「获取应用列表」权限")
                .setMessage("系统现在只让本应用看到它自己，应用列表会是空的。\n"
                        + "开启「获取应用列表」权限后就能直接选应用；不开启也可以手动输入包名，"
                        + "其它功能照常。")
                .setPositiveButton("去开启", (d, w) -> {
                    if (!AppListPermission.openSettings(this))
                        toastOnce("打不开权限页，请到「设置-应用-权限」里手动开");
                })
                .setNegativeButton("以后再说", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        try { updateInjectUI(); } catch (Throwable ignored) { }
        try { updateUI(); } catch (Throwable ignored) { }
        try { if (currentPage != PAGE_LAUNCH) onPageShown(currentPage); } catch (Throwable ignored) { }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_SELECT_APP) {
            String pkg = data.getStringExtra(LauncherAppListActivity.EXTRA_PACKAGE);
            String label = data.getStringExtra(LauncherAppListActivity.EXTRA_LABEL);
            if (pkg != null) {
                selectedPkg = pkg;
                selectedLabel = label;
                String apkPath = data.getStringExtra(LauncherAppListActivity.EXTRA_APK_PATH);
                prefs.edit().putString(KEY_PKG, pkg).putString(KEY_LABEL, label)
                        .putString(KEY_APK_PATH, apkPath).apply();
                App.log("selected app saved: " + pkg + " apk=" + apkPath);
                updateUI();
            }
        } else if (req == REQ_PICK_SO) {
            // 内置文件管理器选完库 → 加进多库列表
            String path = data.getStringExtra(SoPickerActivity.EXTRA_SO_PATH);
            if (path != null && !path.isEmpty()) {
                soLibPage.addFromPath(path);
            } else if (data.getBooleanExtra(SoPickerActivity.EXTRA_BUILTIN, false)) {
                useBuiltinSo();
            }
        } else if (req == REQ_PICK_SO_SYSTEM) {
            soLibPage.addFromUri(data.getData());
        } else if (req == REQ_SELECT_SO) {
            if (data.getBooleanExtra(SoPickerActivity.EXTRA_BUILTIN, false)) {
                useBuiltinSo();
                return;
            }
            String path = data.getStringExtra(SoPickerActivity.EXTRA_SO_PATH);
            if (path != null && !path.isEmpty()) {
                copySoFromPath(path);
            } else {
                // 兼容旧的系统文件选择器返回值
                Uri uri = data.getData();
                if (uri != null) copySoToCache(uri);
            }
        }
    }

    /**
     * 数据目录开关。内部私有目录（/data/user/0/...）兼容性最好；
     * 切到 Android/media 后文件管理器能直接看到，但 media 走 FUSE，
     * Minecraft 这类用 LevelDB 存档的游戏会报 "IO error: Invalid argument (22)" 进不去世界。
     */
    private boolean extMediaDir() {
        return prefs.getBoolean("ext_media_dir", false);
    }

    private void updateDataDirUI(Button b) {
        b.setText(extMediaDir() ? "数据目录: Android/media（可见）" : "数据目录: 内部私有（兼容最佳）");
        b.setTextColor(extMediaDir() ? 0xFF80CBC4 : 0xFFFFCC80);
    }

    private void showDataDirDialog(Button b) {
        boolean on = extMediaDir();
        String cur = on
                ? "/storage/emulated/0/Android/media/com.applauncher.dual"
                : "/data/user/0/com.applauncher.dual/files/vm";
        String msg = "当前: " + cur + "\n\n"
                + "外部（Android/media）优点：文件管理器/电脑能直接打开分身数据。\n"
                + "缺点：Android/media 走 FUSE，Minecraft（及所有用 LevelDB 存档的游戏）"
                + "在外部目录下会打不开世界（IO error 22），必须用内部目录才能进游戏。\n\n"
                + "切换到外部后，新的写入落到 media；旧数据不会自动搬家，需要的话手动拷。"
                + "切换对下次启动生效。";
        new android.app.AlertDialog.Builder(this)
                .setTitle(on ? "改用内部目录？" : "改用 Android/media？")
                .setMessage(msg)
                .setPositiveButton(on ? "改用内部" : "改用外部", (d, w) -> {
                    prefs.edit().putBoolean("ext_media_dir", !on).apply();
                    App.log("ext_media_dir -> " + !on);
                    updateDataDirUI(b);
                    toastOnce(!on ? "已切到 Android/media，重启分身后生效"
                            : "已切回内部目录，重启分身后生效");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 注入开关：某些游戏自带 bytehook/shadowhook，和 VA 的 native hook 冲突会 SIGSEGV，可临时关掉 */
    private boolean injectEnabled() {
        return prefs.getBoolean("inject_enabled", true);
    }

    private void setInjectEnabled(boolean on) {
        prefs.edit().putBoolean("inject_enabled", on).apply();
        if (!on) clearInjectFlag();
        App.log("inject_enabled -> " + on);
        updateInjectUI();
        toastOnce(on ? "注入已开启" : "注入已关闭，本次启动不加载 SO");
    }

    private void clearInjectFlag() {
        for (File dir : new File[]{getCacheDir(), getFilesDir()}) {
            try {
                File f = new File(dir, "auto_inject.so");
                if (f.exists()) App.log("clearInjectFlag delete=" + f.delete() + " " + f.getAbsolutePath());
            } catch (Throwable t) { App.log("clearInjectFlag failed", t); }
        }
    }

    private void updateInjectUI() {
        if (tvInjectState == null) return;
        boolean on = injectEnabled();
        int n = enabledLibCount();
        tvInjectState.setText(on ? "已开启（加载 " + n + " 个）" : "已关闭");
        tvInjectState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
    }

    /** 只统计「启用」的库：列表里被单独关掉的库不该再算进全局开关的个数 */
    private int enabledLibCount() {
        int n = 0;
        try {
            for (SoStore.Entry e : SoStore.list(this)) if (e.enabled) n++;
        } catch (Throwable ignored) { }
        return n;
    }

    /** 启动页「模拟定位」总开关的状态文案 */
    private void updateVlocSwitchUI() {
        if (tvVlocState == null) return;
        boolean on = prefs.getBoolean("vloc_enabled", true);
        double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
        double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
        boolean has = lat != 0 || lng != 0;
        tvVlocState.setText(on
                ? (has ? String.format(java.util.Locale.US, "已开启 %.4f, %.4f", lat, lng) : "已开启（未选点）")
                : "已关闭");
        tvVlocState.setTextColor(on ? 0xFF6AA6FF : 0xFF7B828B);
    }

    /** 列表扫描时的居中转圈遮罩 */
    public void showBusy(String text) {
        runOnUiThread(() -> {
            if (tvBusy != null && text != null) tvBusy.setText(text);
            if (busyOverlay != null) busyOverlay.setVisibility(View.VISIBLE);
        });
    }

    public void hideBusy() {
        runOnUiThread(() -> { if (busyOverlay != null) busyOverlay.setVisibility(View.GONE); });
    }

    private volatile boolean launchFailed;

    /** 进入「启动中」界面：中间状态 + 转圈，底部左侧滚动实时启动日志 */
    private void showLaunchOverlay() {
        launchFailed = false;
        runOnUiThread(() -> {
            if (launchOverlay == null) return;
            if (tvLaunchStatus != null) tvLaunchStatus.setText("正在启动中…");
            if (tvLaunchSub != null) tvLaunchSub.setText("首次启动会慢一些，启动日志在下面滚动");
            if (tvLaunchLog != null) tvLaunchLog.clear();
            launchOverlay.setVisibility(View.VISIBLE);
            startConsole();
        });
    }

    private void hideLaunchOverlay() {
        runOnUiThread(() -> {
            stopConsole();
            if (launchOverlay != null) launchOverlay.setVisibility(View.GONE);
        });
    }

    /** 成功/失败都要能改状态，失败时保留界面让用户看到原因 */
    private void setLaunchStatus(final String status, final String sub, final boolean failed) {
        launchFailed = failed;
        runOnUiThread(() -> {
            if (tvLaunchStatus != null) tvLaunchStatus.setText(status);
            if (tvLaunchSub != null) tvLaunchSub.setText(sub);
        });
    }

    /** 实时 tail files/log.txt：新行逐条追加给 LogTickerView（自绘滚动，不再整段 setText） */
    private void startConsole() {
        stopConsole();
        consoleRunning = true;
        consoleThread = new Thread(() -> {
            File f = LogStore.currentLogTxt(this);
            long pos = f.exists() ? f.length() : 0;
            while (consoleRunning) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) { break; }
                try {
                    if (!f.exists()) continue;
                    long len = f.length();
                    if (len < pos) { pos = 0; }   // 日志被清空/轮转
                    if (len == pos) continue;
                    final java.util.ArrayList<String> added = new java.util.ArrayList<>();
                    java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
                    try {
                        raf.seek(pos);
                        byte[] buf = new byte[(int) Math.min(len - pos, 256 * 1024)];
                        int n = raf.read(buf);
                        if (n > 0) {
                            pos += n;
                            String chunk = new String(buf, 0, n, "UTF-8");
                            for (String line : chunk.split("\n")) {
                                if (line.trim().isEmpty()) continue;
                                added.add(line);
                            }
                        }
                    } finally {
                        try { raf.close(); } catch (Throwable ignored) { }
                    }
                    if (added.isEmpty()) continue;
                    runOnUiThread(() -> {
                        if (tvLaunchLog == null) return;
                        for (String line : added) tvLaunchLog.addLine(line);
                    });
                } catch (Throwable ignored) { }
            }
        }, "launch-console");
        consoleThread.start();
    }

    /** 按级别染色：错误红、警告黄、普通白 */
    private android.text.SpannableStringBuilder colorizeLog(String text) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        if (text == null || text.isEmpty()) return sb;
        int normal = 0xFFE8EBEF, warn = 0xFFFFD479, err = 0xFFFF6B6B;
        for (String line : text.split("\n", -1)) {
            int start = sb.length();
            sb.append(line);
            int color = normal;
            String low = line.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("failed") || low.contains("error") || low.contains("exception")
                    || low.contains("fatal") || low.contains("crash") || low.contains("abort")
                    || low.contains("失败") || low.contains("崩溃") || low.contains("异常")
                    || low.contains("ret=-") || low.contains("ret = -")) {
                color = err;
            } else if (low.contains("warn") || low.contains("skip") || low.contains("忽略")
                    || low.contains("退回") || low.contains("fallback") || low.contains("跳过")) {
                color = warn;
            }
            sb.setSpan(new android.text.style.ForegroundColorSpan(color), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append("\n");
        }
        return sb;
    }

    private void stopConsole() {        consoleRunning = false;
        Thread t = consoleThread;
        consoleThread = null;
        if (t != null) t.interrupt();
    }

    /** 启动前把已保存的坐标下发给这个包（总开关关着就确保它是关闭状态） */    private void applyVlocBeforeLaunch(String pkg) {
        try {
            boolean on = prefs.getBoolean("vloc_enabled", true);
            double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
            double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
            if (!on || lat == 0 || lng == 0) {
                VirtualLocationActivity.closeFor(pkg);
                App.log("vloc: disabled -> close for " + pkg);
                return;
            }
            VirtualLocationActivity.applyToTarget(pkg, lat, lng);
            InjectLog.w(this, "vloc apply pkg=" + pkg + " " + lat + "," + lng);
        } catch (Throwable t) { App.log("vloc apply failed", t); }
    }

    /** 切回内置库（用户也可以随时选自己的库把内置库顶掉） */
    private void useBuiltinSo() {
        BuiltinSo.markBuiltin(this);
        soName = BuiltinSo.DISPLAY;
        updateUI();
        ensureBuiltinSoAsync(true);
    }

    /** 释放内置 libmchook.so 到 cache/temp.so + 写 auto_inject.so 标记 */
    private void ensureBuiltinSoAsync(boolean toast) {
        final Context ctx = getApplicationContext();
        new Thread(() -> {
            File f = BuiltinSo.ensure(ctx);
            App.log("ensureBuiltinSo: " + (f == null ? "null" : f.getAbsolutePath()
                    + " len=" + f.length() + " readable=" + f.canRead()));
            runOnUiThread(() -> {
                updateUI();
                if (toast) toastOnce("已使用内置库 " + BuiltinSo.ASSET);
            });
        }, "builtin-so").start();
    }

    private void copySoToCache(Uri uri) {
        final String srcDesc = String.valueOf(uri);
        final String displayName = getDisplayName(uri);
        new Thread(() -> {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) { App.log("openInputStream null: " + uri); return; }
                doCopySo(in, displayName, srcDesc);
            } catch (Throwable t) {
                App.log("copySoToCache FAILED", t);
                runOnUiThread(() -> toastOnce("SO 复制失败，看 log.txt"));
            }
        }, "copy-so").start();
    }

    // 自带文件浏览页返回绝对路径；启动器在这里再校验一次后缀必须是 .so
    private void copySoFromPath(String path) {
        File src = new File(path);
        final String displayName = src.getName();
        if (!displayName.toLowerCase(java.util.Locale.US).endsWith(".so")) {
            App.log("copySoFromPath reject non-so: " + path);
            toastOnce("只能选择 .so 动态库文件");
            return;
        }
        if (!src.isFile() || !src.canRead()) {
            App.log("copySoFromPath unreadable: " + path);
            toastOnce("SO 文件不可读，看 log.txt");
            return;
        }
        final String srcDesc = path;
        new Thread(() -> {
            try {
                doCopySo(new java.io.FileInputStream(path), displayName, srcDesc);
            } catch (Throwable t) {
                App.log("copySoFromPath FAILED", t);
                runOnUiThread(() -> toastOnce("SO 复制失败，看 log.txt"));
            }
        }, "copy-so").start();
    }

    private void doCopySo(InputStream in, String displayName, String srcDesc) throws Exception {
        File cache = getCacheDir();
        File files = getFilesDir();
        App.log("doCopySo: cache=" + cache.getAbsolutePath() + " exists=" + cache.exists()
                + " canWrite=" + cache.canWrite() + " | files=" + files.getAbsolutePath()
                + " exists=" + files.exists() + " canWrite=" + files.canWrite());

        File target = resolveWritableTarget(cache, files);
        FileOutputStream out = new FileOutputStream(target, false);
        byte[] buf = new byte[65536];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        out.flush(); out.close(); in.close();
        target.setReadable(true, false);

        writeFlag();
        BuiltinSo.markCustom(this);   // 用户自己选了库，内置默认库让位
        prefs.edit().putString(KEY_SO_NAME, displayName).apply();
        App.log("copySoToCache: " + srcDesc + " -> " + target.getAbsolutePath()
                + " (" + total + " bytes), name=" + displayName);
        runOnUiThread(() -> { soName = displayName; updateUI(); toastOnce("SO 已保存: " + displayName); });
    }

    /** cache/temp.so 为首选（用户指定路径）；不可写时删除重建，仍失败则回退 files/temp.so */
    private File resolveWritableTarget(File cache, File files) {
        File primary = new File(cache, "temp.so");
        try {
            if (primary.exists()) {
                App.log("target exists: len=" + primary.length()
                        + " canWrite=" + primary.canWrite() + " canRead=" + primary.canRead());
                if (!primary.canWrite()) {
                    boolean deleted = primary.delete();
                    App.log("target not writable, delete=" + deleted + " (root-owned leftover?)");
                }
            }
            if (!cache.exists()) App.log("cache.mkdirs=" + cache.mkdirs());
            FileOutputStream probe = new FileOutputStream(primary, false);
            probe.close();
            App.log("primary target OK: " + primary.getAbsolutePath());
            return primary;
        } catch (Throwable t) {
            App.log("primary target FAILED -> fallback to files/", t);
        }
        File fallback = new File(files, "temp.so");
        try {
            if (fallback.exists() && !fallback.canWrite()) fallback.delete();
            FileOutputStream probe = new FileOutputStream(fallback, false);
            probe.close();
            App.log("fallback target OK: " + fallback.getAbsolutePath());
            return fallback;
        } catch (Throwable t) {
            App.log("fallback target FAILED", t);
            throw new RuntimeException("no writable directory for temp.so", t);
        }
    }

    /** 开关标记两个目录都写，保证虚拟进程无论从哪读都能看到 */
    private void writeFlag() {
        for (File dir : new File[]{getCacheDir(), getFilesDir()}) {
            try {
                File f = new File(dir, "auto_inject.so");
                if (!f.exists()) { FileOutputStream o = new FileOutputStream(f); o.write(0); o.close(); }
                App.log("writeFlag: " + f.getAbsolutePath() + " exists=" + f.exists());
            } catch (Throwable t) { App.log("writeFlag failed in " + dir, t); }
        }
    }

    /** 优先 cache（用户指定路径），若 files 里的副本更新则用 files */
    private File findSoFile() {
        File a = new File(getCacheDir(), "temp.so");
        File b = new File(getFilesDir(), "temp.so");
        if (!a.exists()) return b;
        if (!b.exists()) return a;
        return (b.lastModified() > a.lastModified()) ? b : a;
    }

    private File findFlagFile() {
        File a = new File(getCacheDir(), "auto_inject.so");
        if (a.exists()) return a;
        return new File(getFilesDir(), "auto_inject.so");
    }

    private String getDisplayName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx);
                c.close();
            }
        } catch (Throwable ignored) {}
        if (name == null) {
            String p = uri.getPath();
            name = p == null ? "temp.so" : new File(p).getName();
        }
        return name;
    }

    private void updateUI() {
        tvSelected.setText((selectedLabel != null ? selectedLabel + "\n" : "") + selectedPkg);
        int libCount = 0;
        String primary = null;
        int enabledCount = 0;
        try {
            java.util.List<SoStore.Entry> libs = SoStore.list(this);
            libCount = libs.size();
            for (SoStore.Entry e : libs) {
                if (e.enabled) {
                    enabledCount++;
                    if (primary == null) primary = e.name;
                }
            }
        } catch (Throwable ignored) { }
        if (libCount > 0) {
            tvSo.setText("SO: 启用 " + enabledCount + " / 共 " + libCount + " 个"
                    + (primary != null ? " · 首个 " + primary : ""));
        } else {
            tvSo.setText("SO: " + (soName != null ? soName : "未选择"));
        }
        try {
            String info = "延迟 " + injectDelayMs() + "ms · 注入 " + (injectEnabled() ? "开" : "关")
                    + " · XP " + (lspEnabled() ? "开" : "关") + "（已选 " + LspHooks.selectedCount(this) + "）";
            File tmp = findSoFile();
            info += "\n" + (tmp.exists() ? "temp.so " + (tmp.length() / 1024) + "KB" : "temp.so 无")
                    + " · 单分身 user0";
            tvInfo.setText(info);
        } catch (Throwable t) { tvInfo.setText(""); }
        updateLspSwitchUI();
        updateInjectUI();
    }

    private int injectDelayMs() {
        try { return prefs.getInt("inject_delay_ms", 3000); } catch (Throwable ignored) { return 3000; }
    }

    private int soLibCount() {
        try { return SoStore.list(this).size(); } catch (Throwable t) { return 0; }
    }

    // ===== 最终只弹一次 Toast；中间信息全部写 log.txt =====
    private void toastOnce(String msg) {
        App.log("TOAST: " + msg);
        if (Looper.myLooper() == Looper.getMainLooper()) showDarkToast(msg);
        else runOnUiThread(() -> showDarkToast(msg));
    }

    private void showDarkToast(String msg) {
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

    // ===== VA 引擎/用户准备 =====
    private void ensureSecondUser() {
        try {
            int count = VUserManager.get().getUserCount();
            App.log("VA user count=" + count);
            if (count < 2) {
                com.lody.virtual.os.VUserInfo u = VUserManager.get().createUser("分身", 0);
                App.log("createUser(分身) -> " + (u == null ? "null" : ("id=" + u.id)));
            }
        } catch (Throwable t) { App.log("ensureSecondUser failed", t); }
    }

    /**
     * 启动前清理旧进程 —— 关键是「等它真的死掉」。
     * VA 的 killAppByPkg 是异步的，旧进程可能还在跑 native 析构（几秒）。
     * 以前只 sleep 300ms 就 startActivity，VA 会以为该包进程还活着，
     * 只是把旧任务提到前台 → 旧进程随后死掉 → 表现就是「第一次启动没反应，回启动器再点一次就好了」。
     */
    private void cleanStale(String pkg) {
        long t0 = android.os.SystemClock.uptimeMillis();
        int alive = findRunningGuestPid();
        if (alive <= 0) {
            App.log("cleanStale: no guest process, skip");
            return;
        }
        App.log("cleanStale: kill guest pid=" + alive);
        try { VActivityManager.get().killAppByPkg(pkg, 0); } catch (Throwable t) { App.log("kill user0 failed", t); }
        if (!waitGuestGone(4000)) {
            App.log("cleanStale: still alive after 4s, second kill");
            try { VActivityManager.get().killAppByPkg(pkg, 0); } catch (Throwable t) { App.log("kill user0 retry failed", t); }
            if (!waitGuestGone(2000)) {
                App.log("cleanStale: still alive, force proceed anyway");
            }
        }
        App.log("cleanStale done in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
    }

    /** 轮询直到分身进程消失；返回 true=已消失 */
    private boolean waitGuestGone(long timeoutMs) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            if (findRunningGuestPid() <= 0) return true;
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        }
        return findRunningGuestPid() <= 0;
    }

    /** 进程在观察窗口内消失：尽量抓死因（crash buffer / tombstone / dmesg 能读就读） */
    private void probeDeath(int pid) {
        App.log("probeDeath pid=" + pid + " begin");
        String[] cmds = {
                "logcat -d -b crash -t 40",
                "logcat -d -b main -t 60 -s libc DEBUG AndroidRuntime linker",
                "dmesg -T | grep -iE 'kill|segfault|" + pid + "' | tail -20",
                "ls -l /data/tombstones/ | tail -5"
        };
        for (String cmd : cmds) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                int n = 0;
                while ((line = br.readLine()) != null && n < 40) { sb.append(line).append(" | "); n++; }
                p.waitFor();
                String out = sb.toString().trim();
                App.log("probe[" + cmd + "] => " + (out.isEmpty() ? "(empty / no permission)" : out));
            } catch (Throwable t) {
                App.log("probe[" + cmd + "] failed: " + t);
            }
        }
        // 我们自己装的原生崩溃捕获：guest 里 SIGSEGV/SIGABRT 时写下的现场
        try {
            java.io.File f = new java.io.File(getFilesDir(), "native-crash.txt");
            if (f.isFile()) {
                StringBuilder sb = new StringBuilder();
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                String line; int n = 0;
                while ((line = br.readLine()) != null && n < 40) { sb.append(line).append(" | "); n++; }
                br.close();
                App.log("probe[native-crash.txt] => " + sb.toString() );
            }
        } catch (Throwable t) { App.log("probe[native-crash.txt] failed: " + t); }
        App.log("probeDeath pid=" + pid + " end");
    }

    /** 轮询直到分身进程出现；返回 pid，超时返回 -1 */
    private int waitGuestPid(long timeoutMs) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < timeoutMs) {
            int pid = findRunningGuestPid();
            if (pid > 0) {
                App.log("waitGuestPid: appeared pid=" + pid + " after "
                        + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                return pid;
            }
            try { Thread.sleep(250); } catch (InterruptedException ignored) { }
        }
        return -1;
    }

    /** 观察窗口内进程是否稳定存活；返回 true=稳定 */
    /**
     * 启动成功 5 秒后：遍历 /proc/<pid>/cmdline 找到目标包名的进程，
     * 读它的 /proc/<pid>/maps 覆盖写到 cache/log/<包名>.txt（包名变了自然就是新文件名）。
     */
    private void startMapsSnapshot(final String pkg) {
        new Thread(() -> {
            sleepQuiet(5000);
            try {
                int pid = findPidByCmdline(pkg);
                if (pid <= 0) {
                    App.log("mapsSnap: 5s 后没找到进程 pkg=" + pkg + "（可能已退出）");
                    return;
                }
                LogStore.saveMaps(this, pkg, pid, "启动成功5s");
            } catch (Throwable t) {
                App.log("mapsSnap failed", t);
            }
        }, "maps-snapshot").start();
    }

    /** 按 cmdline 找进程：等于目标包名，或宿主虚拟进程（com.applauncher.dual:pN） */
    private int findPidByCmdline(String pkg) {
        File[] dirs = new File("/proc").listFiles();
        if (dirs == null) return -1;
        int fallback = -1;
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
                if (cmd.startsWith("com.applauncher.dual:p") && fallback < 0) fallback = Integer.parseInt(n);
            } catch (Throwable ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignored) { }
            }
        }
        return fallback;
    }

    // ===== 自动修复（自愈）：启动成功后盯 30 秒，崩了就识别特征、降级注入、自动重启 =====
    private volatile int healDepth = 0;
    private static final int MAX_HEAL_DEPTH = 2;

    /** 当前所有 guest 进程（com.applauncher.dual:pN / 改名后的 xxx(分身)） */
    private java.util.Set<Integer> guestPids() {
        java.util.Set<Integer> s = new java.util.HashSet<>();
        File[] ds = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
        if (ds == null) return s;
        for (File d : ds) {
            String cmd = readCmdline(new File(d, "cmdline"));
            if (cmd.startsWith("com.applauncher.dual:p") || cmd.startsWith("com.applauncher.dual(分身)")) {
                try { s.add(Integer.parseInt(d.getName())); } catch (Throwable ignored) { }
            }
        }
        return s;
    }

    private void startAutoHealWatch(final String pkg, final int gen) {
        new Thread(() -> {
            sleepQuiet(400);          // 等 guest 的各个子进程都 fork 出来
            final java.util.Set<Integer> snap = guestPids();
            final long since = System.currentTimeMillis();
            App.log("AutoHeal: watch begin pkg=" + pkg + " pids=" + snap
                    + " level=" + AutoHeal.level(this, pkg));
            boolean allGone = false;
            for (int i = 0; i < 60; i++) {           // 30 秒 × 500ms
                if (launchGen != gen) { App.log("AutoHeal: watch aborted (gen changed)"); return; }
                sleepQuiet(500);
                AutoHeal.Crash cr = AutoHeal.scanCrash(this, pkg, since, snap);
                if (cr != null) { doAutoRepair(pkg, cr); return; }
                java.util.Set<Integer> now = guestPids();
                if (!snap.isEmpty() && now.isEmpty()) { allGone = true; break; }
            }
            if (allGone) {
                AutoHeal.Crash cr = AutoHeal.scanCrash(this, pkg, since, snap);
                if (cr == null) cr = AutoHeal.scanLinkError(this, pkg, since);
                if (cr == null) cr = new AutoHeal.Crash(AutoHeal.SIG_NATIVE_OTHER,
                        "guest 进程全部消失，日志里没有崩溃栈", 0);
                doAutoRepair(pkg, cr);
                return;
            }
            int lv = AutoHeal.level(this, pkg);
            AutoHeal.recordOk(this, pkg);
            App.log("AutoHeal: watch ok pkg=" + pkg + " level=" + lv + "（30 秒无崩溃）");
        }, "autofix-watch").start();
    }

    /** 识别到崩溃：按特征把注入级别降一档，杀掉 guest 再自动重启一次 */
    private void doAutoRepair(final String pkg, final AutoHeal.Crash cr) {
        final int cur = AutoHeal.level(this, pkg);
        final int nl = AutoHeal.nextLevel(cur, cr.sig);
        App.log("AutoHeal: crash pkg=" + pkg + " sig=" + cr.sig + " detail=" + cr.detail
                + " level " + cur + " -> " + nl + " healDepth=" + healDepth);
        if (nl < 0) {
            InjectLog.w(this, "AutoHeal: " + pkg + " 已降到纯净启动仍然崩溃（" + cr.sig + "），停手");
            runOnUiThread(() -> {
                toastOnce("已降到纯净启动仍然崩：" + cr.sig + "（多半是分身框架与该 App 不兼容）");
                setLaunchStatus("启动后崩溃",
                        "特征：" + cr.detail + "\n自动修复已到底（纯净启动），不再重启", true);
            });
            return;
        }
        if (healDepth >= MAX_HEAL_DEPTH) {
            App.log("AutoHeal: 修复链到上限，停止自动重启（档案已保存，下次按新级别启动）");
            return;
        }
        healDepth++;
        AutoHeal.recordFix(this, pkg, nl, cr.sig, cr.detail);
        runOnUiThread(() -> toastOnce("检测到崩溃，已自动修复：改成「" + AutoHeal.describe(nl) + "」并重启"));
        new Thread(() -> {
            try { VActivityManager.get().killAppByPkg(pkg, 0); }
            catch (Throwable t) { App.log("AutoHeal: kill guest failed", t); }
            waitGuestGone(4000);
            sleepQuiet(1000);
            runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) launchDual(true); });
        }, "autofix-relaunch").start();
    }

    private boolean watchGuestStable(int pid, long windowMs, int gen) {
        long t0 = android.os.SystemClock.uptimeMillis();
        while (android.os.SystemClock.uptimeMillis() - t0 < windowMs) {
            if (launchGen != gen) {
                App.log("watchGuestStable: cancelled by user action");
                return true; // 用户手动接管了，不当作失败
            }
            int now = findRunningGuestPid();
            if (now <= 0) {
                App.log("watchGuestStable: pid=" + pid + " disappeared after "
                        + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                probeDeath(pid);
                return false;
            }
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
        }
        App.log("watchGuestStable: alive after " + windowMs + "ms, ok");
        return true;
    }

    /** 指定 pid 是否还活着（读 /proc/<pid>/cmdline，能读到就还活着） */
    private boolean isPidAlive(int pid) {
        if (pid <= 0) return false;
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(new java.io.File("/proc/" + pid + "/cmdline"));
            return in.read() >= 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 引擎没就绪时先等它，别一上来就 startActivity（冷启动第一次最容易失败） */
    private boolean ensureEngineReady() {
        for (int i = 0; i < 6; i++) {
            try { if (VirtualCore.get().isEngineLaunched()) return true; } catch (Throwable t) { App.log("isEngineLaunched failed", t); }
            try {
                App.log("ensureEngineReady: waiting engine, round " + (i + 1));
                VirtualCore.get().waitForEngine();
            } catch (Throwable t) { App.log("waitForEngine failed", t); }
            try { if (VirtualCore.get().isEngineLaunched()) return true; } catch (Throwable ignored) { }
            try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
        }
        App.log("ensureEngineReady: TIMEOUT, continue anyway");
        return false;
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private int launchUserDirect(int userId, String pkg) {
        Context context = VirtualCore.get().getContext();
        VPackageManager pm = VPackageManager.get();
        Intent resolve = new Intent("android.intent.action.MAIN");
        resolve.addCategory("android.intent.category.INFO");
        resolve.setPackage(pkg);
        List<ResolveInfo> ris = pm.queryIntentActivities(resolve, resolve.resolveType(context), 0, userId);
        if (ris == null || ris.isEmpty()) {
            resolve = new Intent("android.intent.action.MAIN");
            resolve.addCategory("android.intent.category.LAUNCHER");
            resolve.setPackage(pkg);
            ris = pm.queryIntentActivities(resolve, resolve.resolveType(context), 0, userId);
        }
        if (ris == null || ris.isEmpty()) { App.log("resolve empty for user=" + userId); return -1; }
        ActivityInfo info = ris.get(0).activityInfo;
        App.log("resolved user=" + userId + " -> " + info.packageName + "/" + info.name);
        Intent intent = new Intent(resolve);
        intent.setFlags(0x10000000);
        intent.setClassName(info.packageName, info.name);
        int r = VActivityManager.get().startActivity(intent, userId);
        App.log("startActivity user=" + userId + " ret=" + r + " (0=START_SUCCESS)");
        return r;
    }

        private volatile int launchGen = 0;
    private static final int MAX_AUTO_RETRY = 4;

    private void setLaunchButtonEnabled(final boolean on) {
        runOnUiThread(() -> { if (btnLaunch != null) btnLaunch.setEnabled(on); });
    }

    /** 腾讯系应用每次启动都先弹风险提示（force=true 的内部重试不再弹） */
    private void askTencentRiskThenLaunch(final String pkg, final Runnable onContinue) {
        if (pkg == null || !pkg.toLowerCase(java.util.Locale.ROOT).contains("tencent")
                || !prefs.getBoolean("tencent_warn", true)) {
            onContinue.run();
            return;
        }
        App.log("tencent warn pkg=" + pkg);
        runOnUiThread(() -> new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("风险提示")
                .setMessage("此程序为腾讯的APP，启动可能会导致您的账号被封号或存在风控不可控因素。\n\n仍要继续启动吗？")
                .setPositiveButton("仍要启动", (d, w) -> onContinue.run())
                .setNegativeButton("取消", (d, w) -> { })
                .setCancelable(true)
                .show());
    }

    /** 单分身启动：只保留 user0 的一个虚拟进程；失败自动重试，最多 3 次 */
    private void launchDual(boolean force) {
        if (!force) {
            askTencentRiskThenLaunch(selectedPkg, () -> launchDual(true));
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        if (!launchInFlight.compareAndSet(false, true)) {
            App.log("launchDual IGNORED: already in flight (fast double tap)");
            return;
        }
        if (!force && now - lastLaunchAt < 1500L) {
            App.log("launchDual IGNORED: cooldown " + (now - lastLaunchAt) + "ms");
            launchInFlight.set(false);
            return;
        }
        lastLaunchAt = now;
        final int gen = ++launchGen;   // 用户每次点击都作废上一轮自动重试
        setLaunchButtonEnabled(false);

        final String pkg = selectedPkg;
        App.log("=== launchDual begin pkg=" + pkg + " force=" + force + " gen=" + gen + " (SINGLE USER0 ONLY) ===");
        // 先切到「启动中」界面，日志从这里开始滚
        showLaunchOverlay();

        // 只在「双开用户空间(user0)」里判断：目标 App 在我们自己的 VA 里有没有在跑。
        // 不再用 root killall -9 全局查杀，否则实体机上的同名进程会被一起干掉。
        boolean already = isSelectedAppRunning(pkg);
        if (!force && already) {
            App.log("launchDual: " + pkg + " already running in user0 -> ask restart");
            launchInFlight.set(false);
            hideLaunchOverlay();
            runOnUiThread(() -> {
                if (btnLaunch != null) btnLaunch.setEnabled(true);
                askRestartRunning(-1);
            });
            return;
        }

        new Thread(() -> {
            boolean ok = false;
            String why = "未知原因";
            int attempt = 0;
            try {
                // 进入工作线程就把 'in flight' 闩交出去：后续每一轮自己 CAS，
                // 用户中途手动点击会 bump gen 并 CAS 成功，自动重试自动让位。
                launchInFlight.set(false);
                ensureEngineReady();
                while (attempt < MAX_AUTO_RETRY) {
                    if (launchGen != gen) { App.log("launch loop: cancelled by user"); hideLaunchOverlay(); return; }
                    attempt++;
                    App.log("=== launch attempt " + attempt + "/" + MAX_AUTO_RETRY + " ===");
                    if (!launchInFlight.compareAndSet(false, true)) {
                        App.log("auto retry skipped: user took over");
                        hideLaunchOverlay();
                        return;
                    }
                    boolean started = launchOnce(gen, attempt);
                    launchInFlight.set(false);
                    setLaunchButtonEnabled(true);
                    if (launchGen != gen) { hideLaunchOverlay(); return; }
                    if (!started) {
                        why = "startActivity 被 VA 拒绝";
                        App.log("attempt " + attempt + ": " + why);
                        sleepQuiet(1000);
                        continue;
                    }
                    // 兜底：等进程真的出现，再观察一段时间确认它没被秒杀
                    int pid = waitGuestPid(8000);
                    if (pid <= 0) {
                        why = "8 秒内没有分身进程出现";
                        App.log("attempt " + attempt + ": " + why);
                        continue;
                    }
                    if (!watchGuestStable(pid, 8000, gen)) {
                        why = "进程起来后立刻消失（被 VA/系统杀掉或崩溃）";
                        App.log("attempt " + attempt + ": " + why);
                        sleepQuiet(1500);   // 给系统 reaper / VA 一点时间收尾，再重试
                        continue;
                    }
                    if (injectEnabled()) verifyInjected(pid);
                    // 二次确认：很多崩是"看着活了 8 秒，实际下一秒就没了"，这里再等 1.5 秒复检
                    sleepQuiet(1500);
                    if (launchGen != gen) { hideLaunchOverlay(); return; }
                    if (!isPidAlive(pid)) {
                        why = "确认存活时进程已消失（崩溃或被清理）";
                        App.log("attempt " + attempt + ": " + why + " pid=" + pid);
                        sleepQuiet(1200);
                        continue;
                    }
                    ok = true;
                    break;
                }
                // 所有尝试都失败：如果你开了库注入，那大概率是库把游戏干掉了，
                // 这里再用"纯净模式"（本次不加载任何库）启动一次，至少让你能进游戏。
                if (!ok && injectEnabled() && launchGen == gen) {
                    App.log("=== 全部尝试失败，改用纯净模式（不加载库）启动一次 ===");
                    InjectLog.w(this, "fallback: 关闭本次库注入，纯净启动");
                    skipInjectThisLaunch = true;
                    attempt++;
                    try {
                        if (launchOnce(gen, attempt)) {
                            int pid = waitGuestPid(8000);
                            if (pid > 0 && watchGuestStable(pid, 8000, gen)) {
                                ok = true;
                                why = "INJECT_CRASH_FALLBACK";
                            }
                        }
                    } catch (Throwable t) {
                        App.log("纯净模式启动失败", t);
                    } finally {
                        skipInjectThisLaunch = false;
                    }
                }
            } catch (Throwable t) {
                App.log("launchDual FAILED", t);
                why = "异常 " + t;
            } finally {
                launchInFlight.set(false);
                setLaunchButtonEnabled(true);
            }

            final boolean fok = ok;
            final int fattempt = attempt;
            final String fwhy = why;
            App.log("launch result: ok=" + fok + " attempts=" + fattempt + " why=" + fwhy);

            if (fok) {
                final String fpkg = pkg;
                // 自动修复：启动成功后盯 30 秒，进程崩了自动识别特征 + 降级注入 + 重启
                startAutoHealWatch(fpkg, gen);
                final boolean pureMode = "INJECT_CRASH_FALLBACK".equals(fwhy);
                // 记下这次成功的注入延迟，下次直接从这个值起步（纯净模式不算）
                if (!pureMode) {
                    try {
                        int used = getSharedPreferences("launcher_prefs", MODE_PRIVATE)
                                .getInt("inject_delay_used", 0);
                        if (used > 0) getSharedPreferences("launcher_prefs", MODE_PRIVATE)
                                .edit().putInt("inject_delay_ok", used).apply();
                        InjectLog.w(this, "成功，记住 inject_delay_ok=" + used);
                    } catch (Throwable ignored) { }
                }
                if (!pureMode) {
                    new Thread(() -> {
                        sleepQuiet(2000);
                        doSoInject(fpkg);
                    }, "inject-after-launch").start();
                }
                // 启动成功后等 5 秒（等所有 so 加载完），把目标进程的 maps 存成 cache/log/<包名>.txt
                startMapsSnapshot(fpkg);
                runOnUiThread(() -> {
                    if (pureMode) {
                        toastOnce("库注入把游戏弄崩了，已用纯净模式启动（本次未加载任何库）");
                        setLaunchStatus("已启动（未加载库）",
                                "库导致崩溃，已纯净启动。检查库本身后再试。", false);
                    } else {
                        toastOnce("已启动 1 个分身 (user0)");
                        setLaunchStatus("已启动", "正在进入 " + (selectedLabel == null ? fpkg : selectedLabel) + " …", false);
                    }
                    updateUI();
                });
                // 让用户先看到启动完毕的状态，再收起界面
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(LauncherActivity.this::hideLaunchOverlay, 1500);
            } else {
                runOnUiThread(() -> {
                    toastOnce("启动失败（自动重试 " + fattempt + " 次）：" + fwhy + "，请再手动点一次");
                    setLaunchStatus("启动失败", "自动重试 " + fattempt + " 次仍失败：" + fwhy + "\n点任意位置返回", true);
                });
            }
        }, "dual-launch").start();
    }

    /** 单次尝试：确认引擎 -> 清理旧克隆 -> 免拷贝安装 -> 清理残留进程 -> 拉起 */
    private void applyVirtualStorage(String pkg) {
        try {
            boolean on = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("vs_enabled", true);
            if (!on) {
                App.log("VS: vs_enabled=false, skip (VA default android_data redirect)");
                return;
            }
            String root = ExtRoot.prepare(this, pkg);
            ExtRoot.sweepDupAsync(root);
            App.log("VS root mode=" + (ExtRoot.isCustom(this) ? "custom"
                    : (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("ext_media_dir", false)
                    ? "media" : "data")) + " -> " + root);
            java.io.File dir = new java.io.File(root);
            if (!dir.exists() && !dir.mkdirs()) {
                App.log("VS: mkdirs failed -> " + root);
            }
            // VS 整卡映射后，guest 的 Android/{data,media,obb}/<pkg> 都要落在这里，
            // 但 AAR 只会预建 Android/{data,media,obb} 这层，分包目录得我们自己建，
            // 否则 guest 里 stat/open 直接 ENOENT（就是探针 exists=false 的原因）
            String[] pre = new String[]{
                    root + "/Android/data/" + pkg + "/files",
                    root + "/Android/media/" + pkg,
                    root + "/Android/obb/" + pkg
            };
            for (String p : pre) {
                java.io.File f = new java.io.File(p);
                if (!f.exists() && !f.mkdirs()) App.log("VS: mkdirs failed -> " + p);
            }
            com.lody.virtual.client.ipc.VirtualStorageManager vsm =
                    com.lody.virtual.client.ipc.VirtualStorageManager.get();
            vsm.setVirtualStorage(pkg, 0, root);
            vsm.setVirtualStorageState(pkg, 0, true);
            String got = vsm.getVirtualStorage(pkg, 0);
            boolean vsOn = vsm.isVirtualStorageEnable(pkg, 0);
            App.log("VS enabled? " + vsOn + " path=" + got);
            InjectLog.w(this, "VS pkg=" + pkg + " on=" + vsOn + " root=" + got);
        } catch (Throwable t) {
            App.log("VS setup failed", t);
            InjectLog.w(this, "VS setup failed: " + t);
        }
    }

    private boolean launchOnce(int gen, int attempt) {
        try {
            String pkg = selectedPkg;
            App.log("VA user count=" + VUserManager.get().getUserCount() + " (only user0 is used)");
            removeSecondUserLeftovers(pkg);

            String apkPath = resolveApkPath(pkg);
            App.log("apkPath=" + apkPath);

            boolean installed = VirtualCore.get().isAppInstalled(pkg);
            boolean dynamic = false;
            if (installed) {
                InstalledAppInfo info = VirtualCore.get().getInstalledAppInfo(pkg, 0);
                dynamic = info != null && info.dynamic;
                App.log("existing install: dynamic=" + dynamic);
            }
            if (!installed || !dynamic) {
                if (!installed) {
                    App.log("install(dynamic/no-copy) begin pkg=" + pkg);
                } else {
                    App.log("convert to dynamic(no-copy) pkg=" + pkg);
                }
                VAppInstallerParams params =
                        new VAppInstallerParams(VAppInstallerParams.MODE_FULL_INSTALL);
                if (installed) {
                    // 已装过（旧版本是拷贝模式）：跳过版本比较，强制转成 dynamic，数据目录保留
                    params.addInstallFlags(VAppInstallerParams.FLAG_INSTALL_OVERRIDE_NO_CHECK);
                }
                VAppInstallerResult res =
                        VirtualCore.get().installPackage(Uri.parse("package:" + pkg), params);
                App.log("install result: pkg=" + (res == null ? "null" : res.packageName)
                        + " status=" + (res == null ? "null" : res.status));
                if (res == null || res.status != VAppInstallerResult.STATUS_SUCCESS) {
                    final int st = res == null ? -1 : res.status;
                    runOnUiThread(() -> toastOnce("安装失败 status=" + st + "，看 log.txt"));
                    return false;
                }
            } else {
                App.log("already installed in VA as dynamic (no copy), single clone kept");
            }

            // 自动修复档案：按该包名的历史崩溃记录决定这一轮注入多少
            AutoHeal.beginLaunch(this, pkg);
            int healLevel = AutoHeal.level(this, pkg);
            InjectLog.w(this, "AutoHeal: pkg=" + pkg + " level=" + healLevel
                    + " (" + AutoHeal.describe(healLevel) + ")");
            if (AutoHeal.allowModules(this, pkg)) {
                // 把勾选的 LSP 模块灌进 VA 并打开开关（失败不影响启动）
                // 只要用户勾了模块，就强制把总开关打开，避免「勾了但总开关关着 → 直接 skip」
                try {
                    if (LspHooks.selectedCount(this) > 0 && !prefs.getBoolean("lsp_enabled", false)) {
                        prefs.edit().putBoolean("lsp_enabled", true).apply();
                        App.log("launchOnce: 已勾选 LSP 模块，自动打开 LSP 总开关");
                        InjectLog.w(this, "auto-enable lsp_enabled (modules selected)");
                    }
                } catch (Throwable ignored) { }
            }
            LspHooks.prepare(this, pkg);
            if (!AutoHeal.allowSo(this, pkg)) {
                // 这一级不加载任何 native 库（抖音等自带 inline hook 的应用需要）
                skipInjectThisLaunch = true;
                InjectLog.w(this, "AutoHeal: 本轮不加载 native 库");
            }

            // 注入延迟自适应：库在 MC 初始化早期 hook 容易把它弄崩，
            // 首次用 max(3s, 上次成功的延迟)，重试时每次再 +1.5s（最多 12s）。
            // 上次成功用的延迟会记进 inject_delay_ok，避免每次开游戏都要先崩两次才起来。
            try {
                if (injectEnabled()) {
                    int learned = prefs.getInt("inject_delay_ok", 0);
                    int base = Math.max(3000, learned);
                    int delay = Math.min(base + (attempt - 1) * 1500, 12000);
                    prefs.edit().putInt("inject_delay_ms", delay)
                            .putInt("inject_delay_used", delay).apply();
                    InjectLog.w(this, "attempt=" + attempt + " inject_delay_ms=" + delay
                            + " (learned=" + learned + ")");
                }
            } catch (Throwable ignored) { }

            // 注入库：必须在 guest 进程创建之前把 flag/temp.so 备好，否则 guest 的 2s 检查点看不到
            if (!skipInjectThisLaunch) prepareInjectBeforeLaunch();
            // 虚拟定位：总开关开着且有坐标就下发，否则确保关闭
            applyVlocBeforeLaunch(pkg);

            cleanStale(pkg);
            if (launchGen != gen) { App.log("launchOnce: cancelled before start"); return false; }

            // 外部存储：用 VA 自带的 NativeEngine 目录重定向（不建软链接），
            // 把 guest 看到的 /storage/emulated/0 整体映射到宿主自有目录
            applyVirtualStorage(pkg);

            int r = launchUserDirect(0, pkg);
            App.log("launch result: user0=" + (r == 0) + " ret=" + r + " (user1 NEVER launched)");
            return r == 0;
        } catch (Throwable t) {
            App.log("launchOnce FAILED", t);
            return false;
        }
    }
    private boolean restartDialogShown = false;

    /** 已有同名分身进程在跑时的二次确认：确定=杀掉重启，取消=什么都不做 */
    private void askRestartRunning(final int pidHint) {
        if (isFinishing() || isDestroyed() || restartDialogShown) return;
        restartDialogShown = true;
        final String who = (selectedLabel != null ? selectedLabel : selectedPkg);
        final String pkg = selectedPkg;
        int guestPid = pidHint > 0 ? pidHint : findRunningGuestPid();
        final String pidText = guestPid > 0 ? ("pid=" + guestPid) : ("user0 内");
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("分身已经在运行")
                    .setMessage("「" + who + "」的分身进程正在 " + pidText + " 运行。\n\n"
                            + "是否杀掉当前正在运行的这个分身，然后重新启动？\n"
                            + "（只处理双开空间里的这一个，不会碰实体机上的同名 App）")
                    .setPositiveButton("杀掉并重启", (d, w) -> {
                        restartDialogShown = false;
                        App.log("askRestartRunning: confirmed -> kill user0 " + pkg + " & relaunch");
                        try {
                            VActivityManager.get().killAppByPkg(pkg, 0);
                        } catch (Throwable t) { App.log("askRestartRunning kill failed", t); }
                        new Thread(() -> {
                            waitGuestGone(4000);
                            runOnUiThread(() -> launchDual(true));
                        }, "kill-then-relaunch").start();
                    })
                    .setNegativeButton("取消", (d, w) -> {
                        restartDialogShown = false;
                        App.log("askRestartRunning: cancelled by user, keep running one");
                    })
                    .setOnCancelListener(d -> restartDialogShown = false)
                    .show();
        } catch (Throwable t) {
            restartDialogShown = false;
            App.log("askRestartRunning: show dialog failed", t);
        }
    }

    /** 目标 App 在 VA 的 user0 里到底有没有在跑（模块界面等其他 guest 不算） */
    private boolean isSelectedAppRunning(String pkg) {
        try {
            boolean r = VActivityManager.get().isAppRunning(pkg, 0, false);
            App.log("isAppRunning(" + pkg + ",0)=" + r);
            return r;
        } catch (Throwable t) {
            App.log("isAppRunning query failed, assume running", t);
            return true;   // 查不了就保持老行为（宁可多问一次）
        }
    }

    /** 找到正在运行的 VA 客户进程（普通点击时据此直接复用，绝不新建第二个） */
    private int findRunningGuestPid() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps != null) {
                for (android.app.ActivityManager.RunningAppProcessInfo i : ps) {
                    String n = i.processName;
                    if (n != null && n.matches(".*:p\\d+.*")) {
                        App.log("findRunningGuestPid: " + n + " pid=" + i.pid);
                        return i.pid;
                    }
                }
            }
        } catch (Throwable t) { App.log("findRunningGuestPid failed", t); }
        try {
            File[] dirs = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
            if (dirs != null) {
                for (File d : dirs) {
                    String cmd = readCmdline(new File(d, "cmdline"));
                    // 只认我们自己的双开进程（com.applauncher.dual:p0 …），绝不碰实体机上的同名 App
                    if (cmd.startsWith("com.applauncher.dual:p")
                            || cmd.startsWith("com.applauncher.dual(分身)")) {
                        int pid = Integer.parseInt(d.getName());
                        App.log("findRunningGuestPid via /proc: " + cmd + " pid=" + pid);
                        return pid;
                    }
                }
            }
        } catch (Throwable t) { App.log("proc scan failed", t); }
        return -1;
    }

    private String readCmdline(File f) {
        java.io.FileInputStream in = null;
        try {
            byte[] b = new byte[256];
            in = new java.io.FileInputStream(f);
            int n = in.read(b);
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8").replace('\0', ' ').trim();
        } catch (Throwable t) { return ""; }
        finally { if (in != null) try { in.close(); } catch (Throwable ignored) { } }
    }

    /** 清掉历史遗留的 user1 克隆，保证以后永远只有一份分身数据 */
    private void removeSecondUserLeftovers(String pkg) {
        try {
            VActivityManager.get().killAppByPkg(pkg, 1);
            App.log("killAppByPkg(pkg,1) leftover done");
        } catch (Throwable t) { App.log("kill user1 leftover skipped", t); }
        try {
            boolean r = VirtualCore.get().uninstallPackageAsUser(pkg, 1);
            App.log("uninstallPackageAsUser(1," + pkg + ")=" + r + " (no second clone)");
        } catch (Throwable t) { App.log("uninstall user1 skipped", t); }
    }

    /** 主通道：系统 PackageManager（宿主进程未 hook）直接给 sourceDir */
    private String resolveApkPath(String pkg) {
        try {
            ApplicationInfo ai = VirtualCore.get().getHostPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null && new File(ai.sourceDir).isFile()) {
                App.log("resolveApkPath by host PM: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) {
            App.log("resolveApkPath host PM failed: " + t);
        }
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null && new File(ai.sourceDir).isFile()) {
                App.log("resolveApkPath by pm: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) {
            App.log("resolveApkPath pm failed: " + t);
        }
        String saved = prefs.getString(KEY_APK_PATH, null);
        String found = InstalledAppScanner.findApkPath(this, pkg, saved);
        if (found != null) return found;
        App.log("resolveApkPath: scanner returned null, fallback to inline scan");
        String[] roots = {"/data/app", "/system/app", "/system/priv-app",
                "/system_ext/app", "/system_ext/priv-app", "/vendor/app",
                "/vendor/priv-app", "/product/app", "/product/priv-app"};
        for (String root : roots) {
            File top = new File(root);
            File[] l1 = top.listFiles();
            if (l1 == null) continue;
            for (File d : l1) {
                if (d.isDirectory() && d.getName().startsWith("~~")) {
                    File[] l2 = d.listFiles();
                    if (l2 == null) continue;
                    for (File inner : l2) {
                        String hit = matchApkDir(inner, pkg);
                        if (hit != null) { App.log("resolveApkPath by dir: " + hit); return hit; }
                    }
                } else {
                    String hit = matchApkDir(d, pkg);
                    if (hit != null) { App.log("resolveApkPath by dir: " + hit); return hit; }
                }
            }
        }
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.sourceDir != null) {
                App.log("resolveApkPath by PackageManager: " + ai.sourceDir);
                return ai.sourceDir;
            }
        } catch (Throwable t) { App.log("getApplicationInfo fallback failed", t); }
        throw new IllegalStateException("cannot locate base.apk for " + pkg);
    }

    private String matchApkDir(File d, String pkg) {
        if (!d.isDirectory()) return null;
        String n = d.getName();
        if (!n.equals(pkg) && !n.startsWith(pkg + "-")) return null;
        File base = new File(d, "base.apk");
        if (base.isFile()) return base.getAbsolutePath();
        File[] apks = d.listFiles((dir, name) -> name.endsWith(".apk"));
        if (apks != null && apks.length > 0) return apks[0].getAbsolutePath();
        return null;
    }


    /** 拉起 guest 之前就把注入条件备好：库文件就绪 + auto_inject.so 标记写好 */
    private void prepareInjectBeforeLaunch() {
        try {
            if (!injectEnabled()) {
                clearInjectFlag();
                InjectLog.w(this, "prepare: inject DISABLED, flag cleared");
                return;
            }
            int n = soLibCount();
            if (n > 0) {
                // 多库模式：SoBootstrap 直接读 files/so_list.txt，不需要 temp.so / auto_inject.so 标记
                InjectLog.w(this, "prepare: multi-lib mode, " + n + " libs, manifest ready");
                App.log("prepareInject: multi-lib mode " + n + " libs");
                return;
            }
            if (!BuiltinSo.isCustom(this)) {
                BuiltinSo.ensure(getApplicationContext());
            }
            File so = findSoFile();
            if (!so.isFile() || so.length() <= 0) {
                InjectLog.w(this, "prepare: SKIP, temp.so missing " + so.getAbsolutePath());
                App.log("prepareInject: temp.so missing -> skip");
                return;
            }
            writeFlag();
            InjectLog.w(this, "prepare: OK so=" + so.getAbsolutePath() + " len=" + so.length()
                    + " custom=" + BuiltinSo.isCustom(this));
            App.log("prepareInject: ready so=" + so.getAbsolutePath() + " len=" + so.length());
        } catch (Throwable t) {
            InjectLog.w(this, "prepare: FAILED " + t);
            App.log("prepareInject failed", t);
        }
    }

    /** 启动后检查 guest 进程里到底有没有真的映射库（多库则逐个查 /proc/pid/maps） */
    private void verifyInjected(int pid) {
        String path = "";
        try {
            path = findSoFile().getAbsolutePath();
            java.util.List<SoStore.Entry> libs = SoStore.list(this);
            String[] needles;
            if (libs.isEmpty()) {
                needles = new String[]{"temp.so"};
            } else {
                needles = new String[libs.size()];
                for (int i = 0; i < libs.size(); i++) needles[i] = libs.get(i).file;
            }
            StringBuilder mapped = new StringBuilder();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/" + pid + "/maps"));
            try {
                String line;
                java.util.List<String> pending = new java.util.ArrayList<>(java.util.Arrays.asList(needles));
                while ((line = r.readLine()) != null) {
                    for (int i = pending.size() - 1; i >= 0; i--) {
                        if (line.contains(pending.get(i))) {
                            mapped.append(pending.get(i)).append(' ');
                            pending.remove(i);
                        }
                    }
                }
            } finally {
                try { r.close(); } catch (Throwable ignored) { }
            }
            InjectLog.w(this, "verify pid=" + pid + " mapped=[ " + mapped.toString().trim() + " ] "
                    + (mapped.length() > 0 ? "" : "(none)"));
            App.log("verifyInject: pid=" + pid + " mapped=" + mapped);
        } catch (Throwable t) {
            InjectLog.w(this, "verify FAILED " + t + " path=" + path);
        }
    }

    // ===== SO 热加载：优先 root + TInjector，降级 VA 进程内 System.load =====
    private void doSoInject(String pkg) {
        if (!injectEnabled()) {
            App.log("doSoInject: DISABLED by user switch, skip loading SO");
            clearInjectFlag();
            return;
        }
        if (soLibCount() > 0) {
            // 多库模式统一交给 SoBootstrap 在 guest 进程里按清单逐个 load，这里不再走单库通道
            App.log("doSoInject: multi-lib mode (" + soLibCount() + " libs) -> handled by SoBootstrap");
            return;
        }
        if (!BuiltinSo.isCustom(this)) {
            BuiltinSo.ensure(getApplicationContext());   // 数据被清过也照样有内置库
        }
        File so = findSoFile();
        File flag = findFlagFile();
        if (!flag.exists() || !so.exists()) {
            App.log("doSoInject: skip (no so selected)");
            return;
        }
        App.log("=== doSoInject begin pkg=" + pkg + " so=" + so.getAbsolutePath() + " ===");
        // 主路径：SoBootstrap 由 App.onCreate() 字节码注入触发，在虚拟进程内延迟 2 秒 System.load(temp.so)。
        // 这是唯一对 VA 沙盒进程肯定生效的路径（VA 进程由 VA 自己 fork，不经过系统 zygote）。
        App.log("doSoInject: in-process inject handled by SoBootstrap.onCreate hook (flag=" + flag.exists() + ")");
        // 附加尝试：若设备有 root，额外跑一次 TInjector 的 zygote 注入（对真实系统进程/未来新进程有效）。
        // 失败不影响主路径，纯粹多一层覆盖。
        if (hasRoot()) {
            injectViaTInjector(pkg, so);
        } else {
            App.log("doSoInject: no root, skip TInjector (in-process inject still active)");
        }
    }

    /**
     * 启动前检查：当前用户（user 0）进程里如果已经有这个包在跑，直接 killall -9。
     * 用 pidof / top 判定，root 下用 su -c 执行，没 root 就用普通 sh（大概率只能看到自己的进程）。
     */
    private boolean killAllByName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            String cmd = "if pidof " + pkg + " >/dev/null 2>&1"
                    + " || (top -b -n 1 2>/dev/null | grep -qw " + pkg + "); then "
                    + "killall -9 " + pkg + " >/dev/null 2>&1; echo KILLED; else echo NONE; fi";
            Process p = hasRoot()
                    ? Runtime.getRuntime().exec(new String[]{"su", "-c", cmd})
                    : Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append(' ');
            r.close();
            try { p.waitFor(); } catch (Throwable ignored) { }
            boolean killed = sb.toString().contains("KILLED");
            App.log("killAllByName " + pkg + " root=" + hasRoot() + " -> " + sb.toString().trim());
            return killed;
        } catch (Throwable t) {
            App.log("killAllByName failed", t);
            return false;
        }
    }

    private boolean hasRoot() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/su", "-c", "id -u"});
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            r.close();
            boolean root = "0".equals(line == null ? null : line.trim());
            App.log("hasRoot=" + root + " (id -u=" + line + ")");
            return root;
        } catch (Throwable t) { App.log("hasRoot: no su (" + t.getMessage() + "), in-process inject still active"); return false; }
    }

    private void injectViaTInjector(String pkg, File so) {
        try {
            String nativeLibDir = getApplicationInfo().nativeLibraryDir;
            File tinjectorSrc = new File(nativeLibDir, "libtinjector.so");
            File work = new File(getCacheDir(), "tinjector");
            copyFile(tinjectorSrc, work);
            work.setExecutable(true, false);

            String libDir = getCacheDir().getAbsolutePath();
            String cmd = work.getAbsolutePath() + " -n " + pkg + " " + so.getAbsolutePath();
            App.log("injectViaTInjector cmd=" + cmd);
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/su", "-c",
                    "export LD_LIBRARY_PATH=" + nativeLibDir + ":" + libDir + " ; " + cmd});
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getErrorStream()));
            String line;
            while ((line = r.readLine()) != null) App.log("TInjector: " + line);
            r.close();
            int code = p.waitFor();
            App.log("injectViaTInjector exit=" + code);
        } catch (Throwable t) { App.log("injectViaTInjector FAILED", t); }
    }

    private void copyFile(File src, File dst) throws Exception {
        InputStream in = new java.io.FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst, false);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush(); out.close(); in.close();
        dst.setExecutable(true, false);
    }

    // ===== 首次权限自动申请 =====
    private void requestPermissionsIfNeeded() {
        boolean first = !prefs.getBoolean("perms_done", false);
        java.util.List<String> need = new java.util.ArrayList<>();
        // 通知权限每次启动都检查（用户可能在系统里撤销），其它权限只问一次
        if (Build.VERSION.SDK_INT >= 33) {
            if (!Compat.hasPostNotification(this)) need.add(Manifest.permission.POST_NOTIFICATIONS);
            if (first && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.READ_MEDIA_IMAGES);
        } else if (first) {
            if (!Compat.hasLegacyStorageRead(this))
                need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) {
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), REQ_PERMS);
        }
        if (first) prefs.edit().putBoolean("perms_done", true).apply();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grant) {
        super.onRequestPermissionsResult(req, perms, grant);
        if (req == REQ_PERMS) prefs.edit().putBoolean("perms_done", true).apply();
    }
}
