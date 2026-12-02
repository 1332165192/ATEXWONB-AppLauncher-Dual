package com.applauncher.dual;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ImageView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 捐赠者名单：每次 App 启动拉取一次 ATEXWONB/donors 仓库的 donors.json，
 * 走国内可用的 jsDelivr 镜像（fastly / testingcf / gcore），失败自动换下一个。
 * 拉到的内容落盘缓存，离线时用上次的缓存渲染。
 */
public class Donors {

    public static final String REPO = "ATEXWONB/donors";

    private static final String TAG = "Donors";

    /** donors.json 的三个镜像，按实测速度排序 */
    private static final String[] JSON_MIRRORS = {
            "https://fastly.jsdelivr.net/gh/" + REPO + "@main/donors.json",
            "https://testingcf.jsdelivr.net/gh/" + REPO + "@main/donors.json",
            "https://gcore.jsdelivr.net/gh/" + REPO + "@main/donors.json",
            "https://gh-proxy.com/https://raw.githubusercontent.com/" + REPO + "/main/donors.json"
    };

    /**
     * 头像的镜像。fastly 对头像会 301 到 raw.githubusercontent（国内不可达），
     * 实测 testingcf / gcore 是直接 200 回字节，gh-proxy 最后兜底。
     */
    private static final String[] AVATAR_BASES = {
            "https://testingcf.jsdelivr.net/gh/" + REPO + "@main/",
            "https://gcore.jsdelivr.net/gh/" + REPO + "@main/",
            "https://gh-proxy.com/https://github.com/" + REPO + "/raw/main/"
    };

    public static class Donor {
        public int id;
        public String name;
        public String qq;
        public String avatar; // 相对路径，可能为空

        @Override
        public String toString() {
            return id + ":" + name;
        }
    }

    private static volatile List<Donor> sCache;
    private static volatile boolean sFetching;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static File jsonFile(Context c) {
        return new File(c.getFilesDir(), "donors.json");
    }

    private static File avatarDir(Context c) {
        return new File(c.getFilesDir(), "donor_avatars");
    }

    /** 同步读缓存（不联网），可返回 null */
    public static List<Donor> cached(Context c) {
        if (sCache != null) return sCache;
        try {
            File f = jsonFile(c);
            if (!f.exists()) return null;
            String s = readAll(new java.io.FileInputStream(f));
            List<Donor> list = parse(s);
            if (list != null) sCache = list;
            return list;
        } catch (Throwable t) {
            Log.w(TAG, "read cache failed", t);
            return null;
        }
    }

    /** 联网刷新；成功后回调（主线程），失败不回调 */
    public static void refresh(final Context app, final Runnable onDone) {
        if (sFetching) return;
        sFetching = true;
        final Context ctx = app.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String body = null;
                String used = null;
                for (String url : JSON_MIRRORS) {
                    try {
                        long t0 = System.currentTimeMillis();
                        body = httpGet(url, 8000, 12000);
                        if (body != null && body.contains("\"donors\"")) {
                            used = url;
                            Log.i(TAG, "donors ok " + (System.currentTimeMillis() - t0) + "ms <- " + url);
                            break;
                        }
                        body = null;
                    } catch (Throwable t) {
                        Log.w(TAG, "mirror failed " + url + " : " + t);
                    }
                }
                if (body != null) {
                    try {
                        List<Donor> list = parse(body);
                        if (list != null && !list.isEmpty()) {
                            sCache = list;
                            writeFile(jsonFile(ctx), body.getBytes("UTF-8"));
                            Log.i(TAG, "donors refreshed: " + list.size() + " from " + used);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "save donors failed", t);
                    }
                } else {
                    Log.w(TAG, "donors refresh failed on all mirrors");
                }
                sFetching = false;
                if (sCache != null && onDone != null) {
                    MAIN.post(onDone);
                }
            }
        }, "donors-fetch").start();
    }

    /** 头像异步加载：先磁盘缓存，再网络；主线程回调 */
    public static void loadAvatar(final Context ctx0, final Donor d, final ImageView iv) {
        if (d == null || d.avatar == null || d.avatar.length() == 0) return;
        final Context ctx = ctx0.getApplicationContext();
        final String rel = d.avatar;
        final File f = new File(avatarDir(ctx), d.id + ".img");
        iv.setTag(rel);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Bitmap bm = null;
                try {
                    if (f.exists()) bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                } catch (Throwable ignored) { }
                if (bm == null) {
                    for (String base : AVATAR_BASES) {
                        try {
                            byte[] data = httpGetBytes(base + rel, 8000, 12000);
                            if (data != null && data.length > 0) {
                                bm = BitmapFactory.decodeByteArray(data, 0, data.length);
                                if (bm != null) {
                                    avatarDir(ctx).mkdirs();
                                    writeFile(f, data);
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "avatar mirror failed " + base + rel + " : " + t);
                        }
                    }
                }
                final Bitmap fb = bm;
                if (fb != null) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (rel.equals(iv.getTag())) iv.setImageBitmap(round(fb));
                        }
                    });
                }
            }
        }, "donor-avatar").start();
    }

    // ---------------- 内部工具 ----------------

    private static Bitmap round(Bitmap src) {
        int size = Math.min(src.getWidth(), src.getHeight());
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(out);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        android.graphics.BitmapShader sh = new android.graphics.BitmapShader(src,
                android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
        p.setShader(sh);
        float r = size / 2f;
        c.drawCircle(r, r, r, p);
        return out;
    }

    private static List<Donor> parse(String s) {
        try {
            JSONObject o = new JSONObject(s);
            JSONArray arr = o.optJSONArray("donors");
            if (arr == null) return null;
            List<Donor> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject j = arr.optJSONObject(i);
                if (j == null) continue;
                Donor d = new Donor();
                d.id = j.optInt("id", i + 1);
                d.name = j.optString("name", "匿名");
                d.qq = j.optString("qq", "");
                d.avatar = j.optString("avatar", "");
                list.add(d);
            }
            return list;
        } catch (Throwable t) {
            Log.w(TAG, "parse failed", t);
            return null;
        }
    }

    private static String httpGet(String url, int ct, int rt) throws Exception {
        byte[] b = httpGetBytes(url, ct, rt);
        return b == null ? null : new String(b, "UTF-8");
    }

    private static byte[] httpGetBytes(String url, int ct, int rt) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(ct);
            c.setReadTimeout(rt);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "AppLauncher-Dual/donors");
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 4 * 1024 * 1024) break;
            }
            in.close();
            return bo.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        FileOutputStream fo = new FileOutputStream(f);
        try {
            fo.write(data);
        } finally {
            fo.close();
        }
    }
}
