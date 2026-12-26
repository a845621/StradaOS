package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.MapView;
import com.amap.api.maps.model.BitmapDescriptorFactory;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.Marker;

import java.io.File;
import java.io.PrintWriter;
import java.util.Date;

/**
 * 高德地图版「首页实时地图」—— 稳妥版（v1 的底图能力 + v6 的防崩加固）。
 *
 * 与 v6 的区别：只保留 v1 已经在你车机上验证过能出图的最小实现
 * （底图 + 车标 + 长按取点 + cycleZoom），不接管路况、不画路线、不切夜间底图。
 * 适合先验证「能开、能出图」，再决定要不要上功能版。
 *
 * 加固部分（与 v6 相同）：
 *   1. 拆树前先摘地图：detachMapNow() 供 Main.build0 在 root.removeAllViews() 之前调用；
 *   2. onDetachedFromWindow 不再同步改父容器的 children（Android 4.4 上会 NPE），
 *      真正的 remove/destroy 用 Handler.post 推迟执行；
 *   3. 未捕获异常写入 /sdcard/Android/data/<包名>/files/crash.txt。
 */
public class AmapMapView extends LiveMapView {

    private static boolean crashHooked;

    private MapView mv;
    private AMap amap;
    private Marker car;
    private boolean fix;
    private boolean released;
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    public AmapMapView(Context c, float scale, float radiusPx) {
        super(c, scale, radiusPx);
        setWillNotDraw(true);
        installCrashLog(c);
        ensureMap(c);
    }

    // ---------------------------------------------------------------- 崩溃日志

    private void installCrashLog(Context c) {
        if (crashHooked) return;
        crashHooked = true;
        final Context app = c;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread th, Throwable e) {
                try {
                    File dir = app.getExternalFilesDir(null);
                    if (dir == null) dir = app.getFilesDir();
                    if (dir != null) {
                        dir.mkdirs();
                        PrintWriter w = new PrintWriter(new File(dir, "crash.txt"), "UTF-8");
                        w.println("time=" + new Date());
                        w.println("thread=" + th.getName());
                        w.println("pkg=" + app.getPackageName());
                        e.printStackTrace(w);
                        w.flush();
                        w.close();
                    }
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(th, e);
            }
        });
    }

    private void ensureMap(Context c) {
        if (mv != null) return;
        try {
            AmapSupport.init(c);
            mv = new MapView(c);
            mv.onCreate(null);
            amap = mv.getMap();
            if (amap != null) {
                amap.setMapType(AMap.MAP_TYPE_NORMAL);
                amap.getUiSettings().setZoomControlsEnabled(false);
                amap.getUiSettings().setMyLocationButtonEnabled(false);
                amap.getUiSettings().setRotateGesturesEnabled(false);
                amap.getUiSettings().setTiltGesturesEnabled(false);
                amap.setOnMapLongClickListener(new AMap.OnMapLongClickListener() {
                    @Override public void onMapLongClick(LatLng p) {
                        pressLa = p.latitude;
                        pressLo = p.longitude;
                        performLongClick();     // 交给 Main 设的 OnLongClickListener（它会调 pressedLatLon()）
                    }
                });
            }
        } catch (Throwable t) {
            t.printStackTrace();
            mv = null;
            amap = null;
        }
    }

    // ---------------- 挂到窗口上时，把高德 MapView 加成兄弟视图（盖在本类上面） ----------------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        released = false;
        ensureMap(getContext());
        ViewParent p = getParent();
        if (mv == null || !(p instanceof ViewGroup) || mv.getParent() != null) return;
        ViewGroup vg = (ViewGroup) p;
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp == null) lp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        vg.addView(mv, vg.indexOfChild(this) + 1, lp);
        mv.setVisibility(getVisibility());
        mv.onResume();
    }

    /** Main.build0 会在 root.removeAllViews() 之前调用：把地图视图先安全摘掉。 */
    public void detachMapNow() {
        released = true;
        MapView mvLocal = mv;
        mv = null;
        amap = null;
        car = null;
        if (mvLocal == null) return;
        try {
            ViewParent p = mvLocal.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(mvLocal);
        } catch (Throwable t) { t.printStackTrace(); }
        try { mvLocal.onPause(); } catch (Throwable t) { t.printStackTrace(); }
        try { mvLocal.onDestroy(); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    protected void onDetachedFromWindow() {
        released = true;
        final MapView mvLocal = mv;
        final ViewParent pLocal = (mvLocal == null) ? null : mvLocal.getParent();
        mv = null;
        amap = null;
        car = null;
        super.onDetachedFromWindow();
        if (mvLocal == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    if (pLocal instanceof ViewGroup) ((ViewGroup) pLocal).removeView(mvLocal);
                } catch (Throwable t) { t.printStackTrace(); }
                try { mvLocal.onPause(); } catch (Throwable t) { t.printStackTrace(); }
                try { mvLocal.onDestroy(); } catch (Throwable t) { t.printStackTrace(); }
            }
        });
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (!released && mv != null) mv.setVisibility(visibility);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (released || mv == null) return;
        try {
            if (visibility == VISIBLE) mv.onResume(); else mv.onPause();
        } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    protected void onDraw(Canvas c) { /* 底图由高德 MapView 画，本类不画 */ }

    // ---------------- 业务接口 ----------------

    /** Main 的 GPS 回调入口。参数是 WGS84 原始坐标，这里转 GCJ-02 上屏。br 为 NaN 表示没有航向。 */
    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo) || amap == null) return;
        fix = true;
        try {
            double[] g = Gcj02.wgs2gcj(la, lo);
            LatLng p = new LatLng(g[0], g[1]);
            if (car == null) {
                car = amap.addMarker(new com.amap.api.maps.model.MarkerOptions().position(p).anchor(0.5f, 0.5f)
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE)));
                amap.moveCamera(CameraUpdateFactory.newLatLngZoom(p, 17f));
            } else {
                car.setPosition(p);
                if (!Float.isNaN(br)) car.setRotateAngle(-br);
                amap.animateCamera(CameraUpdateFactory.newLatLng(p));
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    @Override
    public boolean hasFix() { return fix; }

    @Override
    public boolean usingFile() { return false; }

    @Override
    public boolean offline() { return false; }

    @Override
    public String diag() {
        return "高德地图(稳妥版) · " + (amap != null ? (fix ? "GPS 已定位" : "等待 GPS") : "高德视图创建失败");
    }

    @Override
    public void cycleZoom() {
        if (amap == null) return;
        try { amap.animateCamera(CameraUpdateFactory.zoomIn()); } catch (Throwable t) { t.printStackTrace(); }
    }

    /** 长按地图后 Main 会问「按的是哪」：高德给的是 GCJ-02，反解回 WGS84 才和 OSM 那套路线规划对得上。 */
    @Override
    double[] pressedLatLon() {
        if (Double.isNaN(pressLa) || Double.isNaN(pressLo)) return null;
        return Gcj02.gcj2wgs(pressLa, pressLo);
    }
}
