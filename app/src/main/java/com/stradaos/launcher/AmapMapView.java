package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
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
 * 高德地图版「首页实时地图」—— v10。
 *
 * 前九版为什么都不行（车机实测）：
 *   v1 只出底图 → 能正常出中文底图，说明 Key / 包名 / 签名 / 网络都没问题；
 *   v5 推迟初始化 → 选完语言重建界面时 NPE 崩在 ViewGroup.dispatchDetachedFromWindow；
 *   v6 拆树前 removeView + onDestroy → 崩在 SurfaceView.updateWindow；
 *   v7 SurfaceView 单例、永不销毁、搬来搬去复用 → 不崩，但底图整块空白（GL 目标已丢）；
 *   v8 / v9 换 TextureMapView → 不崩、也不空白，就是不出图（这套 4.4 车机的 GPU 上
 *       纹理版根本没画帧，露出的是 StradaOS 自己那张装饰底图 MapView 的深色底）。
 *
 * v10 的做法换个方向：不再跟「重建界面」抢地图控件，而是让地图控件根本不在被重建的那棵树里。
 *   1. 地图控件（Surface 版 MapView，也就是 v1 能出图的那个实现）挂到 Activity 的 root 上，
 *      root 是 setContentView 的内容视图，整场只建一次，Main.build0 的 root.removeAllViews()
 *      永远碰不到它（CI 补丁让那次清理跳过带 tag 的地图控件）；
 *      放在 root 的 0 号位 → 画在主题背景之上、所有卡片 / 车形 / 导航提示之下，
 *      于是地图正好只从 LiveMapView 那个透明的「地图洞」里露出来。
 *   2. 地图控件从不 detach / 从不 onDestroy，所以 4.4 上那个「SurfaceView 被摘下再挂回就丢
 *      渲染目标」的坑彻底绕过；也不再需要 detachMapNow。
 *   3. 每次布局都把自己的屏幕矩形算出来，平移地图控件去对齐（换主题、横竖屏都跟得上）。
 *   4. 顺手把主题里那张「假地图」（com.stradaos.launcher.MapView 画的灰路 + 红路线）设为不可见，
 *      它原来盖在真地图下面/上面，是黑底的一部分。
 *   5. 屏幕上多一块 4 行诊断小字（底图是否出图、控件尺寸、最后一次异常），拍张照就能定位问题；
 *      底图真出图后它自己消失。同一份内容仍然写 map.txt。
 */
public class AmapMapView extends LiveMapView {

    private static final int COLOR_ROUTE_EDGE = 0xFF1B1F26;
    private static final int COLOR_ROUTE_IN   = 0xFFFE3211;
    private static final int COLOR_ALT         = 0xB32F7DFF;

    /** 地图控件身上的标记：CI 补丁里 root.removeAllViews 的替代循环靠它认人。 */
    static final String TAG_MAP = "strada-amap";
    static final String TAG_DIAG = "strada-amap-diag";

    // ---- 进程级单例：一个进程只有这一张地图，永远不摘、不销毁 ----
    private static View sMap;
    private static AMap sAmap;
    private static boolean sTexture;      // true=TextureMapView，false=MapView（Surface）
    private static boolean sBuilt;        // 控件是否创建成功
    private static boolean sLoaded;       // onMapLoaded 是否回来过
    private static String sLast = "启动";  // 最后一条状态（屏幕诊断最后一行用）
    private static TextView sDiagTv;
    private static boolean sHosting;      // 已经 post 了一次对齐任务

    private static boolean crashHooked;
    private static File diagFile;
    private static long t0;

    private Marker car;
    private Marker pin;
    private Polyline routeEdge, routeIn;
    private final List<Polyline> altLines = new ArrayList<Polyline>();

    private boolean fix;
    private boolean exploring;
    private boolean night;
    private boolean nightApplied;
    private boolean trafficOn;
    private int zoomLevel = 17;
    private LatLng lastPos;
    private float pressXv, pressYv;
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    private Object lastRouteRef;
    private int lastAltCount = -1;

