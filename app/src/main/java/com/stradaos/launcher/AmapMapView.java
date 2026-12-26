package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.MapView;
import com.amap.api.maps.TextureMapView;
import com.amap.api.maps.model.BitmapDescriptorFactory;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.maps.model.Polyline;
import com.amap.api.maps.model.PolylineOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

/**
 * 高德地图版「首页实时地图」—— v8。
 *
 * 为什么从 MapView 换成 TextureMapView：
 *   v6（拆树前 removeView + onDestroy）在车机上崩在 SurfaceView.updateWindow（surface 已释放，
 *   但 4.4 的 ViewTreeObserver 还挂着一次 onPreDraw）；
 *   v7（MapView 进程级单例、永不销毁、复用它）不再崩，但车机上底图整块不出来
 *   —— 被摘下再挂回去的 SurfaceView 已经把 GL 渲染目标丢了，SDK 也不会自己重建。
 *
 *   结论：这套 4.4 车机上「SurfaceView + 拆装」这条路两头都堵。
 *   v8 改用 TextureMapView（TextureView 实现，不碰 SurfaceView.updateWindow，
 *   拆装/重建都能自己重建纹理），并且恢复成「每次重建新建一个实例」，
 *   销毁动作延后到拆树结束之后（postDelayed），避免在 removeAllViews 循环里动 native。
 *
 * 另外新增诊断文件 map.txt（/sdcard/Android/data/<包名>/files/map.txt）：
 * 创建 / 挂载 / 尺寸 / onResume / onPause / onDestroy / 底图加载完成回调 / 异常堆栈，
 * 全部按时间顺序写进去。下次真机上底图不出来，只看这一个文件就能分清是
 * 「控件没建出来」「控件 0x0」「底图瓦片没加载」还是「跑的时候抛异常」。
 */
public class AmapMapView extends LiveMapView {

    private static final int COLOR_ROUTE_EDGE = 0xFF1B1F26;   // 路线外描边（深色）
    private static final int COLOR_ROUTE_IN   = 0xFFFE3211;   // 路线主色，沿用 Main.RED
    private static final int COLOR_ALT         = 0xB32F7DFF;  // 备选路线（半透明蓝）

    private static boolean crashHooked;   // 整个进程只装一次
    private static File diagFile;         // map.txt
    private static long t0;

    private View mv;                      // TextureMapView（首选）或 MapView（兜底）
    private AMap amap;
    private boolean texture;              // 当前 mv 是不是 TextureMapView

    private Marker car;                   // 车标
    private Marker pin;                   // 搜索/选点图钉
    private Polyline routeEdge, routeIn;  // 当前路线（描边 + 主色）
    private final List<Polyline> altLines = new ArrayList<Polyline>();

    private boolean fix;
    private boolean exploring;
    private boolean released;             // 已经被卸载/主动清掉，之后不再碰 native
    private boolean night;                // 当前底图是否为夜间
    private boolean nightApplied;         // 是否已经按时间切过一次
    private boolean trafficOn;            // 路况图层是否已成功打开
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

    // ---------------------------------------------------------------- 诊断日志

    /** map.txt：一行一件事，带相对启动的毫秒数。只写，不抛。 */
    static void diag(Context c, String s) {
        try {
            if (diagFile == null) {
                File dir = c.getExternalFilesDir(null);
                if (dir == null) dir = c.getFilesDir();
                if (dir == null) return;
                dir.mkdirs();
                diagFile = new File(dir, "map.txt");
                t0 = System.currentTimeMillis();
                PrintWriter w = new PrintWriter(new OutputStreamWriter(
                        new FileOutputStream(diagFile, false), "UTF-8"), true);
                w.println("start=" + new Date());
                w.println("pkg=" + c.getPackageName());
                w.close();
            }
            PrintWriter w = new PrintWriter(new OutputStreamWriter(
                    new FileOutputStream(diagFile, true), "UTF-8"), true);
            w.println("+" + (System.currentTimeMillis() - t0) + "ms  " + s);
            w.close();
        } catch (Throwable ignored) { }
    }

