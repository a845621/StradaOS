package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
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
 *
 * v11（车机实测 v10 仍然黑底、诊断小字正常显示后改）—— 找到了 v10 真正的错处：**画得太早**。
 *   SurfaceView 只有在自己那一笔「画」之后才是可见的那一层；画在它前面的东西（root 的背景色、
 *   地图卡自己的深色底、装饰假地图）会被它打通成洞，但**画在它后面的东西会盖在它上面**。
 *   v10 把地图放在 root 的 0 号位 = 整棵树的第一个画，于是后面那一整张深色卡片直接糊在它上面，
 *   底图其实在出、只是被盖住了（所以诊断小字里「已挂载 / 已 onResume」一切正常却看不见图）。
 *   而 v1 之所以能出图，是因为它挂在「地图卡」里、位置在地图卡自己的背景之后、装饰之前。
 *   v11 就把 v1 这个唯一验证过的顺序找回来：
 *     A. 首选：挂进地图卡，紧跟在透明的占位控件后面 → 盖住卡底，被车形/导航提示/按钮盖住；
 *        界面重建会连卡一起拆掉，那就作废旧地图、按新卡重新建一个（每次都是全新的，不在老实例上
 *        搬来搬去，v7 的空白就是这么来的）。
 *     B. 兜底：8 秒还没出图，就自动把地图改挂到 root 的最上层并 setZOrderOnTop(true) 强制置顶，
 *        即使真是层级问题也能硬露出来。走哪条路、到哪一步，诊断小字里都写着。
 *
 * v12（车机实测 v11：map.txt 显示"挂进地图卡 index=1 → 底图已出图 onMapLoaded → onResume"，
 *      但屏幕上地图区还是主题的紫色磨砂底，瓦片一个都没有）——说明**瓦片已经加载完、控件也活着，
 *      只是屏幕上看到的仍是窗口内容，不是 Surface 那一层**。所以 v12 干三件事：
 *   1. onResume 改成"挂上就立刻做一次 + 600ms 再补一次"（v1 就是立刻做的，v11 拖到加载完之后才做）。
 *   2. 把「地图卡」的视图树原样写进 map.txt（祖先链 + 每个同级兄弟的类名 / 可见性 / 尺寸 / 有没有底色），
 *      谁压在地图上面、谁是不透明的，一眼就能看出来。
 *   3. 连续检查 Surface 是否真的建起来（valid / 尺寸 / 挂着 / 可见），
 *      一旦"已出图 + Surface 有效"却还看不见，就自动 setZOrderOnTop(true) 把地图顶到 SurfaceFlinger 最上层再 onResume。
 *   诊断小字改成 30 秒后才消失（之前 8 秒就没了，出问题时正好错过）。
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
    private static AmapMapView sOwner;    // 当前这张地图属于哪个占位控件（界面重建会造新的）
    private static boolean sFallbackTop;  // 是否已经改走「root 顶层 + 强制置顶」
    private static boolean sResumed;      // 是否已经 onResume 过
    private static boolean sFallbackArmed;// 兜底计时器是否已经排上
    private static boolean sInCard;       // 现在是不是挂在「地图卡」里
    private static boolean sForcedTop;    // 是否已经强制置顶（setZOrderOnTop）
    private static boolean sPolling;      // Surface 检查是否已经排上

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
        // 界面重建（选语言 / 换主题）会造一个新的占位控件，旧的整棵界面已经拆掉了：
        // 旧地图连卡一起被拆、Surface 已废，只能作废重建，不能拿旧实例硬搬（那就是 v7 的空白）。
        if (sOwner != null && sOwner != this) {
            discardOld(getContext());
        }
        sOwner = this;
        hideFakeMap();
        ensureMap(getContext());
        // v14：回到 v1 的时机——挂上窗口的同一帧、同步 addView。
        // v12 的 map.txt 证明：改成 post 之后再挂，SurfaceHolder 12 秒一直是 valid=false（表面根本没建起来），
        // 所以底图 "已出图" 却一个像素都上不了屏。
        tryHostNow("挂上窗口的同一帧");
        startHeal();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        sLongTarget = this;
        if (sMap != null && sMap.getParent() == null) tryHostNow("onLayout 补挂");
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == View.VISIBLE) tryHostNow("变为可见");
    }

    private void tryHostNow(String why) {
        if (sMap == null) return;
        if (sFallbackTop) hostAtRoot();
        else hostInCard(why);
        refreshDiag();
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

    /** 把「地图卡」的层级原样写进 map.txt：谁在地图上面、谁挡着，一眼就能看出来。 */
    private static void dumpTree(View anchor) {
        if (anchor == null) return;
        try {
            StringBuilder sb = new StringBuilder("视图树（自下而上）：");
            View v = anchor;
            while (v != null) {
                sb.append("\n   ").append(v.getClass().getName())
                  .append(" vis=").append(v.getVisibility())
                  .append(" ").append(v.getWidth()).append("x").append(v.getHeight());
                ViewParent p = v.getParent();
                v = (p instanceof View) ? (View) p : null;
            }
            ViewParent p0 = anchor.getParent();
            if (p0 instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) p0;
                sb.append("\n同级（").append(p0.getClass().getSimpleName()).append("，共 ").append(g.getChildCount()).append(" 个）：");
                for (int i = 0; i < g.getChildCount(); i++) {
                    View ch = g.getChildAt(i);
                    if (ch == null) continue;
                    sb.append("\n   [").append(i).append("] ").append(ch.getClass().getName().replace("com.stradaos.launcher.", ""))
                      .append(" vis=").append(ch.getVisibility())
                      .append(" ").append(ch.getWidth()).append("x").append(ch.getHeight())
                      .append(" 底色=").append(ch.getBackground() == null ? "无" : "有");
                }
            }
            diag(sCtx, sb.toString());
        } catch (Throwable t) { diag(sCtx, "dumpTree 异常 " + trace(t)); }
    }

    /** 隔几秒看一眼 Surface 到底建没建起来、尺寸多少。 */
    private static void pollSurface(final int attempt) {
        if (attempt > 1 && !sPolling) return;
        if (attempt == 1) sPolling = true;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                if (sMap == null) return;
                boolean valid = false;
                try {
                    if (sMap instanceof SurfaceView) {
                        SurfaceHolder h = ((SurfaceView) sMap).getHolder();
                        valid = h != null && h.getSurface() != null && h.getSurface().isValid();
                    }
                } catch (Throwable t) { }
                diag(sCtx, "表面检查#" + attempt + " valid=" + valid
                        + " 尺寸=" + sMap.getWidth() + "x" + sMap.getHeight()
                        + " 挂着=" + (sMap.getParent() != null)
                        + " 可见=" + sMap.getVisibility()
                        + " 置顶=" + sForcedTop);
                if (attempt == 3) maybeForceTop(valid);
                if (attempt < 5) pollSurface(attempt + 1);
            }
        }, attempt == 1 ? 1500 : 2500);
    }

    /** 瓦片已经加载完、Surface 也有效，屏幕上却看不见 → 那就是被上层挡住了，强制把地图放到 SurfaceFlinger 最上层。 */
    private static void maybeForceTop(boolean valid) {
        if (sForcedTop || sMap == null) return;
        if (!sLoaded || !valid) {
            diag(sCtx, "暂不置顶：已出图=" + sLoaded + " surface=" + valid);
            return;
        }
        sForcedTop = true;
        try {
            if (sMap instanceof SurfaceView) ((SurfaceView) sMap).setZOrderOnTop(true);
            diag(sCtx, "已出图却看不见 → setZOrderOnTop(true) 强制置顶");
        } catch (Throwable t) { diag(sCtx, "置顶异常 " + trace(t)); }
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                sResumed = false;
                doResume("置顶后重新开始出帧");
            }
        }, 800);
    }

    /** 把旧地图作废：不摘、不搬，延迟销毁，然后让 ensureMap 重新建一个。 */    private static void discardOld(Context c) {
        final View old = sMap;
        sMap = null;
        sAmap = null;
        sBuilt = false;
        sLoaded = false;
        sResumed = false;
        sFallbackTop = false;
        sFallbackArmed = false;
        sInCard = false;
        sHealArmed = false;      // 新地图要重新开始自查 / 兜底计时
        sHeals = 0;
        sZMode = -1;             // 合成方式也要在新地图上重新套一次
        sZEscalated = false;
        sLast = "界面重建，旧地图作废";
        diag(c, sLast);
        if (old == null) return;
        // 延迟销毁：此刻它已经从窗口摘下了，4.4 上不会再触发 v6 那个 updateWindow NPE
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (old instanceof com.amap.api.maps.MapView) ((com.amap.api.maps.MapView) old).onDestroy();
                        else if (old instanceof com.amap.api.maps.TextureMapView) ((com.amap.api.maps.TextureMapView) old).onDestroy();
                        diag(sCtx, "旧地图已销毁");
                    } catch (Throwable t) { diag(sCtx, "旧地图销毁异常 " + trace(t)); }
                }
            }, 2500);
        } catch (Throwable t) { t.printStackTrace(); }
    }

    /** A：挂进地图卡，紧跟在透明占位控件后面（= v1 能出图的写法：同一个父容器、同一套 LayoutParams、同一帧）。 */
    private void hostInCard(String why) {
        View map = sMap;
        ViewParent p = getParent();
        if (!(p instanceof ViewGroup)) return;
        ViewGroup card = (ViewGroup) p;
        if (map.getParent() != card) {
            ViewParent oldParent = map.getParent();
            if (oldParent instanceof ViewGroup) {
                try { ((ViewGroup) oldParent).removeView(map); } catch (Throwable t) { t.printStackTrace(); }
            }
            int idx = card.indexOfChild(this);
            if (idx < 0) idx = card.getChildCount() - 1;
            idx = Math.max(0, Math.min(idx + 1, card.getChildCount()));
            // 照抄本类的 LayoutParams（v1 就是这么干的：地图和占位控件尺寸完全一致，不用等布局）
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp == null) lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            ViewGroup.LayoutParams use = new FrameLayout.LayoutParams(lp.width, lp.height);
            if (lp instanceof ViewGroup.MarginLayoutParams && use instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
                ((ViewGroup.MarginLayoutParams) use).setMargins(
                        m.leftMargin, m.topMargin, m.rightMargin, m.bottomMargin);
            }
            try {
                card.addView(map, idx, use);
                sInCard = true;
                note(getContext(), "地图挂进地图卡（" + why + "），index=" + idx);
                dumpTree(this);
            } catch (Throwable t) {
                note(getContext(), "挂进地图卡失败 " + trace(t));
                return;
            }
        }
        map.setVisibility(View.VISIBLE);
        resumeMapOnce();
        placeDiag();
        // v15：挂好之后立刻把"让表面站在窗口上面"这套合成方式套上去（只在第一次挂载时套，
        // 千万不能在每次 onLayout 都套一遍——套一次要重挂一次，会自己把自己转成死循环）
        if (sZMode < 0) applyZ(0, "v16 首次挂载后（v1 同款普通层）");
    }

    /** B：兜底——挂到 root 最上层 + 强制置顶，任何层级遮挡都盖不住它。 */
    private void hostAtRoot() {
        View map = sMap;
        ViewGroup root = findRoot();
        if (root == null) { note(getContext(), "找不到 root，地图无处安放"); return; }
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        int[] lx = new int[1], ty = new int[1];
        if (!screenRect(root, lx, ty)) return;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = lx[0];
        lp.topMargin = ty[0];
        lp.gravity = Gravity.TOP | Gravity.LEFT;

        if (map.getParent() != root) {
            ViewParent oldParent = map.getParent();
            if (oldParent instanceof ViewGroup) {
                try { ((ViewGroup) oldParent).removeView(map); } catch (Throwable t) { t.printStackTrace(); }
            }
            // 置顶必须在 surface 建起来之前设，挂上去以后才有一点用
            try {
                if (map instanceof SurfaceView) ((SurfaceView) map).setZOrderOnTop(true);
            } catch (Throwable t) { t.printStackTrace(); }
            try {
                root.addView(map, lp);   // 追加 = root 最后一个孩子 = 画在最上面
                sInCard = false;
                sResumed = false;        // 换了父容器就是新 surface，得重新 onResume 一次
                note(getContext(), "地图改挂 root 顶层并强制置顶，位置 " + lx[0] + "," + ty[0] + " 尺寸 " + w + "x" + h);
            } catch (Throwable t) {
                note(getContext(), "改挂 root 异常 " + trace(t));
                return;
            }
        } else {
            map.setLayoutParams(lp);
            try {
                if (map instanceof SurfaceView) ((SurfaceView) map).setZOrderOnTop(true);
            } catch (Throwable t) { t.printStackTrace(); }
        }
        map.setVisibility(View.VISIBLE);
        resumeMapOnce();
        placeDiag();
    }

    /** 自己的屏幕矩形 → 相对 root 的左上角（放诊断小字用）。 */
    private boolean screenRect(ViewGroup root, int[] lx, int[] ty) {
        int x = 0, y = 0;
        View v = this;
        while (v != root) {
            x += v.getLeft();
            y += v.getTop();
            ViewParent p = v.getParent();
            if (!(p instanceof View)) return false;
            v = (View) p;
        }
        lx[0] = Math.max(0, x - root.getPaddingLeft());
        ty[0] = Math.max(0, y - root.getPaddingTop());
        return true;
    }

    private void placeDiag() {
        try {
            ViewGroup root = findRoot();
            if (root == null) return;
            int[] lx = new int[1], ty = new int[1];
            if (!screenRect(root, lx, ty)) return;
            ensureDiagTv(root, lx[0], ty[0]);
        } catch (Throwable t) { t.printStackTrace(); }
    }

    // ---------------------------------------------------------------- 自救：Surface 一直建不起来就反复重挂

    private static boolean sHealArmed;
    private static int sHeals;

    // v15：合成方式开关。v14 的 map.txt 已经证明 surface=true、地图 692x466、shown=true、token=true，
    // 也就是"表面建起来了、瓦片也加载完了"，可屏幕上还是窗口内容（玻璃卡底）——那就不是表面没建，
    // 而是**窗口没在它上面打洞**（SurfaceView 默认在窗口下面，靠窗口透明区露出来）。
    // 所以这一版不再赌打洞：直接让表面待在窗口**上面**，并把它内缩，别盖住搜索框 / 缩放键 / 导航提示。
    //   1 = setZOrderMediaOverlay(true) + 内缩（默认）
    //   2 = setZOrderOnTop(true) + 满卡（兜底，最硬的一种）
    //   0 = 普通层 + 满卡（= v14 的行为，留着对照）
    // 屏幕左上角那几行诊断小字可以点，点一下换下一种，换完写进 map.txt。
    private static int sZMode = -1;
    private static boolean sZEscalated;

    private static void startHeal() {
        if (sHealArmed) return;
        sHealArmed = true;
        scheduleHeal(1500);
        // v16：v15 的 map.txt 已经把三种合成方式（媒体层/置顶/普通层）都试过了，正方形表面 692x466、
        // valid=true、shown=true，屏幕上依旧什么都没有 —— 那就不该再怀疑"被谁盖住"，
        // 而要先问一句最硬的问题：**那张 Surface 里到底有没有像素**。
        // 于是这一版不加新花招，只做取证 + 一次"重启渲染"：
        //   +2.6s  onPause→onResume（表面已 valid 之后再启一次 GL）
        //   +3.5s  相机微动一像素（强制重绘）
        //   +4.5s  用 AMap.getMapScreenShot 取一张图，采 9 个点写进 map.txt
        //   +7s    再重启渲染一次
        //   +9s    再取一张图
        // 有像素 = 纯合成问题，下一版直接把表面钉在最上层；没像素 = 渲染器没出帧，得换路子。
        try {
            Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(new Runnable() { @Override public void run() { kickRender("2.6s"); } }, 2600);
            h.postDelayed(new Runnable() { @Override public void run() { peek("4.5s"); } }, 4500);
            h.postDelayed(new Runnable() { @Override public void run() { kickRender("7s"); } }, 7000);
            h.postDelayed(new Runnable() { @Override public void run() { peek("9s"); } }, 9000);
        } catch (Throwable t) { t.printStackTrace(); }
    }

    /** 表面已经 valid 之后再 onPause→onResume，逼 GL 线程重新建上下文。 */
    private static void kickRender(String why) {
        if (sMap == null || sAmap == null) return;
        try {
            if (sTexture) {
                ((com.amap.api.maps.TextureMapView) sMap).onPause();
                ((com.amap.api.maps.TextureMapView) sMap).onResume();
            } else {
                ((com.amap.api.maps.MapView) sMap).onPause();
                ((com.amap.api.maps.MapView) sMap).onResume();
            }
            sResumed = true;
            diag(sCtx, "重启渲染（" + why + "）：onPause→onResume");
        } catch (Throwable t) {
            diag(sCtx, "重启渲染失败（" + why + "）：" + trace(t));
        }
    }

    /** 取一张地图截图，采 9 个点写进日志 —— 这就是"表面里到底有没有像素"的直接答案。 */
    private static void peek(final String why) {
        if (sAmap == null) { diag(sCtx, "像素自检跳过（" + why + "）：没有 AMap"); return; }
        try {
            final Class<?> lc = Class.forName("com.amap.api.maps.AMap$OnMapScreenShotListener");
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                    AmapMapView.class.getClassLoader(), new Class<?>[]{lc},
                    new java.lang.reflect.InvocationHandler() {
                        public Object invoke(Object p, java.lang.reflect.Method m, Object[] a) {
                            try {
                                if (m != null && "onMapScreenShot".equals(m.getName()) && a != null && a.length > 0
                                        && a[0] instanceof android.graphics.Bitmap) {
                                    int st = (a.length > 1 && a[1] instanceof Integer) ? ((Integer) a[1]).intValue() : -1;
                                    shot((android.graphics.Bitmap) a[0], st, why);
                                }
                            } catch (Throwable t) { t.printStackTrace(); }
                            return null;
                        }
                    });
            java.lang.reflect.Method gm = sAmap.getClass().getMethod("getMapScreenShot", lc);
            gm.invoke(sAmap, proxy);
            diag(sCtx, "像素自检已发起（" + why + "）");
        } catch (Throwable t) {
            diag(sCtx, "像素自检发起失败（" + why + "）：" + trace(t));
        }
    }

    private static void shot(android.graphics.Bitmap b, int st, String why) {
        if (b == null) { diag(sCtx, "截图为空（" + why + "）status=" + st); return; }
        try {
            int w = b.getWidth(), h = b.getHeight();
            int[] xs = { w / 6, w / 2, w * 5 / 6 };
            int[] ys = { h / 6, h / 2, h * 5 / 6 };
            StringBuilder sb = new StringBuilder();
            int distinct = 0, last = 0;
            for (int yi = 0; yi < ys.length; yi++) {
                for (int xi = 0; xi < xs.length; xi++) {
                    int c = b.getPixel(xs[xi], ys[yi]) & 0xFFFFFF;
                    if (yi == 0 && xi == 0) last = c; else if (c != last) distinct++;
                    sb.append(String.format("#%06X ", c));
                }
            }
            diag(sCtx, "截图 " + w + "x" + h + "（" + why + "）status=" + st
                    + " 颜色种数=" + distinct + " 9点：" + sb);
            try {
                File dir = sCtx == null ? null : sCtx.getExternalFilesDir(null);
                if (dir == null && sCtx != null) dir = sCtx.getFilesDir();
                if (dir != null) {
                    dir.mkdirs();
                    File f = new File(dir, "mapshot.png");
                    FileOutputStream fo = new FileOutputStream(f);
                    b.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, fo);
                    fo.close();
                    diag(sCtx, "截图已存 " + f.getName() + " " + f.length() + "B");
                }
            } catch (Throwable t) { diag(sCtx, "截图存盘失败 " + trace(t)); }
        } catch (Throwable t) {
            diag(sCtx, "采样异常 " + trace(t));
        }
    }

    /**
     * v15 的核心：把「表面站在窗口上面」的合成方式套上去。
     *   1 = setZOrderMediaOverlay(true) + 内缩（表面盖在窗口之上，但只在卡片里，不动系统 UI）
     *   2 = setZOrderOnTop(true) + 满卡（表面在最上层，最硬）
     *   0 = 普通层 + 满卡（v14 的行为，留作对照）
     */
    private static void applyZ(int mode, String why) {
        View map = sMap;
        if (map == null) return;
        sZMode = mode;
        try {
            if (map instanceof SurfaceView) {
                SurfaceView sv = (SurfaceView) map;
                sv.setZOrderMediaOverlay(mode == 1);
                sv.setZOrderOnTop(mode == 2);
            }
        } catch (Throwable t) { diag(sCtx, "设合成方式异常 " + trace(t)); }
        sForcedTop = mode == 1 || mode == 2;
        // 内缩：给搜索框（上）、缩放键（右）、导航提示（下）让出位置，否则表面会盖住它们
        try {
            AmapMapView o = sOwner;
            float dp = (o == null || o.getResources() == null) ? 1f : o.getResources().getDisplayMetrics().density;
            ViewGroup.LayoutParams p = map.getLayoutParams();
            FrameLayout.LayoutParams flp = (p instanceof FrameLayout.LayoutParams)
                    ? (FrameLayout.LayoutParams) p
                    : new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            flp.setMargins(0, mode == 1 ? (int) (54 * dp) : 0,
                    mode == 1 ? (int) (70 * dp) : 0, mode == 1 ? (int) (46 * dp) : 0);
            map.setLayoutParams(flp);
        } catch (Throwable t) { diag(sCtx, "设内缩异常 " + trace(t)); }
        diag(sCtx, "合成方式=" + mode + "（" + why + "）："
                + (mode == 1 ? "媒体层+内缩" : mode == 2 ? "置顶+满卡" : "普通层+满卡") + " " + stateOf());
        remount("换合成方式 " + mode);
        sLast = "合成 " + mode;
        refreshDiag();
    }

    private static void scheduleHeal(long delay) {
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { healOnce(); }
            }, delay);
        } catch (Throwable t) { t.printStackTrace(); }
    }

    private static boolean surfaceOk() {
        try {
            if (sMap instanceof SurfaceView) {
                SurfaceHolder h = ((SurfaceView) sMap).getHolder();
                return h != null && h.getSurface() != null && h.getSurface().isValid();
            }
            return sMap != null;
        } catch (Throwable t) { return false; }
    }

    /** 每轮自查：表面没建起来就换一种挂法重来（摘下来再挂回去会让窗口重新 surfaceCreated）。 */
    private static void healOnce() {
        if (sMap == null) { scheduleHeal(1500); return; }
        boolean ok = surfaceOk();
        diag(sCtx, "自检 " + sHeals + "：surface=" + ok + " " + stateOf());
        if (ok) return;
        sHeals++;
        if (sHeals == 1) {
            remount("第 1 次重挂：摘下再挂回原位");
            scheduleHeal(2000);
        } else if (sHeals == 2) {
            try { if (sMap instanceof SurfaceView) ((SurfaceView) sMap).setZOrderMediaOverlay(false); } catch (Throwable ignored) { }
            try { if (sMap instanceof SurfaceView) ((SurfaceView) sMap).setZOrderOnTop(false); } catch (Throwable ignored) { }
            remount("第 2 次重挂：显式普通层");
            scheduleHeal(2500);
        } else if (sHeals == 3) {
            try { if (sMap instanceof SurfaceView) ((SurfaceView) sMap).setZOrderOnTop(true); } catch (Throwable ignored) { }
            sForcedTop = true;
            remount("第 3 次重挂：强制置顶");
            scheduleHeal(3000);
        } else if (sHeals == 4) {
            sFallbackTop = true;
            AmapMapView o = sOwner;
            if (o != null) {
                try { o.hostAtRoot(); } catch (Throwable t) { diag(sCtx, "改挂 root 异常 " + trace(t)); }
            }
            scheduleHeal(3000);
        } else {
            diag(sCtx, "重挂 4 次后表面仍未建立");
        }
    }

    private static void remount(String why) {
        final View map = sMap;
        if (map == null) return;
        ViewParent p = map.getParent();
        if (!(p instanceof ViewGroup)) { diag(sCtx, why + "：地图没有父容器，跳过"); return; }
        ViewGroup g = (ViewGroup) p;
        int idx = g.indexOfChild(map);
        try { g.removeView(map); } catch (Throwable t) { t.printStackTrace(); }
        try {
            g.addView(map, Math.max(0, Math.min(idx, g.getChildCount())));
            sResumed = false;
            doResume(why);
            diag(sCtx, why + " 完成 index=" + idx);
            dumpTree(sOwner);
        } catch (Throwable t) {
            diag(sCtx, why + " 异常 " + trace(t));
        }
    }

    private static String stateOf() {
        try {
            View m = sMap;
            AmapMapView o = sOwner;
            return "地图 vis=" + m.getVisibility() + " " + m.getWidth() + "x" + m.getHeight()
                    + " 挂着=" + (m.getParent() != null) + " shown=" + m.isShown()
                    + " 窗口vis=" + m.getWindowVisibility() + " token=" + (m.getWindowToken() != null)
                    + " | 本体 shown=" + (o != null && o.isShown())
                    + " 窗口vis=" + (o == null ? -2 : o.getWindowVisibility())
                    + " 置顶=" + sForcedTop;
        } catch (Throwable t) { return "stateOf 异常"; }
    }

    /** 和 v1 一样：挂上去之后要 onResume 才开始出帧。现在挂上就立刻做一次，600ms 再补一次。 */
    private void resumeMapOnce() {
        if (sResumed) {
            refreshDiag();
            return;
        }
        sResumed = true;
        doResume("挂上后立刻");
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { doResume("600ms 再补一次"); }
        }, 600);
    }

    private static void doResume(String why) {
        try {
            if (sMap == null) return;
            if (sTexture) ((com.amap.api.maps.TextureMapView) sMap).onResume();
            else ((com.amap.api.maps.MapView) sMap).onResume();
            diag(sCtx, "地图 onResume（" + why + "）");
        } catch (Throwable t) {
            diag(sCtx, "onResume 异常 " + trace(t));
        }
    }

    private static void ensureDiagTv(ViewGroup root, int x, int y) {
        try {
            if (sDiagTv == null) {
                TextView tv = new TextView(root.getContext());
                tv.setTag(TAG_DIAG);
                tv.setTextSize(11f);
                tv.setTextColor(0xFFFFFFFF);
                tv.setBackgroundColor(0xCC000000);
                tv.setPadding(6, 4, 6, 4);
                // 点一下换一种合成方式（1→2→0→1），换完写进 map.txt，屏幕上也会跟着变
                tv.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int next = sZMode == 1 ? 2 : (sZMode == 2 ? 0 : 1);
                        applyZ(next, "手动点击切换");
                    }
                });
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
                + "\n合成：" + sZMode + (sZMode == 1 ? " 媒体层+内缩" : sZMode == 2 ? " 置顶+满卡" : sZMode == 0 ? " 普通层+满卡" : " 未设")
                + "（点这里换下一种）"
                + "\n方案：" + (sFallbackTop ? "root 顶层" : "地图卡内")
                + " · 挂载：" + (sMap != null && sMap.getParent() != null ? "是" : "否")
                + " · " + (sResumed ? "已开始" : "未开始")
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
            }, 600000);   // v15：这次实验版留 10 分钟，方便在车机上点它换合成方式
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
