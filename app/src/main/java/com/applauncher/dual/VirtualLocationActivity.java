package com.applauncher.dual;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.TextView;

import com.carlos.R;
import com.carlos.common.App;
import com.lody.virtual.client.core.VirtualCore;
import com.lody.virtual.client.ipc.VirtualLocationManager;
import com.lody.virtual.remote.vloc.VLocation;

import java.util.Locale;

/**
 * 虚拟定位：地图选点（高德 2D 地图，SDK 已随 aar 打包、AK 已在 manifest 里）
 * + 无图模式手填经纬度。
 *
 * 保存后写 launcher_prefs（vloc_lat / vloc_lng / vloc_pkg），
 * 若启动页的「模拟定位」总开关是开的，就立刻对当前目标包下发：
 *   VirtualLocationManager.setMode(user=0, pkg, MODE_USE_SELF) + setLocation(...)
 * 目标 App 下次启动（VA 重启进程）就会拿到这个坐标。
 */
public class VirtualLocationActivity extends Activity {

    private static final String PREFS = "launcher_prefs";

    private SharedPreferences prefs;
    private String pkg;
    private String label;

    private View mapBox;
    private View mapViewObj;               // com.amap.api.maps2d.MapView（反射容错，缺失也不崩）
    private Object aMap;
    private TextView tvHint, tvNoPic, tvState, tvTarget;
    private EditText etLat, etLng;
    private Switch swMap;
    private boolean mapAlive;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_virtual_location);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        pkg = prefs.getString("saved_package", prefs.getString("selected_pkg", prefs.getString("pkg", null)));
        label = prefs.getString("saved_label", null);
        tvTarget = findViewById(R.id.tv_vloc_target);
        tvHint = findViewById(R.id.tv_map_hint);
        tvNoPic = findViewById(R.id.tv_map_nopic);
        tvState = findViewById(R.id.tv_vloc_state);
        etLat = findViewById(R.id.et_lat);
        etLng = findViewById(R.id.et_lng);
        swMap = findViewById(R.id.sw_map);
        mapBox = findViewById(R.id.map);

        tvTarget.setText("目标: " + (label != null ? label + " (" + pkg + ")" : String.valueOf(pkg)));

        // 回填已保存的坐标
        double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
        double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
        if (lat != 0 || lng != 0) {
            etLat.setText(trimNum(lat));
            etLng.setText(trimNum(lng));
        }

        initMap(savedInstanceState);

        swMap.setOnCheckedChangeListener((b, on) -> applyMode(on));

        findViewById(R.id.btn_save).setOnClickListener(v -> save());
        updateState();
    }

    private String trimNum(double d) {
        return String.format(Locale.US, "%.6f", d);
    }

    /** 有图 / 无图 切换：只是显示层之前后，坐标永远以输入框为准 */
    private void applyMode(boolean showMap) {
        if (mapBox != null) mapBox.setVisibility(showMap ? View.VISIBLE : View.GONE);
        if (tvNoPic != null) tvNoPic.setVisibility(View.GONE);
        if (tvHint != null) tvHint.setVisibility(showMap && mapAlive ? View.VISIBLE : View.GONE);
        if (!showMap) {
            // 无图：把地图区域让给一个提示层
            if (tvNoPic != null) tvNoPic.setVisibility(View.VISIBLE);
        }
    }

    // ------------------------------------------------------------ 高德 2D 地图

    private void initMap(Bundle savedInstanceState) {
        try {
            Class<?> c = Class.forName("com.amap.api.maps2d.MapView");
            mapViewObj = mapBox;
            // 反射调用 onCreate(bundle)（MapView 必须按生命周期初始化）
            c.getMethod("onCreate", Bundle.class).invoke(mapViewObj, savedInstanceState);
            Object amap = c.getMethod("getMap").invoke(mapViewObj);
            aMap = amap;
            // 初始视角：已保存坐标，否则合肥（用户所在地附近）
            Class<?> latLngCls = Class.forName("com.amap.api.maps2d.model.LatLng");
            Class<?> camCls = Class.forName("com.amap.api.maps2d.CameraUpdateFactory");
            double lat = parse(etLat.getText().toString(), 31.82);
            double lng = parse(etLng.getText().toString(), 117.22);
            Object latLng = latLngCls.getConstructor(double.class, double.class).newInstance(lat, lng);
            Object update = camCls.getMethod("newLatLngZoom", latLngCls, float.class).invoke(null, latLng, 12f);
            amap.getClass().getMethod("moveCamera", Class.forName("com.amap.api.maps2d.CameraUpdate")).invoke(amap, update);

            // 点击地图选点（用动态代理实现 OnMapClickListener，避免编译期强依赖）
            Class<?> listenerCls = Class.forName("com.amap.api.maps2d.AMap$OnMapClickListener");
            Object listener = java.lang.reflect.Proxy.newProxyInstance(
                    getClassLoader(), new Class<?>[]{listenerCls}, new MapClickListener());
            amap.getClass().getMethod("setOnMapClickListener", listenerCls).invoke(amap, listener);

            mapAlive = true;
            applyMode(swMap.isChecked());
        } catch (Throwable t) {
            mapAlive = false;
            App.log("VirtualLocation: map init failed, fallback to 无图", t);
            swMap.setChecked(false);
            swMap.setEnabled(false);
            tvHint.setVisibility(View.GONE);
            tvNoPic.setVisibility(View.VISIBLE);
            mapBox.setVisibility(View.GONE);
        }
    }

    /** 反射实现的 OnMapClickListener（避免直接编译期依赖高德类型） */
    private class MapClickListener implements java.lang.reflect.InvocationHandler {
        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            try {
                if ("onMapClick".equals(method.getName()) && args != null && args.length > 0) {
                    Object p = args[0];
                    Class<?> cls = p.getClass();
                    double la = (Double) cls.getField("latitude").get(p);
                    double ln = (Double) cls.getField("longitude").get(p);
                    runOnUiThread(() -> {
                        etLat.setText(trimNum(la));
                        etLng.setText(trimNum(ln));
                        drawMarker(la, ln);
                    });
                }
            } catch (Throwable ignored) { }
            return null;
        }
    }

    private void drawMarker(double lat, double lng) {
        try {
            Class<?> latLngCls = Class.forName("com.amap.api.maps2d.model.LatLng");
            Class<?> markerCls = Class.forName("com.amap.api.maps2d.model.MarkerOptions");
            Object latLng = latLngCls.getConstructor(double.class, double.class).newInstance(lat, lng);
            Object opts = markerCls.getConstructor().newInstance();
            markerCls.getMethod("position", latLngCls).invoke(opts, latLng);
            markerCls.getMethod("title", String.class).invoke(opts, "目标位置");
            aMap.getClass().getMethod("clear").invoke(aMap);
            aMap.getClass().getMethod("addMarker", markerCls).invoke(aMap, opts);
        } catch (Throwable ignored) { }
    }

    private double parse(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (Throwable t) { return def; }
    }

    // ------------------------------------------------------------ 保存 / 生效

    private void save() {
        double lat = parse(etLat.getText().toString(), Double.NaN);
        double lng = parse(etLng.getText().toString(), Double.NaN);
        if (Double.isNaN(lat) || Double.isNaN(lng)) {
            LauncherActivity.toastOn(this, "请先填写经纬度（或在地图上点一下）");
            return;
        }
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            LauncherActivity.toastOn(this, "经纬度超出范围");
            return;
        }
        prefs.edit()
                .putLong("vloc_lat_bits", Double.doubleToLongBits(lat))
                .putLong("vloc_lng_bits", Double.doubleToLongBits(lng))
                .putString("vloc_pkg", pkg)
                .apply();
        boolean on = prefs.getBoolean("vloc_enabled", true);
        if (on) applyToTarget(pkg, lat, lng);
        updateState();
        LauncherActivity.toastOn(this, on
                ? "已保存并下发：" + trimNum(lat) + ", " + trimNum(lng) + "（重开目标生效）"
                : "已保存；但「模拟定位」总开关是关的，启动时不会生效");
        App.log("VirtualLocation save pkg=" + pkg + " lat=" + lat + " lng=" + lng + " enabled=" + on);
    }

    /** 总部下发：mode=2（用自身位置）+ setLocation */
    public static boolean applyToTarget(String pkg, double lat, double lng) {
        try {
            VLocation loc = new VLocation();
            loc.latitude = lat;
            loc.longitude = lng;
            loc.altitude = 0;
            loc.accuracy = 10f;
            loc.speed = 0f;
            VirtualLocationManager.get().setMode(0, pkg, VirtualLocationManager.MODE_USE_SELF);
            VirtualLocationManager.get().setLocation(0, pkg, loc);
            App.log("VirtualLocation apply pkg=" + pkg + " loc=" + lat + "," + lng);
            return true;
        } catch (Throwable t) {
            App.log("VirtualLocation apply failed pkg=" + pkg, t);
            return false;
        }
    }

    /** 关掉该包的虚拟定位 */
    public static boolean closeFor(String pkg) {
        try {
            VirtualLocationManager.get().setMode(0, pkg, VirtualLocationManager.MODE_CLOSE);
            App.log("VirtualLocation close pkg=" + pkg);
            return true;
        } catch (Throwable t) {
            App.log("VirtualLocation close failed pkg=" + pkg, t);
            return false;
        }
    }

    private void updateState() {
        boolean on = prefs.getBoolean("vloc_enabled", true);
        double lat = Double.longBitsToDouble(prefs.getLong("vloc_lat_bits", Double.doubleToLongBits(0)));
        double lng = Double.longBitsToDouble(prefs.getLong("vloc_lng_bits", Double.doubleToLongBits(0)));
        tvState.setText("总开关: " + (on ? "开" : "关")
                + " · 当前保存: " + (lat == 0 && lng == 0 ? "无" : trimNum(lat) + ", " + trimNum(lng))
                + (mapAlive ? " · 地图: 可用" : " · 地图: 不可用（无图模式）"));
    }

    // ------------------------------------------------------------ 生命周期

    @Override protected void onResume() { super.onResume(); life("onResume"); }
    @Override protected void onPause() { life("onPause"); super.onPause(); }
    @Override protected void onDestroy() { life("onDestroy"); super.onDestroy(); }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mapViewObj != null) {
            try {
                mapViewObj.getClass().getMethod("onSaveInstanceState", Bundle.class).invoke(mapViewObj, outState);
            } catch (Throwable ignored) { }
        }
    }

    private void life(String m) {
        if (!mapAlive || mapViewObj == null) return;
        try { mapViewObj.getClass().getMethod(m).invoke(mapViewObj); } catch (Throwable ignored) { }
    }
}
