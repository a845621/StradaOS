package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * StradaOS 首页地图 —— v17「瓦片直绘」。
 *
 * v1～v16 全部卡在同一件事上：高德 SDK 的 MapView（Surface / Texture 都试过）在这台
 * Android 4.4 车机上，控件在、表面 valid、onMapLoaded 也回来了，屏幕上就是没有像素。
 * v15 把三种合成方式（媒体层 / 置顶 / 普通层）全试了一遍仍然没图 —— 说明问题不是"被谁盖住"，
 * 而是 SDK 自己的 GL 渲染器在这台机器的 GPU 上没出帧。这条路继续打补丁已经不划算了。
 *
 * 所以 v17 彻底不用 SDK 画图：
 *   1. 本类就是一个普通 View，在 onDraw 里用 Canvas 画瓦片 —— 和其他卡片一样的画法，
 *      画得出来屏幕上就有，不会再出现"日志说好、屏幕没图"。
 *   2. 瓦片用高德公开的栅格瓦片服务（wprdN / webstN.is.autonavi.com，style=7 中文底图），
 *      按 GCJ-02 + Web 墨卡托自己算 x/y/z，256x256 平铺。
 *   3. 内存缓存 80 张 + 磁盘缓存（cacheDir/amaptiles），3 线程并发拉，到一张 invalidate 一次。
 *   4. 车标、导航路线（Nav.Route.pts 直接画到 Canvas）、选点图钉、夜间压暗，全自己画。
 *   5. 拉不到瓦片时屏幕上直接写中文原因，并写 map.txt：到位/失败张数、首个错误。任何一环坏掉，
 *      屏幕上都有一句看得懂的话，而不是一张不明所以的玻璃卡片。
 */
public class AmapMapView extends LiveMapView {

    /** CI 补丁里 root.removeAllViews 的替代循环靠这两个 tag 认人，别删。 */
    static final String TAG_MAP = "strada-amap";
    static final String TAG_DIAG = "strada-amap-diag";

    private static final int TILE = 256;
    private static final int MIN_Z = 4, MAX_Z = 18;

    /** 高德公开栅格瓦片：第 1 个 %d 是节点号（1..4），后面依次 x、y、z。 */
    private static final String[] HOSTS = {
            "http://wprd0%d.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=7&x=%d&y=%d&z=%d",
            "http://webst0%d.is.autonavi.com/appmaptile?style=7&x=%d&y=%d&z=%d",
            "http://wprd0%d.is.autonavi.com/appmaptile?x=%d&y=%d&z=%d&lang=zh_cn&size=1&scl=1&style=7"
    };

