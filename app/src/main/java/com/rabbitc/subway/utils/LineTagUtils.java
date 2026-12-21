package com.rabbitc.subway.utils;

import com.rabbitc.subway.data.json.Direction;
import com.rabbitc.subway.data.json.DirectionStation;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Stack;

/**
 * 线路标签计算工具类（按当前时间轴）。
 *
 * <p>「有交路」「分段运营」这两个标签描述的是**当前这张线网**的形态：
 * <ul>
 *   <li>广州 3 号线：现在有 20 站的支线交路，未来支线撤销（{@code is_future_removed}）后只剩一条贯通线，
 *       所以现在模式有「有交路」、未来模式没有；</li>
 *   <li>广州 12 号线：现在由两段互不连通的线段分段运营，未来贯通（{@code is_future}）后是一条连续线路，
 *       所以现在模式有「分段运营」、未来模式没有。</li>
 * </ul>
 * 数据层缓存的 {@code lineSegmentedMap} 只按「现在」的方向算，直接拿来判标签会在这类线路上出错，
 * 因此标签一律用本类的「可见方向」重新计算。
 * </p>
 *
 * @see FutureMode
 */
public final class LineTagUtils {

    /**
     * 创建 LineTagUtils 实例，初始化内部状态。
     */
    private LineTagUtils() {
    }

    /**
     * 取出当前时间轴下真正可见的方向（已剔除快车方向与不可见的时间轴方向）。
     *
     * <p>现在模式剔除 {@code is_future}（未来才开通），未来模式剔除
     * {@code is_future_removed}（未来会撤销），与线路详情方向胶囊、地图图例的口径一致。</p>
     *
     * @param line 线路对象，可为 {@code null}
     * @return 可见方向列表（不含快车方向、不含空站序方向）；无可见方向时返回空列表
     */
    public static List<Direction> visibleDirections(Line line) {
        /**
         * 可见directions。
         *
         * @param line 线路
         * @return 处理结果
         */
        return visibleDirections(line, FutureMode.isEnabled());
    }

    /**
     * 按指定时间轴取出可见方向，与全局 {@link FutureMode} 开关解耦。
     *
     * <p>城市详情页需要同时展示「现在」和「未来」两套线路，不能让两个列表都跟着
     * 全局开关走。现在视图剔除 {@code is_future}，未来视图剔除
     * {@code is_future_removed}，口径与线路详情、地图渲染一致。</p>
     *
     * @param line          线路对象，可为 {@code null}
     * @param futureTimeline {@code true} 取未来时间轴，{@code false} 取现在时间轴
     * @return 可见方向列表；无可见方向时返回空列表
     */
    public static List<Direction> visibleDirections(Line line, boolean futureTimeline) {
        if (line == null || line.direction == null) return Collections.emptyList();
        List<Direction> result = new ArrayList<>();
        for (Direction dir : line.direction) {
            if (dir == null || dir.isFast) continue;
            if (futureTimeline ? dir.isFutureRemoved : dir.isFuture) continue;
            if (dir.station == null || dir.station.isEmpty()) continue;
            result.add(dir);
        }
        return result;
    }

    /**
     * 建立「站点 → 当前时间轴下真正停靠本站的线路 ID 集合」索引。
     *
     * <p>线路详情的换乘标签必须按时间轴取：广州 10 号线现在只到杨箕东，石牌桥/岗顶/华师/五山
     * 要到未来贯通后才属于 10 号线；反过来 3 号线支线（体育西路—天河客运站）未来撤销后，
     * 这些站就不再换乘 3 号线。用可见方向重算一遍，标签才不会穿越时间轴。</p>
     *
     * @param data 整份地图数据，可为 {@code null}
     * @return 站名 → 线路 ID 集合；没有可见方向的线路不会出现在任何集合里
     */
    public static Map<String, Set<String>> visibleLineIdsByStation(MetroData data) {
        Map<String, Set<String>> result = new java.util.HashMap<>();
        if (data == null || data.lines == null) return result;
        for (Map.Entry<String, Line> entry : data.lines.entrySet()) {
            String lineId = entry.getKey();
            if (lineId == null) continue;
            for (Direction dir : visibleDirections(entry.getValue())) {
                for (DirectionStation ds : dir.station) {
                    if (ds.name == null) continue;
                    result.computeIfAbsent(ds.name, k -> new HashSet<>()).add(lineId);
                }
            }
        }
        return result;
    }

