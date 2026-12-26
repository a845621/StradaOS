package com.stradaos.launcher;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

/**
 * StradaOS 内置「本地音乐」播放器（车机 Android 4.4 / API 17 可跑）。
 *
 * 为什么加这个：原版首页播放器卡片只会「打开别的音乐 App」，车机上没装音乐 App 时
 * 就永远是「当前没有播放」。这个界面自己做三件事：
 *   1. 扫歌：先查系统 MediaStore（媒体库索引过的），再直接扫存储目录
 *      （/storage、/mnt、/udisk 等，U 盘挂在哪都能扫到），按路径去重；
 *   2. 播放：MediaPlayer 直接放本地文件，静态持有，所以退回首页后歌不停；
 *   3. 操作：列表点歌、上一首 / 播放暂停 / 下一首、拖动进度条。
 *
 * 入口：Main.openMusicApp() 里被 CI 补丁插了一行，没配置过外部音乐 App 时优先打开这里。
 * 找不到歌时不抛异常，界面上直接写明扫过哪些目录。
 */
public class LocalMusicActivity extends Activity {

    // ---------------------------------------------------------------- 静态播放状态
    // 故意用 static：退回首页（Activity finish）后进度不丢，歌继续放。

    static MediaPlayer sPlayer;
    static List<Track> sTracks = new ArrayList<Track>();
    static int sIndex = -1;
    static boolean sScanning;

    // ---------------------------------------------------------------- 首页播放器卡片同步
    // 首页卡片（Main）里的歌名来自 NowPlaying：它一直在听各音乐 App 发的
    // "com.android.music.metachanged" 广播（track / artist / playing / position / duration）。
    // 我们自己的播放器也照这个格式发一份，于是换任何主题，卡片上都会自动变成正在放的歌名。
    // 广播用的是 App 自己的进程上下文，Activity 关掉也照发（2 秒一次心跳）。

    static Context sApp;
    static final String META_ACTION = "com.android.music.metachanged";

    // 歌词上首页卡片：v15 起，歌词开着的时候把「当前这一句」当作 artist 发出去，
    // 首页那张播放卡片的副行就直接显示歌词（关掉就恢复显示歌手）。静态，退回首页也还生效。
    static boolean sLrcOn;
    static String sCurLine;

    static final Handler sH = new Handler(Looper.getMainLooper());
    static final Runnable sBeat = new Runnable() {
        @Override public void run() {
            try { publishMeta(); } catch (Throwable ignored) { }
            sH.postDelayed(this, 2000);
        }
    };

    static void startBeat() {
        sH.removeCallbacks(sBeat);
        sH.post(sBeat);
    }

    static void stopBeat() {
        sH.removeCallbacks(sBeat);
    }

    /** 把当前播放状态发出去，首页卡片据此显示歌名 / 播放图标。 */
    static void publishMeta() {
        Context ctx = sApp;
        if (ctx == null) return;
        Track t = (sIndex >= 0 && sIndex < sTracks.size()) ? sTracks.get(sIndex) : null;
        if (t == null) return;
        boolean playing = false;
        int pos = 0, dur = 0;
        try {
            if (sPlayer != null) {
                playing = sPlayer.isPlaying();
                pos = sPlayer.getCurrentPosition();
                dur = sPlayer.getDuration();
            }
        } catch (Throwable ignored) { }
        try {
            Intent i = new Intent(META_ACTION);
            i.putExtra("track", t.title == null ? nameOf(t.path) : t.title);
            String ar = t.artist == null ? "" : t.artist;
            // 歌词开着且有当前句 → 副行显示歌词；没有当前句就退回歌手，不会出现空行
            if (sLrcOn && sCurLine != null && sCurLine.length() > 0) ar = sCurLine;
            i.putExtra("artist", ar);
            i.putExtra("playing", playing);
            if (pos > 0) i.putExtra("position", pos);
            if (dur > 0) i.putExtra("duration", dur);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) { }
    }