    public AmapMapView(Context c, float scale, float radiusPx) {
        super(c, scale, radiusPx);
        setWillNotDraw(true);          // 地图由高德控件画，本类一个像素都不画
        setBackgroundColor(Color.TRANSPARENT);
        installCrashLog(c);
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

    /** 写文件 + 记到屏幕诊断最后一行。 */
    private static void note(Context c, String s) {
        diag(c, s);
        sLast = s;
        refreshDiag();
    }

    private static String trace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        String s = sw.toString();
        int i = s.indexOf('\n');
        return i > 0 ? s.substring(0, i) : s;
    }

    // ---------------------------------------------------------------- 崩溃日志

    private void installCrashLog(Context c) {
        if (crashHooked) return;
        crashHooked = true;
        final Context app = c.getApplicationContext() == null ? c : c.getApplicationContext();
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

    // ---------------------------------------------------------------- 创建地图控件

    private static void ensureMap(Context c) {
        if (sMap != null || sBuilt) return;
        sBuilt = true;
        try {
            AmapSupport.init(c);                  // 隐私合规 + Key，必须在 new 地图控件之前
        } catch (Throwable t) {
            note(c, "AmapSupport.init 异常 " + trace(t));
        }

        // 先用 Surface 版 MapView：v1 就是它，在那台车机上确认能出图
        try {
            com.amap.api.maps.MapView mv = new com.amap.api.maps.MapView(c);
            mv.onCreate(null);
            AMap m = mv.getMap();
            if (m != null) {
                sMap = mv;
                sAmap = m;
                sTexture = false;
                sMap.setTag(TAG_MAP);
                note(c, "创建成功：MapView（Surface）");
            } else {
                note(c, "MapView.getMap() 为 null，改试 TextureMapView");
                try { mv.onDestroy(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            note(c, "new MapView 失败：" + trace(t));
        }

        if (sMap == null) {
            try {
                com.amap.api.maps.TextureMapView tm = new com.amap.api.maps.TextureMapView(c);
                tm.onCreate(null);
                AMap m = tm.getMap();
                if (m != null) {
                    sMap = tm;
                    sAmap = m;
                    sTexture = true;
                    sMap.setTag(TAG_MAP);
                    note(c, "创建成功：TextureMapView（兜底）");
                }
            } catch (Throwable t) {
                note(c, "TextureMapView 也失败：" + trace(t));
            }
        }

        if (sAmap == null) {
            note(c, "地图控件创建失败，本次不显示底图");
            refreshDiag();
            return;
        }

        try {
            sAmap.setMapType(AMap.MAP_TYPE_NORMAL);
            sAmap.getUiSettings().setZoomControlsEnabled(false);
            sAmap.getUiSettings().setMyLocationButtonEnabled(false);
            sAmap.getUiSettings().setRotateGesturesEnabled(false);
            sAmap.getUiSettings().setTiltGesturesEnabled(false);
            sAmap.setOnMapLoadedListener(new AMap.OnMapLoadedListener() {
                @Override public void onMapLoaded() {
                    sLoaded = true;
                    note(ctxOf(), "底图已出图（onMapLoaded）");
                    hideDiagSoon();
                }
            });
        } catch (Throwable t) {
            note(c, "底图参数设置异常 " + trace(t));
        }
        bindListeners(c);
        refreshDiag();
    }

    private static Context sCtx;

    private static Context ctxOf() {
        if (sCtx != null) return sCtx;
        try { return sMap == null ? null : sMap.getContext(); } catch (Throwable t) { return null; }
    }

    private static void bindListeners(final Context c) {
        if (sAmap == null) return;
        try {
            sAmap.setOnMapLongClickListener(new AMap.OnMapLongClickListener() {
                @Override public void onMapLongClick(LatLng p) {
                    try {
                        Point s = sAmap.getProjection().toScreenLocation(p);
                        if (s != null) { sPressX = s.x; sPressY = s.y; }
                    } catch (Throwable ignored) { }
                    sPressLa = p.latitude;
                    sPressLo = p.longitude;
                    if (sLongTarget != null) sLongTarget.onAmapLongClick();
                }
            });
        } catch (Throwable t) { t.printStackTrace(); }
    }

    // 长按回调要转给「当前活着的那个实例」
    private static float sPressX, sPressY;
    private static double sPressLa = Double.NaN, sPressLo = Double.NaN;
    private static AmapMapView sLongTarget;

    private void onAmapLongClick() {
        pressXv = sPressX;
        pressYv = sPressY;
        pressLa = sPressLa;
        pressLo = sPressLo;
        try { performLongClick(); } catch (Throwable t) { t.printStackTrace(); }
    }

    // ---------------------------------------------------------------- 挂载 / 对齐

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        sCtx = getContext();
        sLongTarget = this;
        hideFakeMap();
        ensureMap(getContext());
        postHost();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        sLongTarget = this;
        postHost();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        postHost();
    }

    private void postHost() {
        if (sHosting) return;
        sHosting = true;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                sHosting = false;
                try { hostMap(); } catch (Throwable t) { note(getContext(), "hostMap 异常 " + trace(t)); }
            }
        });
    }

