package com.applauncher.dual;

import android.content.Context;

import com.carlos.common.App;

import java.io.File;

/**
 * native 层 IO 重定向（替代 VA 的 Java 层重定向能力）。
 * 用 ByteHook 在 libc 上接管 open/openat/stat/access，把
 * /data/user/0/&lt;guest&gt; 前缀重写到容器目录，guest 的 .so 内部读文件也能落到隔离目录。
 * 容器目录优先读 files/vaio_map.txt，没写就自动扫描宿主 data 目录里同名目录。
 */
public class VaIO {

    private static String sLast = "未初始化";
    private static boolean sInit;
    private static String sRoot;

    private static native String nInit(String hostData, String guestPkg, String extRoot);

    public static synchronized String init(Context ctx, String guestPkg) {
        String root = ExtRoot.resolve(ctx);
        if (sInit && root.equals(sRoot)) return sLast;
        try {
            System.loadLibrary("vaio");
            sLast = nInit(ctx.getFilesDir().getParent(), guestPkg, root);
            sInit = true;
            sRoot = root;
        } catch (Throwable t) {
            sLast = "VaIO 初始化失败：" + t;
            App.log("vaio init failed", t);
        }
        App.log("vaio: " + sLast);
        return sLast;
    }

    public static void initAsync(Context ctx, String guestPkg) {
        new Thread(() -> init(ctx, guestPkg), "vaio-init").start();
    }

    public static String status() {
        return sLast;
    }
}
