package com.rabbitc.subway.algorithm;

import android.util.Pair;

import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.FareSegmentDetail;
import com.rabbitc.subway.data.FareSegmentInfo;
import com.rabbitc.subway.data.parse.SpecialLineRule;
import com.rabbitc.subway.data.parse.Surcharge;
import com.rabbitc.subway.data.parse.FareSegment;
import com.rabbitc.subway.data.parse.LinearExtension;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.StationUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 票价计算工具类，支持普通线路、特殊线路（固定票价、附加费）的计价。
 * 新增支持完整票价配置（defaultFare + segments + linear_extension）、线路组（use_lines）。
 * 提供分段明细计算功能。
 */
public class FareCalculator {

    /**
     * 分析路径中所有普通段（排除特殊线路），返回每段的明细。
     * 此方法为旧版兼容，实际使用已内部重构。
     *
     * @param path       完整路径节点列表（来自 PathResult.path）
     * @param metroGraph MetroGraph 实例（用于获取距离和线路信息）
     * @return 普通段明细列表（如果路径为空或仅包含特殊段，则返回空列表）
     * @deprecated 推荐使用 {@link #calculateFareDetails(List, MetroGraph, boolean)}
     */
    @Deprecated
    public static Pair<Double, Double> calculateFareWithSpecial(List<String> path, MetroGraph metroGraph) {
        if (path == null || path.size() < 2) {
            DataCache cache = DataCache.getInstance();
            Double defaultFare = cache.getDefaultFare();
            return new Pair<>(defaultFare != null ? defaultFare : 2.0, 0.0);
        }
        List<FareSegmentDetail> details = calculateFareDetails(path, metroGraph, false);
        double total = 0.0, special = 0.0;
        for (FareSegmentDetail d : details) {
            total += d.totalFare;
            if (d.isSpecial) {
                special += d.totalFare;
            } else {
                special += d.surcharge;
            }
        }
        return new Pair<>(total, special);
    }

    /**
     * 计算路径的总票价，排除所有特殊线路（即全部按普通计价）。
     *
     * @param path       路径节点列表
     * @param metroGraph MetroGraph 实例
     * @return Pair<总票价, 附加费>（附加费为特殊线路的额外费用，这里恒为0）
     */
    public static Pair<Double, Double> calculateFareWithoutSpecial(List<String> path, MetroGraph metroGraph) {
        if (path == null || path.size() < 2) {
            DataCache cache = DataCache.getInstance();
            Double defaultFare = cache.getDefaultFare();
            return new Pair<>(defaultFare != null ? defaultFare : 2.0, 0.0);
        }
        List<FareSegmentDetail> details = calculateFareDetails(path, metroGraph, true);
        double total = 0.0;
        for (FareSegmentDetail d : details) {
            total += d.totalFare;
        }
        return new Pair<>(total, 0.0);
    }

    /**
     * 计算路径的票价分段详情（简化重构版）
     *
     * @param path          路径节点列表
     * @param metroGraph    地铁图
     * @param excludeSpecial 是否排除特殊线路（全部按普通计价）
     * @return 票价分段详情列表
     */
    public static List<FareSegmentDetail> calculateFareDetails(List<String> path,
                                                               MetroGraph metroGraph,
                                                               boolean excludeSpecial) {
        if (path == null || path.size() < 2) {
            return Collections.emptyList();
        }

        // 虚拟换乘（异名换乘 / 出站换乘）把一次行程切成两段独立计费：
        // 两头是两座不同的车站，各自进站、各自出站，各自算一次起步价。
        // 切点本身没有乘车里程，所以「没坐车的那一段」不能计费——
        // 例如起点就在换乘点 A、终点就在换乘点 B，全程步行，票价就是 0 元。
        List<FareSegmentDetail> details = new ArrayList<>();
        int partStart = 0;
        for (int i = 1; i < path.size(); i++) {
            if (!StationUtils.isVirtualTransferEdge(path.get(i - 1), path.get(i))) {
                continue;
            }
            // [partStart, i-1] 是完整的一段；只有一个节点说明这一段纯步行，不计费
            if (i - 1 > partStart) {
                details.addAll(fareDetailsForRun(
                        new ArrayList<>(path.subList(partStart, i)), metroGraph, excludeSpecial));
            }
            partStart = i;
        }
        // 最后一段（没有虚拟换乘时就是整条路径）
        if (path.size() - 1 > partStart) {
            details.addAll(fareDetailsForRun(
                    new ArrayList<>(path.subList(partStart, path.size())), metroGraph, excludeSpecial));
        }
        return details;
    }

