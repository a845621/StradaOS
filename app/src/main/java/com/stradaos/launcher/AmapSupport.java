package com.stradaos.launcher;

import android.content.Context;

import com.amap.api.maps.MapsInitializer;

/**
 * 高德 SDK 初始化（全局只做一次）。
 *
 * 必须点：
 *   1. 高德从 8.1.0 起强制隐私合规——调用任何 SDK 接口（含 new MapView）之前，必须先调用
 *      updatePrivacyShow / updatePrivacyAgree，否则地图白屏并抛异常。这不是可选项。
 *   2. 这里在代码里 setApiKey；也可以只在 AndroidManifest 里放 meta-data。
 *      两者只能选一种，重复会以 manifest 为准，排查时容易迷惑。
 *
 * 调用点：Main.onCreate() 最前面（在 setContentView 之前）调 AmapSupport.init(this)。
 */
public final class AmapSupport {

    /** 从高德开放平台申请，绑定包名 com.stradaos.launcher + 构建签名的 SHA1。留空则只用 manifest 里的 meta-data。 */
    public static final String KEY = "";

    private static boolean inited;

    private AmapSupport() { }

    public static synchronized void init(Context ctx) {
        if (inited) return;
        inited = true;
        try {
            // 三参数版本：第二个 = 是否已展示隐私政策，第三个 = 是否已取得用户同意
            MapsInitializer.updatePrivacyShow(ctx.getApplicationContext(), true, true);
            MapsInitializer.updatePrivacyAgree(ctx.getApplicationContext(), true);
            if (KEY != null && KEY.length() > 0) MapsInitializer.setApiKey(KEY);
        } catch (Throwable t) {
            // 老版本 SDK 没有这些方法时不要拖垮启动
            t.printStackTrace();
        }
    }
}