    /** 车机方向盘 / 首页卡片上的播放键（MEDIA_BUTTON）→ 交给本播放器。 */
    static void cmdPlayPause() {
        if (sPlayer != null) {
            try {
                if (sPlayer.isPlaying()) sPlayer.pause(); else sPlayer.start();
            } catch (Throwable ignored) { }
            publishMeta();
            return;
        }
        if (sTracks.isEmpty()) return;
        int i = (sIndex >= 0 && sIndex < sTracks.size()) ? sIndex : 0;
        startTrack(i);
    }

    static void cmdStep(int d) {
        if (sTracks.isEmpty()) return;
        int n = sTracks.size();
        int i = sIndex < 0 ? 0 : ((sIndex + d) % n + n) % n;
        startTrack(i);
    }

    /** 不依赖 Activity 的播放（首页卡片 / 按键触发时用）。 */
    static void startTrack(int i) {
        if (sApp == null || i < 0 || i >= sTracks.size()) return;
        Track t = sTracks.get(i);
        try {
            if (sPlayer != null) {
                try { sPlayer.stop(); } catch (Throwable ignored) { }
                try { sPlayer.release(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        sPlayer = null;
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(t.path);
            mp.prepare();
            mp.start();
            sPlayer = mp;
            sIndex = i;
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) { cmdStep(1); }
            });
            publishMeta();
            startBeat();
        } catch (Throwable e) {
            stopBeat();
        }
    }

    /** 让方向盘 / 蓝牙键的 MEDIA_BUTTON 发给本播放器（4.4 上必须用清单里注册的广播组件）。 */
    static void grabMediaKeys() {
        try {
            AudioManager am = (AudioManager) sApp.getSystemService(Context.AUDIO_SERVICE);
            am.registerMediaButtonEventReceiver(new ComponentName(sApp, MediaBtn.class));
        } catch (Throwable ignored) { }
    }

    static class Track {
        String path;
        String title;
        String artist;
        long ms;

        Track(String path, String title, String artist, long ms) {
            this.path = path;
            this.title = title;
            this.artist = artist;
            this.ms = ms;
        }
    }

    private static final String[] EXT = {
            ".mp3", ".flac", ".wav", ".m4a", ".aac", ".ogg", ".wma", ".ape", ".mp2", ".mpga"
    };
    private static final String[] ROOTS = {
            "/storage", "/mnt", "/udisk", "/usb", "/sdcard", "/mnt/udisk", "/mnt/usb", "/storage/udisk"
    };

    private final Handler ui = new Handler();
    private final List<Track> shown = new ArrayList<Track>();

    private ListView list;
    private TextView empty, nowTitle, nowSub, timeNow, timeAll;
    private SeekBar bar;
    private TextView btnPlay;
    private RowAdapter adapter;
    private boolean dragging;

    // ---------------------------------------------------------------- 在线歌词
    // 播放器里点右上角「歌词」开 / 关；开着的时候自动去网上按「歌手 歌名」找 LRC，
    // 找到后跟着播放进度高亮并自动滚到当前这句。歌词会缓存到 cacheDir，同一首不重复请求。

    static class LrcLine {
        long t;
        String s;
        LrcLine(long t, String s) { this.t = t; this.s = s; }
    }

    private FrameLayout lrcPanel;
    private ScrollView lrcScroll;
    private LinearLayout lrcBox;
    private TextView lrcHint, lrcBtn;
    private boolean lrcOn;
    private final List<LrcLine> lrcLines = new ArrayList<LrcLine>();
    private int lrcCur = -1;
    private String lrcKey = "";      // 当前歌词对应的「歌手 歌名」
    private int lrcSeq = 0;          // 异步序号，防止上一首的结果盖住这一首
    private int lastTrack = -1;      // 上一次看到的曲目下标（首页卡片切歌时也能跟上）
    private SharedPreferences prefs;