    /**
     * 计算一段「连续进站—出站」行程的票价明细。
     * <p>调用方负责按虚拟换乘把整条路径切成若干段，这里只处理其中一段。</p>
     */
    private static List<FareSegmentDetail> fareDetailsForRun(List<String> path,
                                                             MetroGraph metroGraph,
                                                             boolean excludeSpecial) {
        // 先按连续方向拆段；普通线路按累计距离计价，特殊线路独立结算。
        List<FareSegmentInfo> segments = buildSegments(path, metroGraph);
        if (segments.isEmpty()) {
            return Collections.emptyList();
        }

        DataCache cache = DataCache.getInstance();
        Map<String, String> lineNameMap = cache.getLineNameMap();

        // 分系统累积器：同一计价系统的相邻段合并；跨系统立刻结算、各自收起步价。
        SysAccumulator acc = new SysAccumulator();
        List<FareSegmentDetail> details = new ArrayList<>();
        boolean merge = cache.isMergeAcrossSystems();

        for (FareSegmentInfo seg : segments) {
            if (excludeSpecial) {
                // 忽略 specialLines 的特殊票价，但**仍按计价系统分段**：
                // 一条 144 km 的市郊线不能因为「不算特殊线路」就被套上地铁阶梯。
                details.addAll(acc.accumulate(seg, systemOf(seg, merge), merge, lineNameMap));
                continue;
            }

            SpecialLineRule rule = findSpecialRule(seg.lineId);
            if (rule != null) {
                // 完整特殊票价会截断当前系统累积，确保两套规则互不污染。
                if (hasCompleteFareConfig(rule)) {
                    details.addAll(acc.flush(lineNameMap));
                    details.add(createSpecialDetail(seg, getSpecialFare(seg, rule), 0, lineNameMap));
                    continue;
                }
                // 只有附加费的线路仍按本系统里程计价，附加费单独成行。
                if (rule.surcharge != null && !rule.surcharge.isEmpty()) {
                    details.addAll(acc.accumulate(seg, systemOf(seg, merge), merge, lineNameMap));
                    details.add(createSpecialDetail(seg, 0, calcSurchargeForSegment(seg, rule), lineNameMap));
                    continue;
                }
            }

            details.addAll(acc.accumulate(seg, systemOf(seg, merge), merge, lineNameMap));
        }

        details.addAll(acc.flush(lineNameMap));
        return details;
    }

    /** 这一段归属哪个计价系统；mergeAcrossSystems 打开时全部并回 metro（旧行为）。 */
    private static String systemOf(FareSegmentInfo seg, boolean merge) {
        if (merge) return "metro";
        return DataCache.getInstance().getFareSystemId(seg.lineId);
    }

    // ---------- 辅助方法（原已存在，此处仅示意） ----------
    /**
     * 判断完成票价配置是否成立。
     *
     * @param rule rule 参数
     * @return 是否满足条件
     */
    private static boolean hasCompleteFareConfig(SpecialLineRule rule) {
        return rule.defaultFare != null
                || (rule.segments != null && !rule.segments.isEmpty())
                || rule.all != null;
    }