    // ---------------------------------------------------------------- 瓦片缓存（进程级）
    private static final Map<String, Bitmap> sTiles =
            new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 80;
                }
            };
    private static final Set<String> sLoading = new HashSet<String>();
    private static final Set<String> sFailed = new HashSet<String>();
    private static ExecutorService sPool;
    private static Handler sMain;
    private static WeakReference<AmapMapView> sView;
    private static int sTileOk, sTileFail;
    private static String sLastErr;
    private static File sTileDir;

    private static File diagFile;
    private static long t0;

    // ---------------------------------------------------------------- 视图状态
    private double cLat = Double.NaN, cLon = Double.NaN;   // 中心（GCJ-02）
    private double carLat = Double.NaN, carLon = Double.NaN; // 车位置（GCJ-02）
    private int zoom = 16;
    private boolean fix;
    private boolean exploring;
    private boolean night;
    private float bearing = Float.NaN;

    private double pinLa = Double.NaN, pinLo = Double.NaN;
    private float pressXv, pressYv;
    private double pressLa = Double.NaN, pressLo = Double.NaN;

    private float downX, downY, lastX, lastY;
    private boolean dragging, longFired;

    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint tileEmptyPaint = new Paint();
    private final Paint bgPaint = new Paint();
    private final Paint nightPaint = new Paint();
    private final Paint roadOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint roadInner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint altPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint carPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint creditPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path routePath = new Path();
    private final Path altPath = new Path();
    private final Path carPath = new Path();

    public AmapMapView(Context c, float scale, float radiusPx) {
        super(c, scale, radiusPx);
        setTag(TAG_MAP);
        setWillNotDraw(false);

        bgPaint.setColor(0xFF12161C);
        tileEmptyPaint.setColor(0xFF171D24);
        nightPaint.setColor(0x66000000);
        roadOuter.setStyle(Paint.Style.STROKE);
        roadOuter.setStrokeCap(Paint.Cap.ROUND);
        roadOuter.setStrokeJoin(Paint.Join.ROUND);
        roadOuter.setColor(0xFF1B1F26);
        roadInner.setStyle(Paint.Style.STROKE);
        roadInner.setStrokeCap(Paint.Cap.ROUND);
        roadInner.setStrokeJoin(Paint.Join.ROUND);
        roadInner.setColor(0xFFFE3211);
        altPaint.setStyle(Paint.Style.STROKE);
        altPaint.setStrokeCap(Paint.Cap.ROUND);
        altPaint.setColor(0xB32F7DFF);
        pinPaint.setColor(0xFFE5404F);
        textPaint.setColor(0xFFEDEFF3);
        textPaint.setTextSize(dp(13));
        creditPaint.setColor(0x99FFFFFF);
        creditPaint.setTextSize(dp(9));

        try {
            File d = c.getCacheDir();
            if (d != null) { sTileDir = new File(d, "amaptiles"); sTileDir.mkdirs(); }
        } catch (Throwable ignored) { }

        diag(c, "v17 瓦片直绘：视图创建（不再使用高德 SDK 渲染）");
        sView = new WeakReference<AmapMapView>(this);
        if (sMain == null) sMain = new Handler(Looper.getMainLooper());
    }

    private float dp(float v) {
        try {
            if (getResources() == null) return v;
            return v * getResources().getDisplayMetrics().density;
        } catch (Throwable t) { return v; }
    }

    // ---------------------------------------------------------------- 日志

    static void diag(Context c, String s) {
        try {
            if (c == null) return;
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
                w.println("engine=v17-tiles");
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
        String s = sw.toString();
        int i = s.indexOf('\n');
        return i > 0 ? s.substring(0, i) : s;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        sView = new WeakReference<AmapMapView>(this);
        diag(getContext(), "视图挂上窗口 " + getWidth() + "x" + getHeight());
        hideDecoSiblings();
        if (sMain == null) sMain = new Handler(Looper.getMainLooper());
        sMain.postDelayed(new Runnable() {
            @Override public void run() { hideDecoSiblings(); invalidate(); }
        }, 600);
        sMain.postDelayed(new Runnable() {
            @Override public void run() { hideDecoSiblings(); invalidate(); }
        }, 1800);
        invalidate();
    }

    /**
     * 主题卡片里还有一块装饰用的假地图（com.stradaos.launcher.MapView，onDraw 里画不透明底 + 假路）。
     * 它和我们同父、且排在后面会盖住瓦片，所以直接把它藏了。只认类名，不碰别的兄弟。
     */
    private void hideDecoSiblings() {
        try {
            android.view.ViewParent p = getParent();
            if (!(p instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup vg = (android.view.ViewGroup) p;
            int hidden = 0;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch == null || ch == this) continue;
                if ("com.stradaos.launcher.MapView".equals(ch.getClass().getName())) {
                    if (ch.getVisibility() != View.INVISIBLE) {
                        ch.setVisibility(View.INVISIBLE);
                        hidden++;
                    }
                }
            }
            if (hidden > 0) diag(getContext(), "隐藏装饰假地图 " + hidden + " 块");
        } catch (Throwable t) {
            diag(getContext(), "隐藏假地图失败 " + trace(t));
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        diag(getContext(), "视图离开窗口（界面重建）");
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == View.VISIBLE) invalidate();
    }

    // ---------------------------------------------------------------- GPS

    @Override
    public void setPosition(double la, double lo, float br, float speedKmh) {
        if (Double.isNaN(la) || Double.isNaN(lo)) return;
        boolean first = !fix;
        fix = true;
        bearing = br;
        night = nightNow();
        try {
            double[] g = Gcj02.wgs2gcj(la, lo);
            carLat = g[0];
            carLon = g[1];
            if (first) {
                diag(getContext(), String.format(Locale.US, "首帧定位 %.6f,%.6f", g[0], g[1]));
                if (Double.isNaN(cLat)) { cLat = g[0]; cLon = g[1]; }
            }
            if (!exploring) { cLat = g[0]; cLon = g[1]; }
        } catch (Throwable t) {
            carLat = la; carLon = lo;
            if (!exploring) { cLat = la; cLon = lo; }
        }
        invalidate();
    }

    @Override
    public boolean hasFix() { return fix; }

    @Override
    public boolean usingFile() { return false; }

    @Override
    public boolean offline() { return false; }

    @Override
    public String diag() {
        return "瓦片地图 z" + zoom + " · " + (fix ? "GPS 已定位" : "等待 GPS")
                + " · 到位" + sTileOk + " 失败" + sTileFail;
    }

    /** CI 补丁（v6 那段）会调它：现在没有外部地图控件要摘，留个空实现兼容旧补丁。 */
    public void detachMapNow() { }

    // ---------------------------------------------------------------- 缩放 / 跟随

    @Override
    void zoomBy(int d) { setZoom(zoom + d); }

    @Override
    void setZoom(int z) {
        int nz = Math.max(MIN_Z, Math.min(MAX_Z, z));
        if (nz != zoom) {
            zoom = nz;
            diag(getContext(), "缩放 → z" + zoom);
        }
        invalidate();
    }

    @Override
    void autoZoom() { exploring = false; setZoom(17); }

    @Override
    void refreshAutoZoom() { /* 直绘版不做速度自适应缩放 */ }

    @Override
    public void cycleZoom() { setZoom(zoom >= 17 ? 14 : zoom + 1); }

    @Override
    boolean isExploring() { return exploring; }

    @Override
    void explore() { exploring = true; }

    @Override
    void follow() {
        exploring = false;
        if (fix) { cLat = carLat; cLon = carLon; }
        invalidate();
    }

    @Override
    void setPin(double lat, double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) {
            pinLa = pinLo = Double.NaN;
        } else {
            double[] g = Gcj02.wgs2gcj(lat, lon);
            pinLa = g[0];
            pinLo = g[1];
        }
        invalidate();
    }

    @Override
    float pressX() { return pressXv; }

    @Override
    float pressY() { return pressYv; }

    double[] pressedLatLon() {
        if (Double.isNaN(pressLa) || Double.isNaN(pressLo)) return null;
        return Gcj02.gcj2wgs(pressLa, pressLo);
    }

    // ---------------------------------------------------------------- 手感：拖动 / 长按

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                pressXv = e.getX();
                pressYv = e.getY();
                dragging = false;
                longFired = false;
                cancelLong();
                if (sMain != null) sMain.postDelayed(longPress, 650);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - lastX, dy = e.getY() - lastY;
                if (!dragging && Math.abs(e.getX() - downX) + Math.abs(e.getY() - downY) > dp(10)) {
                    dragging = true;
                    cancelLong();
                }
                if (dragging) {
                    exploring = true;
                    panBy(dx, dy);
                }
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                cancelLong();
                if (!dragging && !longFired) retryIfNothing();
                dragging = false;
                return true;
        }
        return true;
    }

    private final Runnable longPress = new Runnable() {
        @Override public void run() {
            if (dragging) return;
            longFired = true;
            updatePressLatLon();
            performLongClick();
        }
    };

    private void cancelLong() {
        if (sMain != null) sMain.removeCallbacks(longPress);
    }

    private void updatePressLatLon() {
        if (Double.isNaN(cLat)) return;
        double[] g = screenToGcj(pressXv, pressYv);
        pressLa = g[0];
        pressLo = g[1];
    }

    private void retryIfNothing() {
        boolean empty;
        synchronized (sTiles) { empty = sTiles.isEmpty(); }
        if (empty && sTileFail > 0) {
            synchronized (sFailed) { sFailed.clear(); }
            sTileFail = 0;
            diag(getContext(), "手动重试：清空失败缓存，重新拉瓦片");
            invalidate();
        }
    }

    /** dx,dy = 手指拖动位移（屏幕像素）；内容跟着手指走，中心反向移动。 */
    private void panBy(float dx, float dy) {
        if (Double.isNaN(cLat) || Double.isNaN(cLon)) return;
        double n = TILE * Math.pow(2, zoom);
        double[] c = worldPx(cLat, cLon, n);
        double wx = c[0] - dx;
        double wy = c[1] - dy;
        cLon = wx / n * 360.0 - 180.0;
        double t = Math.PI - 2 * Math.PI * wy / n;
        cLat = Math.toDegrees(Math.atan(0.5 * (Math.exp(t) - Math.exp(-t))));
        invalidate();
    }

    private double[] screenToGcj(float sx, float sy) {
        int w = getWidth(), h = getHeight();
        double n = TILE * Math.pow(2, zoom);
        double[] c = worldPx(cLat, cLon, n);
        double wx = c[0] + (sx - w / 2.0);
        double wy = c[1] + (sy - h / 2.0);
        double lon = wx / n * 360.0 - 180.0;
        double t = Math.PI - 2 * Math.PI * wy / n;
        double lat = Math.toDegrees(Math.atan(0.5 * (Math.exp(t) - Math.exp(-t))));
        return new double[]{lat, lon};
    }

    // ---------------------------------------------------------------- 绘制

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        cv.drawRect(0, 0, w, h, bgPaint);

        if (Double.isNaN(cLat) || Double.isNaN(cLon)) {
            drawCenterText(cv, "等待 GPS 定位…");
            return;
        }

        int z = zoom;
        double n = TILE * Math.pow(2, z);
        double[] c = worldPx(cLat, cLon, n);
        double left = c[0] - w / 2.0, top = c[1] - h / 2.0;

        int tx0 = (int) Math.floor(left / TILE), tx1 = (int) Math.floor((left + w) / TILE);
        int ty0 = (int) Math.floor(top / TILE), ty1 = (int) Math.floor((top + h) / TILE);
        int max = (1 << z) - 1;

        boolean any = false;
        for (int ty = ty0; ty <= ty1; ty++) {
            if (ty < 0 || ty > max) continue;
            for (int tx = tx0; tx <= tx1; tx++) {
                int x = ((tx % (max + 1)) + max + 1) % (max + 1);
                float dx = (float) (tx * TILE - left);
                float dy = (float) (ty * TILE - top);
                Bitmap b = tileAt(x, ty, z);
                if (b != null) {
                    cv.drawBitmap(b, dx, dy, tilePaint);
                    any = true;
                } else {
                    cv.drawRect(dx, dy, dx + TILE, dy + TILE, tileEmptyPaint);
                }
            }
        }

        drawRoute(cv, n, left, top);
        if (night) cv.drawRect(0, 0, w, h, nightPaint);
        drawPin(cv, n, left, top);
        drawCar(cv, w, h);
        cv.drawText("© 高德地图", dp(6), h - dp(5), creditPaint);

        if (!any) {
            drawCenterText(cv, sTileFail > 0 ? "地图瓦片没拉下来（点一下重试）" : "正在加载地图…");
        }
    }

    private void drawCenterText(Canvas cv, String s) {
        textPaint.setTextAlign(Paint.Align.CENTER);
        cv.drawText(s, getWidth() / 2f, getHeight() / 2f, textPaint);
        textPaint.setTextAlign(Paint.Align.LEFT);
    }

    private void drawCar(Canvas cv, int w, int h) {
        float cx = w / 2f, cy = h / 2f;
        if (exploring && fix && !Double.isNaN(carLat)) {
            double n = TILE * Math.pow(2, zoom);
            double[] cc = worldPx(cLat, cLon, n);
            double[] pc = worldPx(carLat, carLon, n);
            cx = (float) (w / 2.0 + (pc[0] - cc[0]));
            cy = (float) (h / 2.0 + (pc[1] - cc[1]));
        }
        if (cx < -40 || cy < -40 || cx > w + 40 || cy > h + 40) return;

        float r = dp(9);
        carPath.reset();
        carPath.moveTo(0, -r);
        carPath.lineTo(r * 0.72f, r * 0.78f);
        carPath.lineTo(0, r * 0.38f);
        carPath.lineTo(-r * 0.72f, r * 0.78f);
        carPath.close();

        cv.save();
        cv.translate(cx, cy);
        if (!Float.isNaN(bearing)) cv.rotate(bearing);
        carPaint.setStyle(Paint.Style.FILL);
        carPaint.setColor(0xFF1E88E5);
        cv.drawPath(carPath, carPaint);
        carPaint.setStyle(Paint.Style.STROKE);
        carPaint.setStrokeWidth(dp(1.4f));
        carPaint.setColor(0xFFFFFFFF);
        cv.drawPath(carPath, carPaint);
        cv.restore();
    }

    private void drawPin(Canvas cv, double n, double left, double top) {
        if (Double.isNaN(pinLa)) return;
        double[] p = worldPx(pinLa, pinLo, n);
        float x = (float) (p[0] - left), y = (float) (p[1] - top);
        if (x < -30 || y < -30 || x > getWidth() + 30 || y > getHeight() + 30) return;
        Path t = new Path();
        t.moveTo(x, y);
        t.lineTo(x - dp(5), y - dp(13));
        t.lineTo(x + dp(5), y - dp(13));
        t.close();
        cv.drawPath(t, pinPaint);
        cv.drawCircle(x, y - dp(15), dp(7), pinPaint);
    }

    private void drawRoute(Canvas cv, double n, double left, double top) {
        float dens = dp(1);
        roadOuter.setStrokeWidth(Math.max(7f, 12f * dens));
        roadInner.setStrokeWidth(Math.max(4f, 6.5f * dens));
        altPaint.setStrokeWidth(Math.max(3f, 5f * dens));

        List<Nav.Route> alts = Nav.altRoutes;
        if (alts != null && alts.size() > 0) {
            altPath.reset();
            boolean altAny = false;
            for (int i = 0; i < alts.size(); i++) {
                Nav.Route a = alts.get(i);
                if (a != null && a != Nav.active) altAny |= appendRoute(altPath, a, n, left, top);
            }
            if (altAny) cv.drawPath(altPath, altPaint);
        }

        routePath.reset();
        if (appendRoute(routePath, Nav.active, n, left, top)) {
            cv.drawPath(routePath, roadOuter);
            cv.drawPath(routePath, roadInner);
        }
    }

    private boolean appendRoute(Path path, Nav.Route r, double n, double left, double top) {
        if (r == null || r.pts == null || r.pts.length < 4) return false;
        int count = r.pts.length / 2;
        int step = count > 2500 ? (count / 2500 + 1) : 1;
        boolean started = false;
        for (int i = 0; i < count; i += step) {
            double[] g = Gcj02.wgs2gcj(r.pts[i * 2], r.pts[i * 2 + 1]);
            double[] p = worldPx(g[0], g[1], n);
            float x = (float) (p[0] - left), y = (float) (p[1] - top);
            if (!started) { path.moveTo(x, y); started = true; } else path.lineTo(x, y);
        }
        return started;
    }

    private static double[] worldPx(double lat, double lon, double n) {
        double sinLat = Math.sin(Math.toRadians(lat));
        sinLat = Math.max(-0.9999, Math.min(0.9999, sinLat));
        double x = (lon + 180.0) / 360.0 * n;
        double y = (0.5 - Math.log((1 + sinLat) / (1 - sinLat)) / (4 * Math.PI)) * n;
        return new double[]{x, y};
    }

    // ---------------------------------------------------------------- 瓦片

    private Bitmap tileAt(int x, int y, int z) {
        String key = z + "/" + x + "/" + y;
        synchronized (sTiles) {
            Bitmap b = sTiles.get(key);
            if (b != null) return b;
        }
        File f = tileFile(z, x, y);
        if (f != null && f.exists() && f.length() > 0) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) {
                synchronized (sTiles) { sTiles.put(key, b); }
                return b;
            }
        }
        request(key, x, y, z);
        return null;
    }

    private static void request(final String key, final int x, final int y, final int z) {
        synchronized (sLoading) {
            if (sLoading.contains(key)) return;
        }
        synchronized (sTiles) {
            if (sTiles.containsKey(key)) return;
        }
        synchronized (sFailed) {
            if (sFailed.contains(key)) return;
        }
        synchronized (sLoading) { sLoading.add(key); }

        pool().execute(new Runnable() {
            @Override public void run() {
                Bitmap b = null;
                String err = null;
                for (int h = 0; h < HOSTS.length && b == null; h++) {
                    String url = String.format(Locale.US, HOSTS[h], (Math.abs(x + y) % 4) + 1, x, y, z);
                    b = fetch(url);
                    if (b == null) err = "host" + h;
                }
                synchronized (sLoading) { sLoading.remove(key); }
                if (b != null) {
                    synchronized (sTiles) { sTiles.put(key, b); }
                    saveTile(z, x, y, b);
                    sTileOk++;
                    if (sTileOk == 1) {
                        Context ctx = ctx();
                        if (ctx != null) diag(ctx, "首张瓦片到位 z" + z + " " + x + "/" + y);
                    }
                } else {
                    sTileFail++;
                    sLastErr = err;
                    synchronized (sFailed) { sFailed.add(key); }
                    if (sTileFail == 1 || sTileFail % 20 == 0) {
                        Context ctx = ctx();
                        if (ctx != null) {
                            diag(ctx, "瓦片失败 " + sTileFail + " 张（" + err + "）z" + z + " " + x + "/" + y);
                        }
                    }
                }
                if (sMain != null) {
                    sMain.post(new Runnable() {
                        @Override public void run() {
                            AmapMapView v = sView == null ? null : sView.get();
                            if (v != null) v.invalidate();
                        }
                    });
                }
            }
        });
    }

    private static Context ctx() {
        AmapMapView v = sView == null ? null : sView.get();
        return v == null ? null : v.getContext();
    }

    private static Bitmap fetch(String urlStr) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            URL u = new URL(urlStr);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(9000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2) StradaOS/1.0");
            c.setRequestProperty("Accept", "image/*");
            if (c.getResponseCode() != 200) return null;
            in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            byte[] data = bo.toByteArray();
            if (data.length < 200) return null;
            return BitmapFactory.decodeByteArray(data, 0, data.length);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static File tileFile(int z, int x, int y) {
        if (sTileDir == null) return null;
        File d = new File(sTileDir, String.valueOf(z));
        if (!d.exists()) d.mkdirs();
        return new File(d, x + "_" + y + ".img");
    }

    private static void saveTile(int z, int x, int y, Bitmap b) {
        File f = tileFile(z, x, y);
        if (f == null) return;
        FileOutputStream fo = null;
        try {
            fo = new FileOutputStream(f);
            b.compress(Bitmap.CompressFormat.PNG, 85, fo);
        } catch (Throwable ignored) {
        } finally {
            try { if (fo != null) fo.close(); } catch (Throwable ignored) { }
        }
    }

    private static synchronized ExecutorService pool() {
        if (sPool == null) sPool = Executors.newFixedThreadPool(3);
        return sPool;
    }

    private boolean nightNow() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return h >= 19 || h < 7;
    }

    public String tileStat() {
        return "瓦片 到位" + sTileOk + " 失败" + sTileFail + " 缓存" + sTiles.size()
                + (sLastErr == null ? "" : " 最后错误=" + sLastErr);
    }
}
