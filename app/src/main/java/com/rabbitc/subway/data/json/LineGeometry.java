package com.rabbitc.subway.data.json;

import com.google.gson.annotations.SerializedName;

/**
 * 线级轨道图（JSON: {@code lines[id].geometry}）。
 *
 * <p>几何挂在**线**上而不是方向上 —— 两个方向共用同一份实测轨道，
 * 渲染时同一条线只画一次，不再出现「往返双线重影」。
 *
 * <pre>
 * "geometry": {
 *   "tracks": [ { "id": "T1", "path": [[lon,lat], ...], "length_km": 29.99 } ],
 *   "spans":  [ { "track": "T1", "from": "北新桥", "to": "东直门",
 *                 "from_km": 0.0, "to_km": 1.28 } ]
 * }
 * </pre>
 *
 * <p>老的 {@code "geometry": "polyline"} 仍然合法（由 {@link LineGeometryAdapter}
 * 兼容），此时只有 {@link #polyline} 为 true，没有轨道数据。
 */
public class LineGeometry {

    /** 折线模式：站间用直线连接，不做 Hermite 平滑（城际/市郊站距几十公里时用）。 */
    public boolean polyline;

    /** 物理线位。一条线可以有多条：主线 + 支线 + 上下行分离段。 */
    public Track[] tracks;

    /** 轨道 ↔ 站对的映射，fromKm / toKm 是沿轨道的里程（按行进顺序，可能递减）。 */
    public Span[] spans;

    /**
     * track。
     */
    public static class Track {
        public String id;
        /** [[lon, lat], ...]，WGS-84。 */
        public double[][] path;
        @SerializedName("length_km")
        public double lengthKm;
    }

    /**
     * span。
     */
    public static class Span {
        public String track;
        public String from;
        public String to;
        @SerializedName("from_km")
        public double fromKm;
        @SerializedName("to_km")
        public double toKm;
    }
}