    /**
     * 获取特殊票价。
     *
     * @param seg seg 参数
     * @param rule rule 参数
     * @return 计算得到的浮点数值
     */
    private static double getSpecialFare(FareSegmentInfo seg, SpecialLineRule rule) {
        if (rule.defaultFare != null || (rule.segments != null && !rule.segments.isEmpty())) {
            /**
             * calc票价从特殊配置。
             *
             * @param rule rule 参数
             * @return 处理结果
             */
            return calcFareFromSpecialConfig(seg.distance, rule);
        }
        if (rule.all != null) {
            return rule.all;
        }
        return 0.0; // 不会走到这里
    }

    // ---------- 辅助内部类：分系统累积器 ----------
    /**
     * 按计价系统累积里程。系统一切换就结算，避免「地铁里程 + 城际里程」
     * 被同一张阶梯表吃掉——那正是把 111 km 城际算成 17 元的原因。
     */
    private static class SysAccumulator {
        private String systemId = null;
        private double totalDist = 0.0;
        private double totalSurcharge = 0.0;
        private String lineId = null;
        private String start = null;
        private String end = null;

        /** 累积一段；若系统变化，先返回上一系统的结算结果。 */
        List<FareSegmentDetail> accumulate(FareSegmentInfo seg, String sysId,
                                           boolean merge, Map<String, String> lineNameMap) {
            List<FareSegmentDetail> flushed = new ArrayList<>();
            String target = merge ? "metro" : (sysId == null ? "metro" : sysId);
            if (systemId != null) {
                boolean combine = true;
                if (!merge) {
                    com.rabbitc.subway.data.parse.FareSystemRule r =
                            DataCache.getInstance().getFareSystem(systemId);
                    if (r != null) combine = r.combine;
                }
                if (!systemId.equals(target) || !combine || totalDist == 0) {
                    flushed.addAll(flush(lineNameMap));
                }
            }
            if (systemId == null) systemId = target;
            totalDist += seg.distance;
            if (lineId == null) {
                lineId = seg.lineId;
                start = seg.stations.get(0);
            }
            end = seg.stations.get(seg.stations.size() - 1);
            return flushed;
        }

        /** 结算当前累积，清空状态。 */
        List<FareSegmentDetail> flush(Map<String, String> lineNameMap) {
            if (lineId == null || totalDist <= 0) {
                reset();
                return Collections.emptyList();
            }
            List<FareSegmentDetail> result = finishSegment(
                    systemId, lineId, start, end, totalDist, totalSurcharge, lineNameMap);
            reset();
            return result;
        }

        /**
         * 重置状态。
         */
        private void reset() {
            systemId = null;
            totalDist = 0.0;
            totalSurcharge = 0.0;
            lineId = null;
            start = null;
            end = null;
        }
    }

    // ---------- 辅助方法：结算一个系统内的累计段 ----------
    private static List<FareSegmentDetail> finishSegment(String systemId, String lineId,
                                                         String start, String end,
                                                         double dist, double surcharge,
                                                         Map<String, String> lineNameMap) {
        List<FareSegmentDetail> list = new ArrayList<>();
        if (dist <= 0 || lineId == null) return list;

        DataCache cache = DataCache.getInstance();
        com.rabbitc.subway.data.parse.FareSystemRule rule = cache.getFareSystem(systemId);
        double baseFare;
        boolean special = false;
        String sysName = "";
        if (rule != null && !rule.inherited) {
            Double f = rule.fareFor(dist);
            baseFare = f != null ? f : calcBaseFare(dist);
            special = true;
            sysName = rule.name != null ? rule.name : rule.id;
        } else {
            baseFare = calcBaseFare(dist);
        }
        double total = baseFare + surcharge;
        String displayName = lineNameMap.getOrDefault(lineId, lineId);

        FareSegmentDetail detail = new FareSegmentDetail();
        detail.lineId = lineId;
        detail.lineDisplayName = displayName;
        detail.startStation = start;
        detail.endStation = end;
        detail.stations = null;   // 普通段不保留中间站
        detail.distance = dist;
        detail.isSpecial = special;
        detail.baseFare = baseFare;
        detail.surcharge = surcharge;
        detail.totalFare = total;
        detail.fareSystem = systemId != null ? systemId : "metro";
        detail.fareSystemName = sysName;
        list.add(detail);
        return list;
    }

