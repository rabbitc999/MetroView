package com.rabbitc.subway.utils;

import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 高德 Web 服务地址解析的三件套：POI 搜索、geocode、regeo。
 *
 * <p>通勤距离页（详细地址 → 最近站）和设置页（住处设置）共用。
 * 没填 API Key 时调用方自行降级成「手填最近地铁站 + 步行距离」。</p>
 *
 * <p>坐标口径：本类所有输入输出都是 GCJ-02（高德的坐标系）。要和 WGS-84 的
 * GPS 坐标打交道，先用 {@link CoordinateUtils#toGcj02IfInChina} 转换。</p>
 */
public final class AmapGeo {

    /** 默认步行速度：米/分钟（≈ 4.8 km/h）。 */
    public static final float DEFAULT_WALK_SPEED = 80f;
    /** 默认步行距离膨胀系数：直线距离 × 1.3 ≈ 实际走路里程。 */
    public static final float DEFAULT_WALK_INFLATE = 1.3f;

    /**
     * 创建 AmapGeo 实例，初始化内部状态。
     */
    private AmapGeo() {
    }

    // ==================== 步行参数（commute_settings 里可配置） ====================

    /** 步行速度（米/分钟），clamp 到 [20, 200]。 */
    public static float walkSpeed(android.content.SharedPreferences prefs) {
        /**
         * 解析float。
         *
         * @param DEFAULT_WALK_SPEED default_walk_speed 参数
         * @return 处理结果
         */
        return parseFloat(prefs.getString("walk_speed", ""), DEFAULT_WALK_SPEED, 20f, 200f);
    }

    /** 步行距离膨胀系数（直线 → 实际步行里程），clamp 到 [1.0, 3.0]。 */
    public static float walkInflate(android.content.SharedPreferences prefs) {
        /**
         * 解析float。
         *
         * @param DEFAULT_WALK_INFLATE default_walk_inflate 参数
         * @return 处理结果
         */
        return parseFloat(prefs.getString("walk_inflate", ""), DEFAULT_WALK_INFLATE, 1.0f, 3.0f);
    }

    /** 直线距离按膨胀系数折算成估测步行距离，取整到 10 米。 */
    public static long inflateWalkMeters(double straightMeters, float inflate) {
        return Math.round(straightMeters * inflate / 10) * 10;
    }

    /** 步行距离 → 步行分钟数（按配置速度），保留 1 位小数。 */
    public static double walkMinutes(double walkMeters, float speedMPerMin) {
        if (speedMPerMin <= 0) return 0;
        return Math.round(walkMeters / speedMPerMin * 10) / 10.0;
    }

    /**
     * 解析float。
     *
     * @param raw raw 参数
     * @param def def 参数
     * @param min min 参数
     * @param max max 参数
     * @return 计算得到的浮点数值
     */
    private static float parseFloat(String raw, float def, float min, float max) {
        if (raw == null || raw.trim().isEmpty()) return def;
        try {
            float v = Float.parseFloat(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 地址 → 坐标。POI 搜索优先（能搜到楼栋，比 geocode 准：
     * 「雪花科创城润智研发中心1栋」geocode 会错配到龙岗，POI 才是宝安），
     * POI 没结果再退回 geocode。
     */
    public static double[] resolveAddress(String address, String city, String apiKey) {
        double[] poi = poiSearch(address, city, apiKey);
        return poi != null ? poi : geocode(address, city, apiKey);
    }

    /** 高德 POI 搜索：地址关键词 → 第一个命中的坐标。失败返回 null。 */
    public static double[] poiSearch(String keywords, String city, String apiKey) {
        StringBuilder url = new StringBuilder("https://restapi.amap.com/v3/place/text?key=")
                .append(apiKey)
                .append("&keywords=").append(urlEncode(keywords))
                .append("&output=JSON&offset=5");
        appendCity(url, city);
        /**
         * 读取定位。
         *
         * @return 处理结果
         */
        return readLocation(url.toString(), "pois");
    }

    /** 高德 geocode：结构化地址 → 坐标。失败返回 null。 */
    public static double[] geocode(String address, String city, String apiKey) {
        StringBuilder url = new StringBuilder("https://restapi.amap.com/v3/geocode/geo?key=")
                .append(apiKey)
                .append("&address=").append(urlEncode(address))
                .append("&output=JSON");
        appendCity(url, city);
        /**
         * 读取定位。
         *
         * @return 处理结果
         */
        return readLocation(url.toString(), "geocodes");
    }

    /** 高德逆地理编码：坐标 → 详细地址（formatted_address）。失败返回 null。 */
    public static String regeo(double lon, double lat, String apiKey) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://restapi.amap.com/v3/geocode/regeo?key=" + apiKey
                    + "&location=" + lon + "," + lat + "&output=JSON");
            conn = open(url);
            JSONObject root = new JSONObject(readAll(conn));
            if (!"1".equals(root.optString("status"))) return null;
            JSONObject regeo = root.optJSONObject("regeocode");
            return regeo == null ? null : regeo.optString("formatted_address", "");
        } catch (Exception e) {
            return null;
        } finally {
            disconnect(conn);
        }
    }

    // ==================== 内部 ====================

    /** 从 place/text 或 geocode/geo 的响应里取第一个 location。 */
    private static double[] readLocation(String url, String arrayKey) {
        HttpURLConnection conn = null;
        try {
            conn = open(new URL(url));
            JSONObject root = new JSONObject(readAll(conn));
            if (!"1".equals(root.optString("status"))) return null;
            JSONArray items = root.optJSONArray(arrayKey);
            if (items == null || items.length() == 0) return null;
            String location = items.getJSONObject(0).optString("location");
            if (TextUtils.isEmpty(location)) return null;
            String[] parts = location.split(",");
            if (parts.length < 2) return null;
            return new double[]{Double.parseDouble(parts[0]), Double.parseDouble(parts[1])};
        } catch (Exception e) {
            return null;
        } finally {
            disconnect(conn);
        }
    }

    /**
     * 追加城市。
     *
     * @param url 链接 参数
     * @param city 城市
     */
    private static void appendCity(StringBuilder url, String city) {
        if (!TextUtils.isEmpty(city)) url.append("&city=").append(urlEncode(city));
    }

    /**
     * 链接encode。
     *
     * @param s s 参数
     * @return 结果字符串
     */
    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /**
     * 打开并载入指定数据。
     *
     * @param url 链接 参数
     * @return HttpURLConnection 实例
     */
    private static HttpURLConnection open(URL url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        return conn;
    }

    /**
     * 读取all。
     *
     * @param conn conn 参数
     * @return 结果字符串
     */
    private static String readAll(HttpURLConnection conn) throws Exception {
        BufferedReader reader = new BufferedReader(
                /**
                 * 输入流reader。
                 *
                 * @return 处理结果
                 */
                new InputStreamReader(conn.getInputStream(), "UTF-8"));
        StringBuilder response = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) response.append(line);
        return response.toString();
    }

    /**
     * 断开。
     *
     * @param conn conn 参数
     */
    private static void disconnect(HttpURLConnection conn) {
        if (conn != null) conn.disconnect();
    }
}