    // ---------------------------------------------------------------- 界面

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sApp = getApplicationContext() == null ? this : getApplicationContext();
        prefs = getSharedPreferences("local_music", MODE_PRIVATE);
        lrcOn = prefs.getBoolean("lrc_on", false);
        sLrcOn = lrcOn;      // 歌词开关跟着一起复位，首页卡片才知道要不要显示歌词
        startBeat();
        grabMediaKeys();
        float d = getResources().getDisplayMetrics().density;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0F1216);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(0xFF161A20);
        top.setPadding((int) (10 * d), 0, (int) (10 * d), 0);
        col.addView(top, new LinearLayout.LayoutParams(-1, (int) (52 * d)));

        TextView back = text("‹", 26, 0xFFFFFFFF);
        back.setPadding((int) (6 * d), 0, (int) (14 * d), 0);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        top.addView(back, new LinearLayout.LayoutParams(-2, -1));

        TextView title = text("本地音乐", 18, 0xFFFFFFFF);
        top.addView(title, new LinearLayout.LayoutParams(0, -1, 1f));

        TextView rescan = text("刷新", 14, 0xFF9AA4B2);
        rescan.setPadding((int) (10 * d), 0, (int) (10 * d), 0);
        rescan.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startScan(true); }
        });
        top.addView(rescan);

        lrcBtn = text("歌词", 14, 0xFF9AA4B2);
        lrcBtn.setPadding((int) (10 * d), 0, (int) (10 * d), 0);
        lrcBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLrc(!lrcOn); }
        });
        top.addView(lrcBtn);

        TextView other = text("其他音乐App", 14, 0xFFFF6A3D);
        other.setPadding((int) (10 * d), 0, 0, 0);
        other.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openOtherMusicApp(); }
        });
        top.addView(other);

        // 列表
        FrameLayout listWrap = new FrameLayout(this);
        col.addView(listWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

        list = new ListView(this);
        list.setDivider(null);
        list.setCacheColorHint(0);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> p, View v, int i, long id) {
                if (i >= 0 && i < shown.size()) play(i);
            }
        });
        listWrap.addView(list, new FrameLayout.LayoutParams(-1, -1));

        empty = text("正在扫描音乐…", 15, 0xFF8A93A0);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding((int) (30 * d), (int) (30 * d), (int) (30 * d), (int) (30 * d));
        listWrap.addView(empty, new FrameLayout.LayoutParams(-1, -1));

        // 歌词面板：盖在列表上，点顶栏「歌词」开关
        lrcPanel = new FrameLayout(this);
        lrcPanel.setBackgroundColor(0xF00F1216);
        LinearLayout pc = new LinearLayout(this);
        pc.setOrientation(LinearLayout.VERTICAL);
        lrcPanel.addView(pc, new FrameLayout.LayoutParams(-1, -1));
        lrcHint = text("", 13, 0xFF8A93A0);
        lrcHint.setPadding((int) (18 * d), (int) (10 * d), (int) (18 * d), (int) (2 * d));
        pc.addView(lrcHint, new LinearLayout.LayoutParams(-1, -2));
        lrcScroll = new ScrollView(this);
        pc.addView(lrcScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        lrcBox = new LinearLayout(this);
        lrcBox.setOrientation(LinearLayout.VERTICAL);
        lrcBox.setPadding(0, (int) (8 * d), 0, (int) (40 * d));
        lrcScroll.addView(lrcBox, new FrameLayout.LayoutParams(-1, -2));
        lrcPanel.setVisibility(View.GONE);
        listWrap.addView(lrcPanel, new FrameLayout.LayoutParams(-1, -1));

        // 底部播放条
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xFF161A20);
        bottom.setPadding((int) (12 * d), (int) (8 * d), (int) (12 * d), (int) (8 * d));
        col.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        nowTitle = text("没有在播放", 15, 0xFFFFFFFF);
        nowTitle.setSingleLine(true);
        bottom.addView(nowTitle);

        nowSub = text("", 12, 0xFF8A93A0);
        nowSub.setSingleLine(true);
        bottom.addView(nowSub);

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        bottom.addView(line, new LinearLayout.LayoutParams(-1, -2));

        timeNow = text("0:00", 11, 0xFF8A93A0);
        line.addView(timeNow, new LinearLayout.LayoutParams(-2, -2));

        bar = new SeekBar(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1f);
        blp.setMargins((int) (8 * d), 0, (int) (8 * d), 0);
        line.addView(bar, blp);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && sPlayer != null) {
                    try { sPlayer.seekTo(p); } catch (Throwable ignored) { }
                    timeNow.setText(fmt(p));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) { dragging = false; }
        });

        timeAll = text("0:00", 11, 0xFF8A93A0);
        line.addView(timeAll, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setGravity(Gravity.CENTER);
        bottom.addView(keys, new LinearLayout.LayoutParams(-1, -2));

        TextView prev = text("上一首", 16, 0xFFFFFFFF);
        TextView next = text("下一首", 16, 0xFFFFFFFF);
        btnPlay = text("播放", 20, 0xFFFF6A3D);
        prev.setPadding((int) (24 * d), (int) (10 * d), (int) (24 * d), (int) (10 * d));
        next.setPadding((int) (24 * d), (int) (10 * d), (int) (24 * d), (int) (10 * d));
        btnPlay.setPadding((int) (30 * d), (int) (8 * d), (int) (30 * d), (int) (8 * d));
        keys.addView(prev);
        keys.addView(btnPlay);
        keys.addView(next);
        prev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { step(-1); }
        });
        next.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { step(1); }
        });
        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });

        setContentView(root);
        applyLrcUi();

        if (sTracks.isEmpty()) startScan(false);
        else { shown.clear(); shown.addAll(sTracks); adapter.notifyDataSetChanged(); refreshEmpty(); }

        ui.post(tick);
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncUi();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(tick);
        // 故意不 stop/release：退回首页后继续放；要停就点暂停
    }

    // ---------------------------------------------------------------- 在线歌词

    private void setLrc(boolean on) {
        lrcOn = on;
        sLrcOn = on;
        if (!on) sCurLine = null;
        try { prefs.edit().putBoolean("lrc_on", on).apply(); } catch (Throwable ignored) { }
        applyLrcUi();
        // 立刻把卡片刷一次，不用等 2 秒心跳
        try { publishMeta(); } catch (Throwable ignored) { }
    }

    private void applyLrcUi() {
        if (lrcBtn != null) lrcBtn.setTextColor(lrcOn ? 0xFFFF6A3D : 0xFF9AA4B2);
        if (lrcPanel != null) lrcPanel.setVisibility(lrcOn ? View.VISIBLE : View.GONE);
        if (!lrcOn) return;
        Track t = current();
        if (t == null) {
            if (lrcHint != null) lrcHint.setText("先放一首歌，这里会显示在线歌词");
            return;
        }
        loadLyrics(t);
    }

    private Track current() {
        if (sIndex >= 0 && sIndex < shown.size()) return shown.get(sIndex);
        if (sIndex >= 0 && sIndex < sTracks.size()) return sTracks.get(sIndex);
        return null;
    }

    /** 去网上找这首的 LRC：命中缓存就直接用，否则走酷狗公开的歌词接口（纯 HTTP，4.4 上不会卡 TLS）。 */
    private void loadLyrics(final Track t) {
        final String title = t.title == null ? nameOf(t.path) : t.title;
        final String artist = t.artist == null ? "" : t.artist;
        final long ms = t.ms;
        final String key = (artist.length() > 0 ? artist + " " : "") + title;
        if (key.equals(lrcKey)) return;
        lrcKey = key;
        final int seq = ++lrcSeq;
        lrcLines.clear();
        lrcCur = -1;
        renderLyrics();
        lrcHint.setText("正在找《" + title + "》的歌词…");
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                new Thread(new Runnable() {
                    @Override public void run() {
                        String body = cachedLrc(key);
                        if (body == null) {
                            body = fetchLrc(title, artist);
                            if (body != null) saveLrc(key, body);
                        }
                        final String got = body;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (seq != lrcSeq) return;
                                parseLrc(got);
                                renderLyrics();
                                if (lrcLines.isEmpty()) {
                                    lrcHint.setText("没找到《" + title + "》的在线歌词（可换下一首试试）");
                                } else {
                                    lrcHint.setText("");
                                }
                            }
                        });
                    }
                }).start();
            }
        }, 200);
    }

    private String cachedLrc(String key) {
        try {
            File f = new File(getCacheDir(), "lrc_" + md5(key) + ".txt");
            if (!f.exists() || f.length() == 0) return null;
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new String(b, 0, off, "UTF-8");
        } catch (Throwable e) { return null; }
    }

    private void saveLrc(String key, String body) {
        try {
            File f = new File(getCacheDir(), "lrc_" + md5(key) + ".txt");
            FileOutputStream out = new FileOutputStream(f);
            out.write(body.getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) { }
    }

    /** 酷狗：搜歌拿 hash → 查歌词候选拿 id/accesskey → 下 LRC（base64）。 */
    private String fetchLrc(String title, String artist) {
        try {
            String kw = (artist.length() > 0 ? artist + " - " : "") + title;
            String q = URLEncoder.encode(kw, "UTF-8");
            String s1 = http("http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=" + q + "&page=1&pagesize=5");
            if (s1 == null) return null;
            String hash = null;
            int durSec = 0;
            try {
                JSONObject o = new JSONObject(s1);
                JSONArray info = o.getJSONObject("data").getJSONArray("info");
                for (int i = 0; i < info.length(); i++) {
                    JSONObject it = info.getJSONObject(i);
                    String h = it.optString("hash", "");
                    if (h.length() > 0) { hash = h; durSec = it.optInt("duration", 0); break; }
                }
            } catch (Throwable e) { return null; }
            if (hash == null) return null;

            String s2 = http("http://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=" + q
                    + "&duration=" + durSec + "&hash=" + hash);
            if (s2 == null) return null;
            String id = null, ak = null;
            try {
                JSONObject o2 = new JSONObject(s2);
                JSONArray cand = o2.optJSONArray("candidates");
                if (cand == null || cand.length() == 0) return null;
                JSONObject c0 = cand.getJSONObject(0);
                id = c0.optString("id", "");
                ak = c0.optString("accesskey", "");
            } catch (Throwable e) { return null; }
            if (id == null || id.length() == 0) return null;

            String s3 = http("http://lyrics.kugou.com/download?ver=1&client=pc&id=" + id
                    + "&accesskey=" + ak + "&fmt=lrc&charset=utf8");
            if (s3 == null) return null;
            String content;
            try {
                content = new JSONObject(s3).optString("content", "");
            } catch (Throwable e) { return null; }
            if (content == null || content.length() == 0) return null;
            return new String(Base64.decode(content, Base64.DEFAULT), "UTF-8");
        } catch (Throwable e) {
            return null;
        }
    }

    private static String http(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(9000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4)");
            c.setRequestProperty("Accept", "*/*");
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] b = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < b.length; i++) {
                int v = b[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable e) { return Integer.toHexString(s.hashCode()); }
    }

    /** 解析 LRC：[mm:ss.xx]词（一行可以带多个时间标签）。 */
    private void parseLrc(String body) {
        lrcLines.clear();
        if (body == null) return;
        String[] rows = body.replace("\r", "").split("\n");
        for (int r = 0; r < rows.length; r++) {
            String line = rows[r].trim();
            if (line.length() < 5 || line.charAt(0) != '[') continue;
            int i = 0;
            ArrayList<Long> times = new ArrayList<Long>();
            while (i < line.length() && line.charAt(i) == '[') {
                int e = line.indexOf(']', i);
                if (e < 0) break;
                long ms = parseStamp(line.substring(i + 1, e));
                if (ms >= 0) times.add(Long.valueOf(ms));
                i = e + 1;
            }
            if (times.isEmpty()) continue;
            String word = line.substring(Math.min(i, line.length())).trim();
            if (word.length() == 0) continue;
            for (int k = 0; k < times.size(); k++) lrcLines.add(new LrcLine(times.get(k).longValue(), word));
        }
        Collections.sort(lrcLines, new Comparator<LrcLine>() {
            @Override public int compare(LrcLine a, LrcLine b) { return a.t < b.t ? -1 : (a.t > b.t ? 1 : 0); }
        });
    }

    private static long parseStamp(String tag) {
        try {
            int c = tag.indexOf(':');
            if (c <= 0) return -1;
            int m = Integer.parseInt(tag.substring(0, c).trim());
            String rest = tag.substring(c + 1).trim();
            double sec = Double.parseDouble(rest);
            return (long) (m * 60000L + sec * 1000.0);
        } catch (Throwable e) { return -1; }
    }

    private void renderLyrics() {
        if (lrcBox == null) return;
        float d = getResources().getDisplayMetrics().density;
        lrcBox.removeAllViews();
        lrcCur = -1;
        for (int i = 0; i < lrcLines.size(); i++) {
            TextView tv = text(lrcLines.get(i).s, 17, 0xFF8A93A0);
            tv.setPadding((int) (18 * d), (int) (9 * d), (int) (18 * d), (int) (9 * d));
            lrcBox.addView(tv, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    /** 跟着播放进度高亮当前这句，并把它滚到中间。 */
    private void syncLyrics(int pos) {
        if (!lrcOn || lrcLines.isEmpty() || lrcBox == null) return;
        int idx = -1;
        for (int i = 0; i < lrcLines.size(); i++) {
            if (lrcLines.get(i).t <= pos + 150) idx = i;
            else break;
        }
        if (idx == lrcCur) return;
        if (lrcCur >= 0 && lrcCur < lrcBox.getChildCount()) {
            ((TextView) lrcBox.getChildAt(lrcCur)).setTextColor(0xFF8A93A0);
        }
        lrcCur = idx;
        // 首页卡片的副行就靠这一句（publishMeta 里当 artist 发出去）
        sCurLine = (idx >= 0 && idx < lrcLines.size()) ? lrcLines.get(idx).s : null;
        if (idx >= 0 && idx < lrcBox.getChildCount()) {
            TextView tv = (TextView) lrcBox.getChildAt(idx);
            tv.setTextColor(0xFFFF6A3D);
            try {
                int y = tv.getTop() - (lrcScroll.getHeight() - tv.getHeight()) / 2;
                lrcScroll.smoothScrollTo(0, Math.max(0, y));
            } catch (Throwable ignored) { }
        }
    }

    // ---------------------------------------------------------------- 扫歌

    private void startScan(final boolean forced) {
        if (sScanning) return;
        sScanning = true;
        empty.setText("正在扫描音乐…");
        empty.setVisibility(View.VISIBLE);
        new Thread(new Runnable() {
            @Override public void run() {
                final List<Track> found = new ArrayList<Track>();
                HashSet<String> seen = new HashSet<String>();
                queryMediaStore(found, seen);
                for (int i = 0; i < ROOTS.length; i++) walk(new File(ROOTS[i]), found, seen, 0);
                Collections.sort(found, new Comparator<Track>() {
                    @Override public int compare(Track a, Track b) {
                        String x = a.title == null ? "" : a.title.toLowerCase();
                        String y = b.title == null ? "" : b.title.toLowerCase();
                        return x.compareTo(y);
                    }
                });
                ui.post(new Runnable() {
                    @Override public void run() {
                        sScanning = false;
                        sTracks = found;
                        shown.clear();
                        shown.addAll(found);
                        adapter.notifyDataSetChanged();
                        refreshEmpty();
                        if (forced) Toast.makeText(LocalMusicActivity.this,
                                found.isEmpty() ? "没找到音乐文件" : ("找到 " + found.size() + " 首"),
                                Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }).start();
    }

    private void queryMediaStore(List<Track> out, HashSet<String> seen) {
        Cursor c = null;
        try {
            ContentResolver cr = getContentResolver();
            Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            c = cr.query(uri, new String[]{
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.DATA
            }, MediaStore.Audio.Media.IS_MUSIC + "!=0", null, MediaStore.Audio.Media.TITLE + " ASC");
            if (c != null) {
                while (c.moveToNext()) {
                    String path = c.getString(3);
                    if (path == null || !seen.add(path)) continue;
                    String title = c.getString(0);
                    String artist = c.getString(1);
                    long ms = c.getLong(2);
                    out.add(new Track(path, title == null ? nameOf(path) : title, artist, ms));
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        } finally {
            if (c != null) { try { c.close(); } catch (Throwable ignored) { } }
        }
    }

    private void walk(File dir, List<Track> out, HashSet<String> seen, int depth) {
        if (dir == null || depth > 5 || out.size() > 3000) return;
        File[] kids;
        try { kids = dir.listFiles(); } catch (Throwable t) { return; }
        if (kids == null) return;
        for (int i = 0; i < kids.length; i++) {
            File f = kids[i];
            String name = f.getName();
            if (name == null || name.startsWith(".")) continue;
            if (f.isDirectory()) {
                if ("Android".equals(name) || "LOST.DIR".equals(name)) continue;
                walk(f, out, seen, depth + 1);
            } else if (isAudio(name)) {
                String p = f.getAbsolutePath();
                if (seen.add(p)) out.add(new Track(p, nameOf(p), "", 0));
            }
        }
    }

    private static boolean isAudio(String name) {
        String n = name.toLowerCase();
        for (int i = 0; i < EXT.length; i++) if (n.endsWith(EXT[i])) return true;
        return false;
    }

    private static String nameOf(String path) {
        int i = path.lastIndexOf('/');
        String s = i >= 0 ? path.substring(i + 1) : path;
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    private void refreshEmpty() {
        if (shown.isEmpty()) {
            empty.setText("没找到音乐文件\n\n已扫过：" + android.text.TextUtils.join("、", ROOTS)
                    + "\n\n把 mp3 / flac / wav / m4a 放进 U 盘或本机存储后点右上角「刷新」");
            empty.setVisibility(View.VISIBLE);
        } else {
            empty.setVisibility(View.GONE);
        }
    }

    // ---------------------------------------------------------------- 播放

    private void play(int i) {
        if (i < 0 || i >= shown.size()) return;
        Track t = shown.get(i);
        stopAndRelease();
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(t.path);
            mp.prepare();
            mp.start();
            sPlayer = mp;
            sIndex = i;
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) { cmdStep(1); }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int w, int e) {
                    try { Toast.makeText(getApplicationContext(), "这个文件播不了：" + nameOf(t.path),
                            Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
                    return true;
                }
            });
            grabMediaKeys();
            startBeat();
            publishMeta();
            syncUi();
            if (lrcOn) loadLyrics(t);
        } catch (Throwable e) {
            Toast.makeText(this, "打开失败：" + nameOf(t.path) + "\n" + e, Toast.LENGTH_LONG).show();
        }
    }

    private void stopAndRelease() {
        if (sPlayer != null) {
            try { sPlayer.stop(); } catch (Throwable ignored) { }
            try { sPlayer.release(); } catch (Throwable ignored) { }
        }
        sPlayer = null;
    }

    private void toggle() {
        if (shown.isEmpty()) return;
        if (sPlayer == null) { play(sIndex >= 0 && sIndex < shown.size() ? sIndex : 0); return; }
        try {
            if (sPlayer.isPlaying()) sPlayer.pause(); else sPlayer.start();
        } catch (Throwable t) { t.printStackTrace(); }
        publishMeta();
        syncUi();
    }

    private void step(int d) {
        if (shown.isEmpty()) return;
        int n = shown.size();
        int i = sIndex < 0 ? 0 : ((sIndex + d) % n + n) % n;
        play(i);
    }

    private void syncUi() {
        Track t = (sIndex >= 0 && sIndex < shown.size()) ? shown.get(sIndex) : null;
        if (t == null && sIndex >= 0 && sIndex < sTracks.size()) t = sTracks.get(sIndex);
        nowTitle.setText(t == null ? "没有在播放" : t.title);
        nowSub.setText(t == null ? "" : (t.artist != null && t.artist.length() > 0 ? t.artist : t.path));
        int dur = 0;
        boolean playing = false;
        if (sPlayer != null) {
            try { dur = sPlayer.getDuration(); playing = sPlayer.isPlaying(); } catch (Throwable ignored) { }
        }
        bar.setMax(Math.max(dur, 1));
        timeAll.setText(fmt(dur));
        btnPlay.setText(playing ? "暂停" : "播放");
        adapter.notifyDataSetChanged();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            // 歌被首页卡片 / 方向盘切走了：界面和歌词都跟上
            if (sIndex != lastTrack) {
                lastTrack = sIndex;
                syncUi();
                if (lrcOn) {
                    Track t = current();
                    if (t != null) loadLyrics(t);
                }
            }
            if (sPlayer != null && !dragging) {
                try {
                    int p = sPlayer.getCurrentPosition();
                    int d = sPlayer.getDuration();
                    if (d > 0) { bar.setMax(d); timeAll.setText(fmt(d)); }
                    bar.setProgress(p);
                    timeNow.setText(fmt(p));
                    btnPlay.setText(sPlayer.isPlaying() ? "暂停" : "播放");
                    syncLyrics(p);
                } catch (Throwable ignored) { }
            }
            ui.postDelayed(this, 500);
        }
    };

    private static String fmt(int ms) {
        int s = Math.max(0, ms / 1000);
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    /** 其他音乐 App：把 Main 原本那套选择逻辑让用户自己挑（这里只发一个 ACTION_VIEW）。 */
    private void openOtherMusicApp() {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setType("audio/*");
            startActivity(Intent.createChooser(i, "选择音乐App"));
        } catch (Throwable t) {
            Toast.makeText(this, "没有可用的音乐App", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- 列表

    private class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View reuse, ViewGroup parent) {
            float d = getResources().getDisplayMetrics().density;
            LinearLayout row;
            if (reuse instanceof LinearLayout) {
                row = (LinearLayout) reuse;
            } else {
                row = new LinearLayout(LocalMusicActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding((int) (18 * d), (int) (9 * d), (int) (18 * d), (int) (9 * d));
                TextView t = new TextView(LocalMusicActivity.this);
                t.setId(android.R.id.text1);
                t.setTextSize(16);
                t.setSingleLine(true);
                TextView s = new TextView(LocalMusicActivity.this);
                s.setId(android.R.id.text2);
                s.setTextSize(12);
                s.setSingleLine(true);
                row.addView(t);
                row.addView(s);
            }
            Track tr = shown.get(i);
            TextView t = (TextView) row.findViewById(android.R.id.text1);
            TextView s = (TextView) row.findViewById(android.R.id.text2);
            boolean cur = i == sIndex;
            t.setText(tr.title);
            t.setTextColor(cur ? 0xFFFF6A3D : 0xFFFFFFFF);
            s.setText((tr.artist != null && tr.artist.length() > 0 ? tr.artist + " · " : "") + tr.path);
            s.setTextColor(0xFF7E8794);
            return row;
        }
    }
}
