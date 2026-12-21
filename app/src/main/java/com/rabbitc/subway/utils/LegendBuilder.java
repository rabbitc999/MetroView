package com.rabbitc.subway.utils;

import android.graphics.Color;

import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.LineLegendItem;
import com.rabbitc.subway.data.json.Direction;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 图例构建工具类。
 * <p>
 * 从 {@link DataCache} 中聚合线路方向、颜色、标签及里程数据，
 * 构建用于线路图例展示的 {@link LineLegendItem} 列表。
 * 支持按线路名称排序，并可过滤仅显示未来规划线路。
 * </p>
 *
 * @see DataCache
 * @see LineLegendItem
 * @see GraphKeyUtils
 * @see TextMatchUtils
 */
public class LegendBuilder {
    /**
     * 从 DataCache 构建线路图例数据，时间轴跟随全局 {@link FutureMode}。
     *
     * @param cache            DataCache 实例
     * @param exisitFutureOnly 是否连同只有规划里程、当前不可用的线路一起列出
     * @return 图例项列表
     */
    public static List<LineLegendItem> buildLegendItems(DataCache cache, boolean exisitFutureOnly) {
        /**
         * 构建图例items。
         *
         * @param cache 缓存 参数
         * @param exisitFutureOnly exisit未来only 参数
         * @return 处理结果
         */
        return buildLegendItems(cache, exisitFutureOnly, FutureMode.isEnabled());
    }

    /**
     * 从 DataCache 构建指定时间轴的线路图例数据。
     *
     * <p>与全局开关解耦，供城市详情页同时生成「现有线路」和「规划线路」两套列表。
     * 现在视图用不含未来方向的里程并过滤仅规划线路，未来视图用非撤销方向的里程。</p>
     *
     * @param cache            DataCache 实例
     * @param exisitFutureOnly 是否忽略里程过滤，把线路全部列出
     * @param futureTimeline   {@code true} 取未来时间轴，{@code false} 取现在时间轴
     * @return 图例项列表
     */
    public static List<LineLegendItem> buildLegendItems(DataCache cache, boolean exisitFutureOnly,
                                                        boolean futureTimeline) {
        Map<String, List<String>> dirStations = cache.getDirStations();
        Map<String, String> lineNameMap = cache.getLineNameMap();
        Map<String, String> lineCityMap = cache.getLineCityMap();
        Map<String, String> lineColorMap = cache.getLineColorMap();
        String keyCity = cache.getKeyCity();

        // 按 lineId 分组所有方向键
        Map<String, Set<String>> lineIdToDirKeys = new HashMap<>();
        if (dirStations != null) {
            for (String dirKey : dirStations.keySet()) {
                String lineId = GraphKeyUtils.getLineIdFromDirKey(dirKey);
                lineIdToDirKeys.computeIfAbsent(lineId, k -> new HashSet<>()).add(dirKey);
            }
        }

        List<LineLegendItem> items = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : lineIdToDirKeys.entrySet()) {
            String lineId = entry.getKey();

            // 收集标签
            List<String> tagsList = new ArrayList<>();
            Boolean isSpecial = cache.getLineSpecialMap() != null ? cache.getLineSpecialMap().get(lineId) : Boolean.FALSE;
            Boolean hasLoop = cache.getHasLoopMap() != null ? cache.getHasLoopMap().get(lineId) : Boolean.FALSE;
            Boolean hasFast = cache.getLineHasFastMap() != null ? cache.getLineHasFastMap().get(lineId) : Boolean.FALSE;

            // 确定显示名称
            String displayName = lineNameMap != null ? lineNameMap.get(lineId) : null;
            if (displayName == null || displayName.isEmpty()) {
                String city = lineCityMap != null ? lineCityMap.get(lineId) : "";
                String lineName = lineNameMap != null ? lineNameMap.get(lineId) : lineId;
                displayName = (city != null && !city.equals(keyCity)) ? city + lineName : lineName;
            }

            // 收集颜色
            Set<Integer> colorSet = new LinkedHashSet<>();
            String colorStr = lineColorMap != null ? lineColorMap.get(lineId) : null;
            int color = colorStr != null ? Color.parseColor(colorStr) : Color.parseColor("#999999");
            colorSet.add(color);
            List<Integer> colors = new ArrayList<>(colorSet);

            if (Boolean.TRUE.equals(isSpecial)) tagsList.add("单独计费");
            if (Boolean.TRUE.equals(hasLoop)) tagsList.add("环线");
            if (Boolean.TRUE.equals(hasFast)) tagsList.add("有快车");

            // 「分段运营 / 有交路」按当前时间轴重算（缓存里的 lineSegmentedMap 只有「现在」口径）：
            // 广州 12 号线未来贯通后不再分段，3 号线未来支线撤销后不再有交路。
            MetroData metroData = cache.getMetroData();
            if (metroData != null && metroData.lines != null) {
                Line lineInfo = metroData.lines.get(lineId);
                List<Direction> visibleDirs = LineTagUtils.visibleDirections(lineInfo, futureTimeline);
                if (LineTagUtils.isSegmented(visibleDirs)) tagsList.add("分段运营");
                if (LineTagUtils.hasShortTurn(visibleDirs)) tagsList.add("有交路");
            }

            Double curLen = cache.getLineTotalLengthMapWithoutFuture().get(lineId);
            Double futureLen = cache.getLineTotalLengthMap() != null
                    ? cache.getLineTotalLengthMap().get(lineId) : null;
            boolean hasCurLen = curLen != null && curLen > 1e-3;
            boolean hasFutureLen = futureLen != null && futureLen > 1e-3;

            // 里程只跟随传入的时间轴：未来视图写未来里程，现在视图写现在里程。
            // 现在视图里尚未开工的线路写「规划 X km」；未来视图已单独成段，只写数字。
            String lengthStr = "";
            if (futureTimeline) {
                if (hasFutureLen) {
                    lengthStr = String.format(Locale.CHINA, "%.1f km", futureLen);
                }
            } else if (hasCurLen) {
                lengthStr = String.format(Locale.CHINA, "%.1f km", curLen);
            } else if (hasFutureLen) {
                lengthStr = String.format(Locale.CHINA, "规划 %.1f km", futureLen);
            }

            // 地图图例不列只有规划里程的线路，与地图上不画这些线路保持一致；
            // 城市详情页传 false，使两段列表各自只收本时间轴下有里程的线路。
            boolean hasLength = futureTimeline ? hasFutureLen : hasCurLen;
            if (exisitFutureOnly || hasLength) {
                items.add(new LineLegendItem(lineId, displayName, colors, tagsList, lengthStr));
            }
        }

