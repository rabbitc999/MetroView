// com.rabbitc.subway.utils.RouteSession.java
package com.rabbitc.subway.utils;

import com.rabbitc.subway.activity.MainActivity;


import java.util.List;

/**
 * 跨页面共享的查询会话。
 *
 * <p>查询 / 地图 / 历史行程三个顶层页面通过底栏互跳（{@code CLEAR_TOP} 重建、不带 extras），
 * 页面状态会丢失。本类作为进程级单例保存最近一次的起终点与查询结果：
 * <ul>
 *   <li>查询页查到结果 / 回填历史 → {@link #syncQuery}</li>
 *   <li>地图页选点、清除、接收线路详情回传 → {@link #syncStations} / {@link #clearRoute}</li>
 *   <li>查询页重建时读 {@link #getLastResult()} 恢复结果区；地图页重建时读起终点恢复绘制</li>
 * </ul>
 */
public final class RouteSession {

    private static volatile RouteSession sInstance;

    private String startStation;
    private String endStation;
    /** 最近一次查询结果（含完整节点 path），查询页重建时据此恢复结果区。 */
    private MainActivity.QueryResultData lastResult;
    /** 完整路径节点（方向键|站名），转交路线详情页用。 */
    private List<String> pathNodes;
    /** 纯站名列表，地图页画线用。 */
    private List<String> pathStations;

    /**
     * 创建 RouteSession 实例，初始化内部状态。
     */
    private RouteSession() {
    }

    /**
     * 获取数据。
     *
     * @return RouteSession 实例
     */
    public static RouteSession get() {
        if (sInstance == null) {
            synchronized (RouteSession.class) {
                if (sInstance == null) {
                    sInstance = new RouteSession();
                }
            }
        }
        return sInstance;
    }

    /** 查询页产出结果后调用：同步起终点 + 结果 + 路径（节点由调用方传，避免摸内部字段）。 */
    public void syncQuery(String start, String end, MainActivity.QueryResultData result,
                          List<String> nodes) {
        this.startStation = start;
        this.endStation = end;
        this.lastResult = result;
        this.pathNodes = nodes;
        this.pathStations = stationNamesFrom(pathNodes);
    }

    /** 仅同步起终点（地图页选点 / 线路详情回传），不动查询结果。 */
    public void syncStations(String start, String end) {
        this.startStation = start;
        this.endStation = end;
    }

    /** 地图页拿到外部路径时同步两份列表。 */
    public void syncPath(List<String> nodes, List<String> stations) {
        this.pathNodes = nodes;
        this.pathStations = stations;
    }

    /** 清除起终点与路径（地图页重置路线）。查询结果保留，避免把查询页结果也抹掉。 */
    public void clearRoute() {
        this.startStation = null;
        this.endStation = null;
        this.pathNodes = null;
        this.pathStations = null;
    }

    /**
     * 获取开始站点。
     *
     * @return 结果字符串
     */
    public String getStartStation() {
        return startStation;
    }

    /**
     * 获取end站点。
     *
     * @return 结果字符串
     */
    public String getEndStation() {
        return endStation;
    }

    public MainActivity.QueryResultData getLastResult() {
        return lastResult;
    }

    /**
     * 获取路径nodes。
     *
     * @return 结果列表
     */
    public List<String> getPathNodes() {
        return pathNodes;
    }

    /**
     * 获取路径站点。
     *
     * @return 结果列表
     */
    public List<String> getPathStations() {
        return pathStations;
    }

    /** 从完整节点列表提取站名列表；节点异常时返回原样元素，保证地图页画线不至于没数据。 */
    private static List<String> stationNamesFrom(List<String> nodes) {
        if (nodes == null) return null;
        List<String> names = new java.util.ArrayList<>();
        for (String node : nodes) {
            if (node == null) continue;
            int idx = node.lastIndexOf('|');
            names.add(idx >= 0 ? node.substring(idx + 1) : node);
        }
        return names;
    }
}