    // ---------- 辅助方法：创建特殊段明细 ----------
    private static FareSegmentDetail createSpecialDetail(FareSegmentInfo seg, double fare,
                                                         double surcharge,
                                                         Map<String, String> lineNameMap) {
        FareSegmentDetail detail = new FareSegmentDetail();
        detail.lineId = seg.lineId;
        detail.lineDisplayName = lineNameMap.getOrDefault(seg.lineId, seg.lineId);
        detail.startStation = seg.stations.get(0);
        detail.endStation = seg.stations.get(seg.stations.size() - 1);
        detail.stations = seg.stations;
        detail.distance = seg.distance;
        detail.isSpecial = true;
        detail.baseFare = fare;
        detail.surcharge = surcharge;
        detail.totalFare = fare + surcharge;
        detail.fareSystem = DataCache.getInstance().getFareSystemId(seg.lineId);
        com.rabbitc.subway.data.parse.FareSystemRule sys =
                DataCache.getInstance().getFareSystem(detail.fareSystem);
        detail.fareSystemName = (sys != null && sys.name != null) ? sys.name : "";
        return detail;
    }

    // ---------- 票价累加器（内部类） ----------
    /**
     * 票价accumulator。
     */
    static class FareAccumulator {
        double totalDistance = 0.0;
        double specialFare = 0.0;
        double specialSurcharge = 0.0;
    }

    // 此方法保留但不直接用于分段明细，原功能由 calculateFareDetails 替代
    /**
     * accumulate票价。
     *
     * @param segments segments 参数
     * @return FareAccumulator 实例
     */
    static FareAccumulator accumulateFare(List<FareSegmentInfo> segments) {
        FareAccumulator acc = new FareAccumulator();
        for (FareSegmentInfo seg : segments) {
            SpecialLineRule rule = findSpecialRule(seg.lineId);
            if (rule != null) {
                // 完整票价配置
                if (rule.defaultFare != null || (rule.segments != null && !rule.segments.isEmpty())) {
                    double fare = calcFareFromSpecialConfig(seg.distance, rule);
                    acc.specialFare += fare;
                    continue;
                }
                // all
                if (rule.all != null) {
                    acc.specialFare += rule.all;
                    continue;
                }
                // surcharge
                if (rule.surcharge != null && !rule.surcharge.isEmpty()) {
                    acc.specialSurcharge += calcSurchargeForSegment(seg, rule);
                    acc.totalDistance += seg.distance;
                    continue;
                }
            }
            // 普通线路
            acc.totalDistance += seg.distance;
        }
        return acc;
    }

    /**
     * 计算单个分段是否触发附加费，若有则返回附加费金额，否则返回 0。
     */
    private static double calcSurchargeForSegment(FareSegmentInfo seg, SpecialLineRule rule) {
        double maxPrice = 0.0;
        for (Surcharge sur : rule.surcharge) {
            if (seg.stations.get(0).equals(sur.node_a) && seg.stations.get(seg.stations.size() - 1).equals(sur.node_b)) {
                return sur.price;
            }
            if (maxPrice < sur.price) { maxPrice = sur.price; }
        }
        return maxPrice;
    }

    // ---------- 分段构建 ----------
    /**
     * 将路径按方向连续分为若干段，每段包含线路ID、站点列表和总距离。
     */
    public static List<FareSegmentInfo> buildSegments(List<String> path, MetroGraph metroGraph) {
        List<FareSegmentInfo> segments = new ArrayList<>();
        String curDirKey = null;
        List<String> curStations = new ArrayList<>();

        for (String node : path) {
            String[] parts = GraphKeyUtils.parseNode(node);
            String dirKey = parts[0];
            String station = parts[1];

            if (curDirKey == null) {
                curDirKey = dirKey;
                curStations.add(station);
            } else if (curDirKey.equals(dirKey)) {
                curStations.add(station);
            } else {
                if (!curStations.isEmpty()) {
                    segments.add(createSegment(curDirKey, curStations, metroGraph));
                }
                curDirKey = dirKey;
                curStations = new ArrayList<>();
                curStations.add(station);
            }
        }
        if (!curStations.isEmpty()) {
            segments.add(createSegment(curDirKey, curStations, metroGraph));
        }
        return segments;
    }

