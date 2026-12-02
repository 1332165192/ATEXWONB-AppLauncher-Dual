package com.applauncher.dual;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * 外部存储虚拟根的唯一解析入口。
 *
 * 用户在「设置 → 分身数据目录」里选 Android/data 还是 Android/media，
 * 或者直接填自定义绝对路径；这里把它换算成 guest 看到的那张「虚拟 SD 卡」的物理根。
 * 根下面统一是 Android/{data,media,obb}/&lt;包名&gt;。
 */
public final class ExtRoot {

    public static final String SP = "launcher_prefs";
    /** 默认：Android/data/&lt;host&gt;/files/Android_va/0（兼容最好） */
    public static final String DATA_BASE =
            "/storage/emulated/0/Android/data/com.applauncher.dual/files/Android_va/0";
    /** 外部可见：Android/media/&lt;host&gt;/0（文件管理器/电脑能直接打开） */
    public static final String MEDIA_BASE =
            "/storage/emulated/0/Android/media/com.applauncher.dual/0";

    private ExtRoot() { }

    /** 当前生效的虚拟根；自定义路径优先，其次看 data/media 开关 */
    public static String resolve(Context ctx) {
        try {
            SharedPreferences p = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
            String custom = p.getString("ext_media_custom_path", "");
            if (custom != null) {
                custom = custom.trim();
                while (custom.length() > 1 && custom.endsWith("/"))
                    custom = custom.substring(0, custom.length() - 1);
                if (!custom.isEmpty()) return custom;
            }
            return p.getBoolean("ext_media_dir", false) ? MEDIA_BASE : DATA_BASE;
        } catch (Throwable t) {
            return DATA_BASE;
        }
    }

    public static boolean isCustom(Context ctx) {
        String s = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
                .getString("ext_media_custom_path", "");
        return s != null && !s.trim().isEmpty();
    }

    /** 建好根与 guest 的 Android/{data,media,obb}/&lt;pkg&gt; 骨架，返回根 */
    public static String prepare(Context ctx, String pkg) {
        String root = resolve(ctx);
        pruneDup(root);
        mk(root);
        mk(root + "/Android/data/" + pkg + "/files");
        mk(root + "/Android/media/" + pkg);
        mk(root + "/Android/obb/" + pkg);
        return root;
    }

    private static void mk(String p) {
        File f = new File(p);
        if (!f.exists() && !f.mkdirs()) {
            com.carlos.common.App.log("ExtRoot: mkdirs failed -> " + p);
        }
    }

    /** 清掉 <root>/Android/Android 这种空壳套娃（VA 按 root+"/Android" 算外部目录留下的） */
    private static void pruneDup(String root) {
        File dup = new File(root, "Android/Android");
        if (dup.isDirectory()) {
            boolean ok = deleteIfEmpty(dup);
            com.carlos.common.App.log("ExtRoot: prune " + dup + " -> " + ok);
        }
    }

    /** VA 建骨架的时间分散，后台清扫一段时间（只删全空目录） */
    public static void sweepDupAsync(final String root) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 40; i++) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        return;
                    }
                    pruneDup(root);
                }
            }
        }, "vs-prune-host");
        t.setDaemon(true);
        t.start();
    }

    private static boolean deleteIfEmpty(File f) {
        File[] cs = f.listFiles();
        if (cs != null) for (File c : cs) if (!deleteIfEmpty(c)) return false;
        return f.delete();
    }
}