    /**
     * 判断某条线路在当前时间轴下是否停靠某站。
     *
     * @param index    {@link #visibleLineIdsByStation(MetroData)} 的结果
     * @param station  站名
     * @param lineId   线路 ID
     * @return 索引里没有这个站时返回 {@code true}（数据缺失时保持原有展示，不做过滤）
     */
    public static boolean servesStation(Map<String, Set<String>> index, String station, String lineId) {
        if (index == null || station == null || lineId == null) return true;
        Set<String> lines = index.get(station);
        if (lines == null) return true;
        return lines.contains(lineId);
    }

    /**
     * 统计小交路（短交路）的站点集合，按站点集合去重。
     *
     * <p>判定口径：可见方向中站点数少于最长方向的、且非快车的方向视为小交路。
     * 环线正反两向站序相同、镜像方向站点集合相同，因此用 {@code Set<Set<String>>} 去重。</p>
     *
     * @param visible 可见方向列表，通常来自 {@link #visibleDirections(Line)}
     * @return 小交路站点集合；没有小交路时返回空集合
     */
    public static Set<Set<String>> shortTurnStationSets(List<Direction> visible) {
        Set<Set<String>> result = new HashSet<>();
        if (visible == null || visible.isEmpty()) return result;
        int maxStationCount = 0;
        for (Direction dir : visible) {
            int count = dir.station.size();
            if (count > maxStationCount) maxStationCount = count;
        }
        for (Direction dir : visible) {
            int count = dir.station.size();
            if (count >= maxStationCount || count == 0) continue;
            Set<String> stationSet = new HashSet<>();
            for (DirectionStation ds : dir.station) {
                if (ds.name != null) stationSet.add(ds.name);
            }
            if (!stationSet.isEmpty()) result.add(stationSet);
        }
        return result;
    }

    /**
     * 判断当前时间轴下是否存在小交路。
     *
     * @param visible 可见方向列表
     * @return 存在站点数少于最长方向的可见方向时为 {@code true}
     */
    public static boolean hasShortTurn(List<Direction> visible) {
        return !shortTurnStationSets(visible).isEmpty();
    }

    /**
     * 判断当前时间轴下线路是否分段运营（站点图存在多个连通分量）。
     *
     * <p>用可见方向的相邻站边建无向图后做一次连通分量计数；环线（首尾同站）补齐闭合边。</p>
     *
     * @param visible 可见方向列表
     * @return 连通分量多于一个时为 {@code true}
     */
    public static boolean isSegmented(List<Direction> visible) {
        if (visible == null || visible.isEmpty()) return false;
        Map<String, Set<String>> adj = new HashMap<>();
        for (Direction dir : visible) {
            List<DirectionStation> stations = dir.station;
            for (int i = 0; i < stations.size() - 1; i++) {
                String a = stations.get(i).name;
                String b = stations.get(i + 1).name;
                if (a == null || b == null) continue;
                adj.computeIfAbsent(a, k -> new HashSet<>()).add(b);
                adj.computeIfAbsent(b, k -> new HashSet<>()).add(a);
            }
            // 环线闭合边：起点与终点同名时把首尾站连起来
            if (dir.start != null && dir.start.equals(dir.end) && stations.size() > 1) {
                String first = stations.get(0).name;
                String last = stations.get(stations.size() - 1).name;
                if (first != null && last != null) {
                    adj.computeIfAbsent(first, k -> new HashSet<>()).add(last);
                    adj.computeIfAbsent(last, k -> new HashSet<>()).add(first);
                }
            }
        }
        if (adj.isEmpty()) return false;

        Set<String> visited = new HashSet<>();
        int components = 0;
        for (String station : adj.keySet()) {
            if (visited.contains(station)) continue;
            components++;
            if (components > 1) return true;
            Stack<String> stack = new Stack<>();
            stack.push(station);
            visited.add(station);
            while (!stack.isEmpty()) {
                String current = stack.pop();
                for (String neighbor : adj.getOrDefault(current, Collections.emptySet())) {
                    if (visited.add(neighbor)) stack.push(neighbor);
                }
            }
        }
        return false;
    }
}