        // 按显示名称排序
        items.sort((a, b) -> TextMatchUtils.compareLineName(a.lineName, b.lineName));
        return items;
    }

    /**
     * 线路在当前时间轴下是否有里程。为 {@code false} 时说明它是纯规划线路。
     */
    public static boolean hasCurrentLength(DataCache cache, String lineId) {
        return lineLength(cache.getLineTotalLengthMapWithoutFuture(), lineId) > 0.05;
    }

    /**
     * 线路在未来时间轴下是否有里程。为 {@code false} 时说明它未来会被撤销。
     */
    public static boolean hasFutureLength(DataCache cache, String lineId) {
        return lineLength(cache.getLineTotalLengthMap(), lineId) > 0.05;
    }

    /**
     * 现有线路在未来发生的变化：延长、缩短或整条撤销；没有变化返回 {@code null}。
     *
     * <p>只比较线路级里程，共线区间在两套里程里同口径去重。</p>
     */
    public static String futureChangeTag(DataCache cache, String lineId) {
        double now = lineLength(cache.getLineTotalLengthMapWithoutFuture(), lineId);
        double later = lineLength(cache.getLineTotalLengthMap(), lineId);
        if (later > now + 0.05) return "未来延伸";
        if (now > later + 0.05) return later > 0.05 ? "未来缩减" : "未来撤销";
        return null;
    }

    /**
     * 线路length。
     *
     * @param lengths lengths 参数
     * @param lineId 线路id 参数
     * @return 计算得到的浮点数值
     */
    private static double lineLength(Map<String, Double> lengths, String lineId) {
        if (lengths == null || lineId == null) return 0.0;
        Double value = lengths.get(lineId);
        return value == null ? 0.0 : value;
    }
}
