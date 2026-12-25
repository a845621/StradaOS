package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Point;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.MapView;
import com.amap.api.maps.model.BitmapDescriptorFactory;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.maps.model.Polyline;
import com.amap.api.maps.model.PolylineOptions;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * 高德地图版「首页实时地图」—— v2（完整功能层）。
 *
 * 做法：继承原来的 LiveMapView（Main.java 里 liveMap 的类型和几十处调用一行都不用改），
 * 自己不画东西（setWillNotDraw + onDraw 空），而是往同一个父容器里塞一个真正的高德 MapView 盖上来。
 *
 * v2 相比 v1 补齐的部分：
 *   1. 导航路线：读 Nav.active.pts / Nav.altRoutes，WGS84→GCJ-02 后用高德 Polyline 画线
 *      （原来 drawRoute() 在 LiveMapView.onDraw 里，被盖住后完全看不到）
 *   2. 实时路况：amap.setTrafficEnabled(true)，高德自带红黄绿拥堵染色
 *   3. 搜索/选点图钉：接管 setPin()，用高德 Marker 画
 *   4. 缩放按钮：接管 zoomBy()/setZoom()/autoZoom()/refreshAutoZoom()，映射到高德相机
 *   5. 长按菜单位置：接管 pressX()/pressY()，用高德 Projection 反算屏幕坐标
 *   6. 夜间底图：19:00~7:00 自动切 MAP_TYPE_NIGHT
 *
 * 注意：高德 SDK 必须有 Key 才会出图（AndroidManifest 的 com.amap.api.v2.apikey）。
 */
public class AmapMapView extends LiveMapView {

    private static final int COLOR_ROUTE_EDGE = 0xFF1B1F26;   // 路线外描边（深色）
    private static final int COLOR_ROUTE_IN   = 0xFFFE3211;   // 路线主色，沿用 Main.RED
    private static final int COLOR_ALT         = 0xB32F7DFF;  // 备选路线（半透明蓝）

    private MapView mv;
    private AMap amap;

    private Marker car;                 // 车标
    private Marker pin;                 // 搜索/选点图钉
    private Polyline routeEdge, routeIn; // 当前路线（描边 + 主色）
    private final List<Polyline> altLines = new ArrayList<Polyline>();

    private boolean fix;
    private boolean exploring;          // 与 LiveMapView 的 explore/follow 状态保持同步
    private boolean night;
    private boolean trafficOn;          // 路况图层是否已开
    private int zoomLevel = 17;
    private LatLng lastPos;
    private float pressXv, pressYv;     // 长按点相对本视图的屏幕坐标
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    private Object lastRouteRef;        // 上次画过的路线对象，用来判断要不要重画
    private int lastAltCount = -1;

    public AmapMapView(Context c, float scale, float radiusPx) {
        super(c, scale, radiusPx);
        setWillNotDraw(true);
        ensureMap(c);
    }

    // ---------------------------------------------------------------- 初始化

    private void ensureMap(Context c) {
        if (mv != null) return;
        try {
            AmapSupport.init(c);                 // 隐私合规 + Key，必须在 new MapView 之前
            mv = new MapView(c);
            mv.onCreate(null);
            amap = mv.getMap();
            if (amap != null) {
                night = nightNow();
                amap.setMapType(night ? AMap.MAP_TYPE_NIGHT : AMap.MAP_TYPE_NORMAL);
                try { amap.setTrafficEnabled(true); trafficOn = true; } catch (Throwable ignored) { }   // 实时路况
                amap.getUiSettings().setZoomControlsEnabled(false);
                amap.getUiSettings().setMyLocationButtonEnabled(false);
                amap.getUiSettings().setRotateGesturesEnabled(false);
                amap.getUiSettings().setTiltGesturesEnabled(false);
                amap.setOnMapLongClickListener(new AMap.OnMapLongClickListener() {
                    @Override public void onMapLongClick(LatLng p) {
                        // 记住按压点在高德 MapView 里的屏幕坐标，Main 会用 pressX()/pressY() 定位菜单
                        try {
                            Point s = amap.getProjection().toScreenLocation(p);
                            if (s != null) { pressXv = s.x; pressYv = s.y; }
                        } catch (Throwable ignored) { }
                        pressLa = p.latitude;
                        pressLo = p.longitude;
                        performLongClick();          // 交给 Main 设的长按监听（它会调 pressedLatLon()）
                    }
                });
            }
        } catch (Throwable t) {
            t.printStackTrace();
            mv = null;
            amap = null;
        }
    }

