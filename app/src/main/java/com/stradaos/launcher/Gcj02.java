package com.stradaos.launcher;

/**
 * WGS84 <-> GCJ-02 坐标转换。
 *
 * 为什么要它：车机 GPS 天线给出的经纬度是 WGS84（国际标准），而高德 / 腾讯底图是 GCJ-02（火星坐标），
 * 直接拿 GPS 坐标去高德地图上打点，会整体偏移 300~500 米。OSM 用的是 WGS84，所以 StradaOS 原来的
 * LiveMapView / Nav 里没有任何纠偏代码，接高德必须自己补这一层。
 *
 * 用法：
 *   打点/画线前：double[] g = Gcj02.wgs2gcj(lat, lon);  // 拿去给 AMap
 *   长按地图回传：double[] w = Gcj02.gcj2wgs(lat, lon); // 拿回真实坐标去算路线
 */
public final class Gcj02 {

    private static final double A = 6378245.0;                    // 克拉索夫斯基椭球长半轴
    private static final double EE = 0.00669342162296594323;      // 偏心率平方

    private Gcj02() { }

    /** 国外坐标不做偏移（GCJ-02 只在中国境内生效）。 */
    public static boolean outOfChina(double lat, double lon) {
        return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    /** WGS84 -> GCJ-02。返回 {lat, lon}。 */
    public static double[] wgs2gcj(double lat, double lon) {
        if (outOfChina(lat, lon)) return new double[]{lat, lon};
        double dLat = transformLat(lon - 105.0, lat - 35.0);
        double dLon = transformLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI);
        dLon = (dLon * 180.0) / (A / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[]{lat + dLat, lon + dLon};
    }

    /** GCJ-02 -> WGS84（迭代反解，两次后误差约 0.5 米，导航足够）。 */
    public static double[] gcj2wgs(double lat, double lon) {
        if (outOfChina(lat, lon)) return new double[]{lat, lon};
        double wLat = lat, wLon = lon;
        double[] g = wgs2gcj(lat, lon);
        wLat -= (g[0] - lat);
        wLon -= (g[1] - lon);
        for (int i = 0; i < 2; i++) {
            double[] g2 = wgs2gcj(wLat, wLon);
            wLat -= (g2[0] - lat);
            wLon -= (g2[1] - lon);
        }
        return new double[]{wLat, wLon};
    }

    private static double transformLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLon(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return ret;
    }
}
