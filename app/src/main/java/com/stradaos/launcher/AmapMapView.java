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

import java.io.File;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

/**
 * 高德地图版「首页实时地图」—— v5（v2 的功能 + 启动期降风险 + 崩溃日志）。
 *
 * v5 相对 v2 的改动（都是为了“一进首页就闪退”这个问题）：
 *   1. 启动期不再碰高德的原生图层：路况 setTrafficEnabled 改到“第一次拿到 GPS 定位之后”再开，
 *      不再在 MapView 刚创建、还没出第一帧时调用；
 *   2. 不再在 onAttachedToWindow 里画路线（那时 Nav / 高德相机都不一定就绪），改为拿到定位后再画；
 *   3. 夜间底图也推迟到拿到定位后再切，创建时一律 NORMAL（和能正常出图的 v1 一致）；
 *   4. 装一个未捕获异常处理器，把堆栈写到
 *      /sdcard/Android/data/<包名>/files/crash.txt，下次闪退把这个文件发出来即可定位；
 *   5. 其余能力保持不变：导航路线（主线 + 备选）、实时路况、搜索/选点图钉、缩放接管、
 *      长按取点、夜间底图、GPS 纠偏。
 *
 * 前提：AndroidManifest 里必须有 com.amap.api.v2.apikey，否则地图灰屏（但不崩）。
 */
public class AmapMapView extends LiveMapView {

    private static final int COLOR_ROUTE_EDGE = 0xFF1B1F26;   // 路线外描边（深色）
    private static final int COLOR_ROUTE_IN   = 0xFFFE3211;   // 路线主色，沿用 Main.RED
    private static final int COLOR_ALT         = 0xB32F7DFF;  // 备选路线（半透明蓝）

    private static boolean crashHooked;   // 整个进程只装一次

    private MapView mv;
    private AMap amap;

    private Marker car;                  // 车标
    private Marker pin;                  // 搜索/选点图钉
    private Polyline routeEdge, routeIn; // 当前路线（描边 + 主色）
    private final List<Polyline> altLines = new ArrayList<Polyline>();

    private boolean fix;
    private boolean exploring;
    private boolean released;           // 已经被卸载/主动清掉，之后不再碰 native
    private boolean night;              // 当前底图是否为夜间
    private boolean nightApplied;       // 是否已经按时间切过一次
    private boolean trafficOn;          // 路况图层是否已成功打开
    private int zoomLevel = 17;
    private LatLng lastPos;
    private float pressXv, pressYv;
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    private Object lastRouteRef;
    private int lastAltCount = -1;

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

    // ---------------------------------------------------------------- 初始化（与 v1 完全一致的最小集）

    private void ensureMap(Context c) {
        if (mv != null) return;
        try {
            AmapSupport.init(c);                 // 隐私合规 + Key，必须在 new MapView 之前
            mv = new MapView(c);
            mv.onCreate(null);
            amap = mv.getMap();
            if (amap != null) {
                amap.setMapType(AMap.MAP_TYPE_NORMAL);   // 夜间底图等拿到定位后再切
                amap.getUiSettings().setZoomControlsEnabled(false);
                amap.getUiSettings().setMyLocationButtonEnabled(false);
                amap.getUiSettings().setRotateGesturesEnabled(false);
                amap.getUiSettings().setTiltGesturesEnabled(false);
                amap.setOnMapLongClickListener(new AMap.OnMapLongClickListener() {
                    @Override public void onMapLongClick(LatLng p) {
                        try {
                            Point s = amap.getProjection().toScreenLocation(p);
                            if (s != null) { pressXv = s.x; pressYv = s.y; }
                        } catch (Throwable ignored) { }
                        pressLa = p.latitude;
                        pressLo = p.longitude;
                        performLongClick();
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

    // ---------------------------------------------------------------- 挂载 / 卸载（保持 v1 的写法）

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

    /**
     * v6 关键修复：主界面 rebuild（选语言、改主题都会走 Main.build0）时会 root.removeAllViews()，
     * 而高德 MapView 是本类的兄弟视图；如果在本类 onDetachedFromWindow 里同步 removeView，
     * 就会在父布局的拆解循环里改动 children 数组 —— Android 4.4（车机是 API 17）上直接
     * NullPointerException 崩在 ViewGroup.dispatchDetachedFromWindow。
     * 所以：先把地图视图从父布局摘掉（此时层级还完整，摘除是安全的），再交给系统拆整棵树。
     * Main.build0 里会在 removeAllViews() 之前调用本方法。
     */
    public void detachMapNow() {
        released = true;
        MapView mvLocal = mv;
        mv = null;
        amap = null;
        car = null;
        pin = null;
        routeEdge = null;
        routeIn = null;
        altLines.clear();
        trafficOn = false;
        nightApplied = false;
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
        // 不在父布局拆解循环里同步改兄弟节点：只 disarm 引用，真正的 remove/destroy 交给
        // detachMapNow()（Main.build0 提前调用）或本方法末尾 post 到主线程执行。
        final MapView mvLocal = mv;
        final ViewParent pLocal = (mvLocal == null) ? null : mvLocal.getParent();
        mv = null;
        amap = null;
        car = null;
        pin = null;
        trafficOn = false;
        nightApplied = false;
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

    // ---------------------------------------------------------------- GPS 与车标

    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo) || amap == null) return;
        fix = true;
        try {
            // 地图已经出过图、也拿到定位了，这时候再开路况/切夜间底图最安全
            applyNightIfNeeded();
            enableTrafficOnce();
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

    /** 路况图层只开一次，而且推迟到地图真正出图之后，避免启动期碰原生图层。 */
    private void enableTrafficOnce() {
        if (trafficOn || amap == null) return;
        try {
            amap.setTrafficEnabled(true);
            trafficOn = true;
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
                + " · 路况" + (trafficOn ? "开" : "待定位后开")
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
    void refreshAutoZoom() { /* 自动缩放交给高德相机 */ }

    /** LiveMapView.cycleZoom() 直接改私有 zoom 字段，不走 zoomBy()，所以单独接管。 */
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
        if (amap == null || nightApplied) return;
        boolean n = nightNow();
        nightApplied = true;
        night = n;
        if (!n) return;
        try {
            amap.setMapType(AMap.MAP_TYPE_NIGHT);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }
}