    private static String trace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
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
                    diag(app, "!!! 未捕获异常 " + e);
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(th, e);
            }
        });
    }

    // ---------------------------------------------------------------- 初始化

    private void ensureMap(Context c) {
        if (mv != null) return;
        try {
            AmapSupport.init(c);                 // 隐私合规 + Key，必须在创建地图控件之前
        } catch (Throwable t) {
            diag(c, "AmapSupport.init 异常 " + trace(t));
        }

        // 首选 TextureMapView：TextureView 实现，拆装/重建不会像 SurfaceView 那样丢 GL 目标
        try {
            TextureMapView tmv = new TextureMapView(c);
            tmv.onCreate(null);
            AMap m = tmv.getMap();
            if (m != null) {
                mv = tmv;
                amap = m;
                texture = true;
                diag(c, "new TextureMapView 成功");
            } else {
                diag(c, "TextureMapView.getMap() 为 null，改试 MapView");
                try { tmv.onDestroy(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            diag(c, "new TextureMapView 失败，改试 MapView：" + trace(t));
        }

        if (mv == null) {
            try {
                MapView smv = new MapView(c);
                smv.onCreate(null);
                AMap m = smv.getMap();
                if (m != null) {
                    mv = smv;
                    amap = m;
                    texture = false;
                    diag(c, "new MapView（SurfaceView 兜底）成功");
                }
            } catch (Throwable t) {
                diag(c, "new MapView 也失败：" + trace(t));
            }
        }

        if (amap == null) {
            diag(c, "地图控件创建失败，本次不显示底图");
            return;
        }

        try {
            amap.setMapType(AMap.MAP_TYPE_NORMAL);   // 夜间底图等拿到定位后再切
            amap.getUiSettings().setZoomControlsEnabled(false);
            amap.getUiSettings().setMyLocationButtonEnabled(false);
            amap.getUiSettings().setRotateGesturesEnabled(false);
            amap.getUiSettings().setTiltGesturesEnabled(false);
            amap.setOnMapLoadedListener(new AMap.OnMapLoadedListener() {
                @Override public void onMapLoaded() {
                    diag(getContext(), "底图加载完成回调 onMapLoaded（瓦片已出图）");
                }
            });
        } catch (Throwable t) {
            diag(c, "底图参数设置异常 " + trace(t));
        }
        bindListeners();
    }

    /** 长按回调：每次新建都要绑，否则回调挂在旧实例上。 */
    private void bindListeners() {
        if (amap == null) return;
        try {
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
        } catch (Throwable t) { t.printStackTrace(); }
    }

    private boolean nightNow() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h >= 19 || h < 7;
    }

    // ---------------------------------------------------------------- 生命周期转发

    private void lifeOnResume() {
        if (mv == null) return;
        try {
            if (texture) ((TextureMapView) mv).onResume(); else ((MapView) mv).onResume();
            diag(getContext(), "onResume");
        } catch (Throwable t) { diag(getContext(), "onResume 异常 " + trace(t)); }
    }

    private void lifeOnPause() {
        if (mv == null) return;
        try {
            if (texture) ((TextureMapView) mv).onPause(); else ((MapView) mv).onPause();
            diag(getContext(), "onPause");
        } catch (Throwable t) { diag(getContext(), "onPause 异常 " + trace(t)); }
    }

    private void lifeOnDestroy() {
        if (mv == null) return;
        View local = mv;
        try {
            if (texture) ((TextureMapView) local).onDestroy(); else ((MapView) local).onDestroy();
            diag(getContext(), "onDestroy（释放 native）");
        } catch (Throwable t) { diag(getContext(), "onDestroy 异常 " + trace(t)); }
    }

    // ---------------------------------------------------------------- 挂载 / 卸载

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        released = false;
        ensureMap(getContext());
        ViewParent p = getParent();
        if (mv == null || !(p instanceof ViewGroup)) {
            diag(getContext(), "挂载失败：mv=" + (mv == null ? "null" : "ok") + " parent=" + p);
            return;
        }
        ViewGroup vg = (ViewGroup) p;
        if (mv.getParent() != null) {                 // 还在旧布局上就先摘下来
            try {
                ViewParent old = mv.getParent();
                if (old instanceof ViewGroup) ((ViewGroup) old).removeView(mv);
            } catch (Throwable t) { t.printStackTrace(); }
        }
        if (mv.getParent() == null) {
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp == null) lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            try {
                vg.addView(mv, vg.indexOfChild(this) + 1, lp);
            } catch (Throwable t) {
                diag(getContext(), "addView 异常 " + trace(t));
            }
        }
        mv.setVisibility(getVisibility());
        lifeOnResume();
        final View check = mv;
        final int selfW = getWidth(), selfH = getHeight();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                diag(getContext(), "尺寸检查：我=" + selfW + "x" + selfH
                        + " 地图=" + check.getWidth() + "x" + check.getHeight()
                        + " 可见=" + check.getVisibility());
            }
        }, 1500);
    }

    /**
     * 重建界面（选语言、换主题都会走 Main.build0 → root.removeAllViews）之前的预处理：
     * 先 onPause，再把地图视图从父布局摘下来（此时层级完整，安全）；
     * onDestroy 用 postDelayed 推到拆树之后再执行，避免在 removeAllViews 循环里动 native。
     */
    public void detachMapNow() {
        released = true;
        View local = mv;
        mv = null;
        amap = null;
        car = null;
        pin = null;
        routeEdge = null;
        routeIn = null;
        altLines.clear();
        trafficOn = false;
        nightApplied = false;
        if (local == null) return;
        try {
            if (texture) ((TextureMapView) local).onPause(); else ((MapView) local).onPause();
            diag(getContext(), "detachMapNow: onPause");
        } catch (Throwable t) { diag(getContext(), "detachMapNow onPause 异常 " + trace(t)); }
        try {
            ViewParent p = local.getParent();
            if (p instanceof ViewGroup) ((ViewGroup) p).removeView(local);
        } catch (Throwable t) { diag(getContext(), "detachMapNow removeView 异常 " + trace(t)); }

        final View dying = local;
        final boolean tex = texture;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (tex) ((TextureMapView) dying).onDestroy(); else ((MapView) dying).onDestroy();
                    diag(getContext(), "延后 onDestroy 完成（拆树已结束）");
                } catch (Throwable t) { diag(getContext(), "延后 onDestroy 异常 " + trace(t)); }
            }
        }, 600);
    }

    @Override
    protected void onDetachedFromWindow() {
        released = true;
        final View local = mv;
        mv = null;
        amap = null;
        car = null;
        pin = null;
        trafficOn = false;
        nightApplied = false;
        super.onDetachedFromWindow();
        if (local == null) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    ViewParent p = local.getParent();
                    if (p instanceof ViewGroup) ((ViewGroup) p).removeView(local);
                    if (texture) ((TextureMapView) local).onPause(); else ((MapView) local).onPause();
                    if (texture) ((TextureMapView) local).onDestroy(); else ((MapView) local).onDestroy();
                    diag(getContext(), "onDetachedFromWindow：已摘除并释放");
                } catch (Throwable t) { diag(getContext(), "onDetachedFromWindow 异常 " + trace(t)); }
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
        if (visibility == VISIBLE) lifeOnResume(); else lifeOnPause();
    }

    @Override
    protected void onDraw(Canvas c) { /* 底图由高德地图控件画，本类不画 */ }

    // ---------------------------------------------------------------- GPS 与车标

    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo) || amap == null) return;
        fix = true;
        try {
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
                diag(getContext(), String.format("首帧定位 %.6f,%.6f 相机锁定", g[0], g[1]));
            } else {
                car.setPosition(p);
                if (!Float.isNaN(br)) car.setRotateAngle(-br);
                if (!exploring) amap.animateCamera(CameraUpdateFactory.newLatLng(p));
            }
        } catch (Throwable t) {
            diag(getContext(), "setPosition 异常 " + trace(t));
        }
    }

    /** 路况图层只开一次，而且推迟到地图真正出图之后。 */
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
        return "高德地图·" + (texture ? "Texture" : "Surface") + " · "
                + (fix ? "GPS 已定位" : "等待 GPS")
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