    /**
     * 创建区间。
     *
     * @param dirKey 方向键 参数
     * @param stations 站点 参数
     * @param metroGraph 地铁图 参数
     * @return FareSegmentInfo 实例
     */
    private static FareSegmentInfo createSegment(String dirKey, List<String> stations, MetroGraph metroGraph) {
        FareSegmentInfo seg = new FareSegmentInfo();
        seg.dirKey = dirKey;
        seg.stations = stations;
        seg.lineId = GraphKeyUtils.getLineIdFromDirKey(dirKey);

        double dist = 0.0;
        for (int i = 0; i < stations.size() - 1; i++) {
            double d = metroGraph.getDistanceInDirection(dirKey, stations.get(i), stations.get(i + 1));
            if (d > 0) dist += d;
        }
        seg.distance = dist;
        return seg;
    }

    // ---------- 基础票价计算 ----------
    /**
     * 根据总距离（km）计算基础票价（元）。
     * 使用阶梯规则或线性扩展，均从 DataCache 中获取。
     */
    public static double calcBaseFare(double distance) {
        if (distance <= 0) return 0.0;

        DataCache cache = DataCache.getInstance();

        // 1. 检查是否落在阶梯区间内
        List<FareSegment> segments = cache.getFareSegments();
        if (segments != null) {
            for (FareSegment fs : segments) {
                if (distance >= fs.rangeStart && distance < fs.rangeEnd) {
                    return fs.fare;
                }
            }
        }

        // 2. 检查是否超过阈值，使用线性扩展
        LinearExtension le = cache.getLinearExtension();
        if (le != null && distance >= le.threshold) {
            return le.baseFare + (distance - le.threshold) * le.ratePerKm;
        }

        // 3. 默认票价
        Double defaultFare = cache.getDefaultFare();
        return defaultFare != null ? defaultFare : 2.0;
    }

    /**
     * 根据 SpecialLineRule 中的完整票价配置计算票价。
     * @param distance 总距离（km）
     * @param rule 特殊规则
     * @return 票价（元）
     */
    private static double calcFareFromSpecialConfig(double distance, SpecialLineRule rule) {
        if (distance <= 0) return 0;
        double startPrice = rule.defaultFare != null ? rule.defaultFare : 2.0;
        List<FareSegment> segments = rule.segments;
        if (segments != null && !segments.isEmpty()) {
            double maxFare = 0;
            for (FareSegment fs : segments) {
                if (distance >= fs.rangeStart && distance < fs.rangeEnd) {
                    return fs.fare;
                }
                if (fs.fare > maxFare) {
                    maxFare = fs.fare;
                }
            }
            // 没有匹配到任何分段，按最高票价计算
            return maxFare;
        }
        // 无分段，使用 defaultFare 作为固定票价
        return startPrice;
    }

    // ---------- 特殊线路规则查找 ----------
    /**
     * 根据线路ID查找特殊计价规则，若不存在则返回 null。
     * 优先匹配 useLines 线路组，其次匹配 lineId。
     */
    private static SpecialLineRule findSpecialRule(String lineId) {
        DataCache cache = DataCache.getInstance();
        List<SpecialLineRule> rules = cache.getSpecialLineRules();
        if (rules == null) return null;
        // 优先匹配 useLines
        for (SpecialLineRule r : rules) {
            if (r.useLines != null && r.useLines.contains(lineId)) {
                return r;
            }
        }
        // 回退到 lineId 精确匹配
        for (SpecialLineRule r : rules) {
            if (lineId.equals(r.lineId)) {
                return r;
            }
        }
        return null;
    }
}
