package com.stradaos.launcher;

/**
 * LiveMapView（OSM 引擎）与 AmapLiveMapView（高德引擎）的共同契约。
 *
 * 目的：让 Main.java 里的字段 `liveMap` 只依赖接口，换引擎时不用改主体逻辑。
 *
 * ⚠️ 接入前必做：打开 LiveMapView.java，把它 public 的成员逐个抄到这里。
 *    下面只列了签名已从 Main.java 调用处确认过的部分；其余（尤其 setBackdrop 的参数类型）
 *    必须与原文一字不差，否则 Main 编译不过。
 */
public interface MapSurface {

    /** "© OpenStreetMap" 归属信息的位置（高德引擎不用，空实现）。 */
    void setAttribution(float x, float y);

    /** 深浅色调，对应 Main.MAP_LIGHT。 */
    void setTone(int tone);

    /** 底部渐隐，dir=1/2 表示方向。 */
    void setFade(int dir, float px);

    /** 是否由视图自己画 +/− 和居中按钮。 */
    void setOwnButtons(boolean b);

    /** 拖动地图是否进入"探索"模式。 */
    void setDragExplores(boolean b);

    /** 长按地图后取被按下的坐标，返回 {lat, lon}，WGS84；没按过返回 null。 */
    double[] pressedLatLon();

    // TODO 照着 LiveMapView.java 补：
    // void setBackdrop(<原类型> bg, <原类型> holder, float alpha);
}