    /** 主题里那张假的装饰地图（灰路 + 红路线）挡住真地图，直接设成不可见。 */
    private void hideFakeMap() {
        try {
            ViewParent p = getParent();
            if (!(p instanceof ViewGroup)) return;
            ViewGroup vg = (ViewGroup) p;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch == null || ch == this) continue;
                if ("com.stradaos.launcher.MapView".equals(ch.getClass().getName())) {
                    if (ch.getVisibility() != View.INVISIBLE) {
                        ch.setVisibility(View.INVISIBLE);
                        diag(getContext(), "隐藏装饰假地图");
                    }
                }
            }
        } catch (Throwable t) { t.printStackTrace(); }
    }

    /** 找到 setContentView 的那个 root（Main.root：DecorView 里 android.R.id.content 的第一个子 View）。 */
    private ViewGroup findRoot() {
        try {
            View top = this;
            while (true) {
                ViewParent p = top.getParent();
                if (!(p instanceof View)) break;
                top = (View) p;
            }
            if (top instanceof ViewGroup) {
                ViewGroup d = (ViewGroup) top;
                for (int i = 0; i < d.getChildCount(); i++) {
                    View ch = d.getChildAt(i);
                    if (ch instanceof ViewGroup && ch.getId() == android.R.id.content) {
                        ViewGroup content = (ViewGroup) ch;
                        if (content.getChildCount() > 0) {
                            View first = content.getChildAt(0);
                            if (first instanceof ViewGroup) return (ViewGroup) first;
                        }
                        return content;
                    }
                }
            }
            if (top instanceof ViewGroup) return (ViewGroup) top;
        } catch (Throwable t) { t.printStackTrace(); }
        return null;
    }

    /** 把自己的屏幕矩形算出来，把地图控件摆到 root 的 0 号位、正好盖住这块矩形。 */
    private void hostMap() {
        View map = sMap;
        if (map == null) return;
        ViewGroup root = findRoot();
        if (root == null) {
            note(getContext(), "找不到 root，地图无处安放");
            return;
        }
        hideFakeMap();
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        int x = 0, y = 0;
        View v = this;
        while (v != root) {
            x += v.getLeft();
            y += v.getTop();
            ViewParent p = v.getParent();
            if (!(p instanceof View)) return;
            v = (View) p;
        }
        int lx = x - root.getPaddingLeft();
        int ty = y - root.getPaddingTop();
        if (lx < 0) lx = 0;
        if (ty < 0) ty = 0;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = lx;
        lp.topMargin = ty;
        lp.gravity = Gravity.TOP | Gravity.LEFT;

        boolean added = false;
        if (map.getParent() != root) {
            ViewParent old = map.getParent();
            if (old instanceof ViewGroup) {
                try { ((ViewGroup) old).removeView(map); } catch (Throwable t) { t.printStackTrace(); }
            }
            try {
                root.addView(map, 0, lp);
                added = true;
            } catch (Throwable t) {
                note(getContext(), "addView 异常 " + trace(t));
                return;
            }
        } else {
            map.setLayoutParams(lp);
            if (root.indexOfChild(map) != 0) {
                try { root.removeView(map); root.addView(map, 0, lp); added = true; } catch (Throwable t) { t.printStackTrace(); }
            }
        }
        map.setVisibility(getVisibility() == View.GONE ? View.GONE : View.VISIBLE);

        // 诊断小字：贴在地图左上角，压在 root 最上层
        ensureDiagTv(root, lx, ty);
        if (added) {
            diag(getContext(), "地图已挂到 root[0]，位置 " + lx + "," + ty + " 尺寸 " + w + "x" + h);
            // 和 v1（能出图的那版）一样：挂上去之后要 onResume 一次，高德才开始出帧
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (sMap == null) return;
                        if (sTexture) ((com.amap.api.maps.TextureMapView) sMap).onResume();
                        else ((com.amap.api.maps.MapView) sMap).onResume();
                        diag(getContext(), "地图 onResume（开始出帧）");
                    } catch (Throwable t) {
                        note(getContext(), "地图 onResume 异常 " + trace(t));
                    }
                }
            }, 200);
        }
        refreshDiag();
    }

    private static void ensureDiagTv(ViewGroup root, int x, int y) {
        try {
            if (sDiagTv == null) {
                TextView tv = new TextView(root.getContext());
                tv.setTag(TAG_DIAG);
                tv.setTextSize(9f);
                tv.setTextColor(0xFFFFFFFF);
                tv.setBackgroundColor(0xB3000000);
                tv.setPadding(6, 4, 6, 4);
                sDiagTv = tv;
            }
            if (sDiagTv.getParent() != root) {
                ViewParent old = sDiagTv.getParent();
                if (old instanceof ViewGroup) ((ViewGroup) old).removeView(sDiagTv);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2);
                lp.leftMargin = Math.max(0, x + 4);
                lp.topMargin = Math.max(0, y + 4);
                lp.gravity = Gravity.TOP | Gravity.LEFT;
                root.addView(sDiagTv, lp);
            }
        } catch (Throwable t) { t.printStackTrace(); }
    }

    private static void refreshDiag() {
        final TextView tv = sDiagTv;
        if (tv == null) return;
        final String txt = "高德 " + (sTexture ? "Texture" : "Surface")
                + (sBuilt ? "" : " 未建") + (sLoaded ? " 已出图" : " 未出图")
                + (sMap == null ? "" : (" " + sMap.getWidth() + "x" + sMap.getHeight()))
                + "\n挂载：" + (sMap != null && sMap.getParent() != null ? "是" : "否")
                + (sAmap == null ? " · 无地图对象" : "")
                + "\n最后：" + (sLast == null ? "" : sLast);
        try {
            tv.post(new Runnable() {
                @Override public void run() { tv.setText(txt); }
            });
        } catch (Throwable ignored) { }
    }

    private static void hideDiagSoon() {
        final TextView tv = sDiagTv;
        if (tv == null) return;
        try {
            tv.postDelayed(new Runnable() {
                @Override public void run() {
                    try { tv.setVisibility(View.GONE); } catch (Throwable ignored) { }
                }
            }, 8000);
        } catch (Throwable ignored) { }
    }

    /** CI 补丁里还会调它：v10 不再需要「重建前摘地图」，留个空实现兼容旧补丁。 */
    public void detachMapNow() { /* v10：地图控件不摘、不销毁 */ }

    @Override
    protected void onDraw(Canvas c) { /* 底图由高德控件画，本类不画 */ }

    // ---------------------------------------------------------------- GPS 与车标

    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo) || sAmap == null) return;
        fix = true;
        try {
            applyNightIfNeeded();
            enableTrafficOnce();
            maybeRefreshRoute();
            double[] g = Gcj02.wgs2gcj(la, lo);
            LatLng p = new LatLng(g[0], g[1]);
            lastPos = p;
            if (car == null) {
                car = sAmap.addMarker(new MarkerOptions().position(p).anchor(0.5f, 0.5f)
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE)));
                sAmap.moveCamera(CameraUpdateFactory.newLatLngZoom(p, zoomLevel));
                note(getContext(), String.format("首帧定位 %.6f,%.6f", g[0], g[1]));
            } else {
                car.setPosition(p);
                if (!Float.isNaN(br)) car.setRotateAngle(-br);
                if (!exploring) sAmap.animateCamera(CameraUpdateFactory.newLatLng(p));
            }
        } catch (Throwable t) {
            note(getContext(), "setPosition 异常 " + trace(t));
        }
    }

    private void enableTrafficOnce() {
        if (trafficOn || sAmap == null) return;
        try {
            sAmap.setTrafficEnabled(true);
            trafficOn = true;
        } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    public boolean hasFix() { return fix; }

    @Override
    public boolean usingFile() { return false; }

    @Override
    public boolean offline() { return false; }

    @Override
    public String diag() {
        if (sAmap == null) return "高德地图 · 视图创建失败";
        return "高德地图·" + (sTexture ? "Texture" : "Surface")
                + (sLoaded ? " · 底图已出图" : " · 底图未出图")
                + " · " + (fix ? "GPS 已定位" : "等待 GPS")
                + " · " + (night ? "夜间" : "日间") + "底图";
    }

    // ---------------------------------------------------------------- 缩放

    @Override
    void zoomBy(int d) {
        if (sAmap == null) return;
        zoomLevel = Math.max(3, Math.min(19, zoomLevel + d));
        try { sAmap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void setZoom(int z) {
        if (sAmap == null) return;
        zoomLevel = Math.max(3, Math.min(19, z));
        try { sAmap.moveCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void autoZoom() {
        if (sAmap == null) return;
        exploring = false;
        zoomLevel = 17;
        try {
            if (lastPos != null) sAmap.animateCamera(CameraUpdateFactory.newLatLngZoom(lastPos, zoomLevel));
            else sAmap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel));
        } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    void refreshAutoZoom() { /* 自动缩放交给高德相机 */ }

    @Override
    public void cycleZoom() {
        if (sAmap == null) return;
        zoomLevel = zoomLevel >= 17 ? 14 : zoomLevel + 1;
        try { sAmap.animateCamera(CameraUpdateFactory.zoomTo(zoomLevel)); } catch (Throwable t) { t.printStackTrace(); }
    }

    @Override
    boolean isExploring() { return exploring; }

    @Override
    void explore() { exploring = true; }

    @Override
    void follow() {
        exploring = false;
        if (sAmap == null || lastPos == null) return;
        try { sAmap.animateCamera(CameraUpdateFactory.newLatLng(lastPos)); } catch (Throwable t) { t.printStackTrace(); }
    }

    // ---------------------------------------------------------------- 搜索 / 选点图钉

    @Override
    void setPin(double lat, double lon) {
        if (sAmap == null) return;
        try {
            if (Double.isNaN(lat) || Double.isNaN(lon)) {
                if (pin != null) { pin.remove(); pin = null; }
                return;
            }
            double[] g = Gcj02.wgs2gcj(lat, lon);
            LatLng p = new LatLng(g[0], g[1]);
            if (pin == null) {
                pin = sAmap.addMarker(new MarkerOptions().position(p).anchor(0.5f, 1f)
                        .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_RED)));
            } else {
                pin.setPosition(p);
            }
        } catch (Throwable t) { t.printStackTrace(); }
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
        if (sAmap == null) return;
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
        } catch (Throwable t) { t.printStackTrace(); }
    }

    private void drawRouteLine(Nav.Route r, boolean alt) {
        if (r == null || r.pts == null || r.pts.length < 4) return;
        List<LatLng> pts = toGcjList(r.pts);
        if (pts.size() < 2) return;
        float dens = getResources() == null ? 2f : getResources().getDisplayMetrics().density;

        if (alt) {
            PolylineOptions o = new PolylineOptions().addAll(pts)
                    .width(Math.max(3f, 5f * dens)).color(COLOR_ALT).zIndex(8f);
            altLines.add(sAmap.addPolyline(o));
            return;
        }
        routeEdge = sAmap.addPolyline(new PolylineOptions().addAll(pts)
                .width(Math.max(7f, 12f * dens)).color(COLOR_ROUTE_EDGE).zIndex(9f));
        routeIn = sAmap.addPolyline(new PolylineOptions().addAll(pts)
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
        } catch (Throwable t) { t.printStackTrace(); }
    }

    // ---------------------------------------------------------------- 夜间底图

    private void applyNightIfNeeded() {
        if (sAmap == null || nightApplied) return;
        boolean n = nightNow();
        nightApplied = true;
        night = n;
        if (!n) return;
        try { sAmap.setMapType(AMap.MAP_TYPE_NIGHT); } catch (Throwable t) { t.printStackTrace(); }
    }

    private boolean nightNow() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h >= 19 || h < 7;
    }
}
