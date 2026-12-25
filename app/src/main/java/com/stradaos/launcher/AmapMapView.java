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

/**
 * 高德地图版的「首页实时地图」。
 *
 * 做法：继承原来的 LiveMapView（所以 Main.java 里 liveMap 的类型、所有调用一行都不用改），
 * 但自己不画任何东西（onDraw 空 + setWillNotDraw），而是往同一个父容器里塞一个真正的高德 MapView
 * 盖在上面。Main 调 liveMap.setPosition(...) 时，本类把 WGS84 转成 GCJ-02 交给高德。
 *
 * 这样做的好处：改动面只有 Main.java 里一行 new LiveMapView( -> new AmapMapView(，
 * 不用重写那个 14 万行的地图自绘逻辑，也不会因为签名对不上而编译不过。
 *
 * 注意：高德 SDK 必须有 Key 才会出图（AndroidManifest 里的 com.amap.api.v2.apikey）。
 * 没有 Key 时地图是灰的，但不崩溃。
 */
public class AmapMapView extends LiveMapView {

    private MapView mv;
    private AMap amap;
    private Marker car;
    private boolean fix;
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    public AmapMapView(Context c, float scale, float radiusPx) {
        super(c, scale, radiusPx);
        setWillNotDraw(true);
        ensureMap(c);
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

    @Override
    protected void onDetachedFromWindow() {
        if (mv != null) {
            ViewParent p = mv.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(mv);
            try { mv.onPause(); mv.onDestroy(); } catch (Throwable t) { t.printStackTrace(); }
            mv = null;
            amap = null;
            car = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (mv != null) mv.setVisibility(visibility);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (mv == null) return;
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
        return "高德地图 · " + (amap != null ? (fix ? "GPS 已定位" : "等待 GPS") : "高德视图创建失败");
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