    private boolean nightNow() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h >= 19 || h < 7;
    }

    // ---------------------------------------------------------------- 挂载 / 卸载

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
        refreshRoute(true);
    }

    @Override
    protected void onDetachedFromWindow() {
        clearRoute();
        if (mv != null) {
            ViewParent p = mv.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(mv);
            try { mv.onPause(); mv.onDestroy(); } catch (Throwable t) { t.printStackTrace(); }
            mv = null;
            amap = null;
            car = null;
            pin = null;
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

    // ---------------------------------------------------------------- GPS 与车标

    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo) || amap == null) return;
        fix = true;
        try {
            applyNightIfNeeded();
            maybeRefreshRoute();
            double[] g = Gcj02.wgs2gcj(la, lo);
            LatLng p = new LatLng(g[0], g[1]);
            lastPos = p;
            if (car == null) {
                car = amap.addMarker(new MarkerOptions().position(p).anchor(0.5f, 0.5f)
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE)));
                amap.moveCamera(CameraUpdateFactory.newLatLngZoom(p, zoomLevel));
            } else {
                car.setPosition(p);
                if (!Float.isNaN(br)) car.setRotateAngle(-br);
                if (!exploring) amap.animateCamera(CameraUpdateFactory.newLatLng(p));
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
        if (amap == null) return "高德地图 · 高德视图创建失败";
        return "高德地图 · " + (fix ? "GPS 已定位" : "等待 GPS")
                + " · 路况" + (trafficOn ? "开" : "关")
                + " · " + (night ? "夜间" : "日间") + "底图";
    }

    // ---------------------------------------------------------------- 缩放（接管 Main 的 +/− 与自动缩放）

    @Override
    void zoomBy(int d) {
        if (amap == null) return;
        zoomLevel = Math.max(3, Math.min(19, zoomLevel + d));
        try { amap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void setZoom(int z) {
        if (amap == null) return;
        zoomLevel = Math.max(3, Math.min(19, z));
        try { amap.moveCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void autoZoom() {
        if (amap == null) return;
        exploring = false;
        zoomLevel = 17;
        try {
            if (lastPos != null) amap.animateCamera(CameraUpdateFactory.newLatLngZoom(lastPos, zoomLevel));
            else amap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel));
        } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void refreshAutoZoom() { /* 自动缩放交给高德相机，不再需要自绘层的这套计算 */ }

    /** LiveMapView.cycleZoom() 是直接改私有 zoom 字段的，不经过 zoomBy()，所以必须自己接管。 */
    @Override
    public void cycleZoom() {
        if (amap == null) return;
        zoomLevel = zoomLevel >= 17 ? 14 : zoomLevel + 1;
        try { amap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    boolean isExploring() { return exploring; }

    @Override
    void explore() { exploring = true; }

    @Override
    void follow() {
        exploring = false;
        if (amap == null || lastPos == null) return;
        try { amap.animateCamera(CameraUpdateFactory.newLatLng(lastPos)); } catch (Throwable t) { t.printStackTrace(); }
    }

    // ---------------------------------------------------------------- 搜索 / 选点图钉

    @Override
    void setPin(double lat, double lon) {
        if (amap == null) return;
        try {
            if (Double.isNaN(lat) || Double.isNaN(lon)) {
                if (pin != null) { pin.remove(); pin = null; }
                return;
            }
            double[] g = Gcj02.wgs2gcj(lat, lon);
            LatLng p = new LatLng(g[0], g[1]);
            if (pin == null) {
                pin = amap.addMarker(new MarkerOptions().position(p).anchor(0.5f, 1f)
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_RED)));
            } else {
                pin.setPosition(p);
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    // ---------------------------------------------------------------- 长按菜单位置

    @Override
    float pressX() { return pressXv; }

    @Override
    float pressY() { return pressYv; }

    double[] pressedLatLon() {
        if (Double.isNaN(pressLa) || Double.isNaN(pressLo)) return null;
        return Gcj02.gcj2wgs(pressLa, pressLo);
    }

    // ---------------------------------------------------------------- 导航路线

    /** 只在路线对象换过时重画，避免每帧都转上万次坐标。 */
    private void maybeRefreshRoute() {
        Object ref = Nav.active;
        int altN = Nav.altRoutes == null ? 0 : Nav.altRoutes.size();
        if (ref == lastRouteRef && altN == lastAltCount) return;
        refreshRoute(false);
    }

    private void refreshRoute(boolean force) {
        if (amap == null) return;
        Object ref = Nav.active;
        int altN = Nav.altRoutes == null ? 0 : Nav.altRoutes.size();
        if (!force && ref == lastRouteRef && altN == lastAltCount) return;
        lastRouteRef = ref;
        lastAltCount = altN;

        try {
            clearRoute();
            Nav.Route r = Nav.active;
            if (r != null) drawRouteLine(r, false);
            List<Nav.Route> alts = Nav.altRoutes;
            if (alts != null) {
                for (int i = 0; i < alts.size(); i++) {
                    Nav.Route a = alts.get(i);
                    if (a != null && a != r) drawRouteLine(a, true);
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private void drawRouteLine(Nav.Route r, boolean alt) {
        if (r == null || r.pts == null || r.pts.length < 4) return;
        List<LatLng> pts = toGcjList(r.pts);
        if (pts.size() < 2) return;
        float dens = getResources() == null ? 2f : getResources().getDisplayMetrics().density;

        if (alt) {
            PolylineOptions o = new PolylineOptions().addAll(pts)
                    .width(Math.max(3f, 5f * dens)).color(COLOR_ALT).zIndex(8f);
            altLines.add(amap.addPolyline(o));
            return;
        }
        // 主路线：先画宽描边，再画主色内芯（比高德默认更贴近 StradaOS 原来的红色路线风格）
        routeEdge = amap.addPolyline(new PolylineOptions().addAll(pts)
                .width(Math.max(7f, 12f * dens)).color(COLOR_ROUTE_EDGE).zIndex(9f));
        routeIn = amap.addPolyline(new PolylineOptions().addAll(pts)
                .width(Math.max(4f, 6.5f * dens)).color(COLOR_ROUTE_IN).zIndex(10f));
    }

    /** WGS84 扁平数组（lat0,lon0,lat1,lon1...）→ GCJ-02 的 LatLng 列表；点太多时抽稀。 */
    private List<LatLng> toGcjList(double[] pts) {
        int n = pts.length / 2;
        int step = n > 3000 ? (n / 3000 + 1) : 1;
        List<LatLng> out = new ArrayList<LatLng>(n / step + 2);
        for (int i = 0; i < n; i += step) {
            double[] g = Gcj02.wgs2gcj(pts[i * 2], pts[i * 2 + 1]);
            out.add(new LatLng(g[0], g[1]));
        }
        // 最后一点补上，别让线尾断掉
        if ((n - 1) % step != 0) {
            double[] g = Gcj02.wgs2gcj(pts[(n - 1) * 2], pts[(n - 1) * 2 + 1]);
            out.add(new LatLng(g[0], g[1]));
        }
        return out;
    }

    private void clearRoute() {
        try {
            if (routeEdge != null) { routeEdge.remove(); routeEdge = null; }
            if (routeIn != null) { routeIn.remove(); routeIn = null; }
            for (int i = 0; i < altLines.size(); i++) {
                Polyline p = altLines.get(i);
                if (p != null) p.remove();
            }
            altLines.clear();
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    // ---------------------------------------------------------------- 夜间底图

    private void applyNightIfNeeded() {
        boolean n = nightNow();
        if (n == night) return;
        night = n;
        try {
            amap.setMapType(n ? AMap.MAP_TYPE_NIGHT : AMap.MAP_TYPE_NORMAL);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }
}
