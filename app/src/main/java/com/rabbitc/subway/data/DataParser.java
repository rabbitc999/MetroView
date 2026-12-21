package com.rabbitc.subway.data;

import com.rabbitc.subway.data.json.*;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.StationUtils;
import com.rabbitc.subway.utils.TextMatchUtils;
import com.google.gson.Gson;

import java.util.*;

/**
 * 地图数据解析器，使用 Gson 将原始 JSON 字符串解析为结构化数据并存入 {@link DataCache}。
 */
public final class DataParser {

    private static final String TAG = "DataParser";
    private static final Gson GSON = new Gson(); // 加上 static final

    /**
     * 创建 DataParser 实例，初始化内部状态。
     */
    private DataParser() {
        // 工具类禁止实例化
    }

    // ======================== 公共入口 ========================

    /**
     * 将缓存中的 JSON 解析为运行时模型，并构建路线规划索引。
     *
     * @throws Exception 解析失败时抛出
     */
    public static void parse() throws Exception {
        DataCache cache = DataCache.getInstance();
        String jsonData = cache.getJsonData();
        if (jsonData == null) {
            cache.clear();
            return;
        }

        // 1. 内置地图统一为 v2，Gson 直接反序列化，不再做 v1→v2 / v2→v1 的结构转换。
        MetroData data = GSON.fromJson(jsonData, MetroData.class);
        if (data == null || data.stations == null || data.stations.isEmpty()
                || data.lines == null || data.lines.isEmpty()) {
            throw new IllegalArgumentException("地图必须包含站点和线路");
        }
        cache.setMetroData(data);

        // 2. 基础运营参数：缺省值保证旧格式地图也能参与时间计算。
        String keyCity = data.keyCity != null ? data.keyCity : "未知";
        cache.setKeyCity(keyCity);
        if (data.operationParams != null) {
            cache.setAvgTransferTime(data.operationParams.innerTransferTime);
            cache.setAvgStopTime(data.operationParams.dwellTime);
            cache.setOutStationTransferTime(data.operationParams.outStationTransferTime);
            cache.setAvgEntryTime(data.operationParams.entryTime);
        } else {
            cache.setAvgTransferTime(120.0);
            cache.setAvgStopTime(45.0);
            cache.setOutStationTransferTime(300.0);
            cache.setAvgEntryTime(120.0);
        }

        // 3. 解析站点相关：先建立坐标和状态索引，后续图构建与页面查询都复用这些表。
        Map<String, double[]> stationCoords = new HashMap<>();
        Map<String, Station> stationIndex = new HashMap<>();
        Map<String, Map<String, String>> stationLineStatus = new HashMap<>();
        parseStations(data.stations, stationCoords, stationIndex, stationLineStatus);
        cache.setStationCoords(stationCoords);
        cache.setStationIndex(stationIndex);
        cache.setStationLineStatusMap(stationLineStatus);

        // 换乘规则在 v2 里是根级 transfers，直接展开为站点索引，不再依赖站内内联结构。
        Map<String, Map<String, String>> transferStatus = new HashMap<>();
        Map<String, Double> specialTransferTimeMap = new HashMap<>();
        parseTransfers(data, transferStatus, specialTransferTimeMap);
        cache.setTransferStatusMap(transferStatus);
        cache.setSpecialTransferTimeMap(specialTransferTimeMap);

        // 4. 解析线路相关：方向键是路径图的主键，同时保存线路级和方向级属性。
        Map<String, List<String>> dirStations = new HashMap<>();
        Map<String, String> lineNameMap = new HashMap<>();
        Map<String, String> lineColorMap = new HashMap<>();
        Map<String, String> lineCityMap = new HashMap<>();
        Map<String, Boolean> hasLoopMap = new HashMap<>();
        Map<String, Double> lineTotalLengthMap = new HashMap<>();
        Map<String, Boolean> lineSpecialMap = new HashMap<>();
        Map<String, String> lineFareSystemMap = new HashMap<>();
        Map<String, Boolean> lineHasFastMap = new HashMap<>();
        Map<String, Integer> lineMaxSpeedMap = new HashMap<>();
        Map<String, String> dirDirectionTypeMap = new HashMap<>();
        Map<String, Boolean> dirFutureMap = new HashMap<>();
        Map<String, Double> lineBrakeMap = new HashMap<>();
        Map<String, Double> stationStopTimeMap = new HashMap<>();
        Map<String, String> lineFormationMap = new HashMap<>();
        Map<String, Double> linePowerKwMap = new HashMap<>();
        Map<String, Double> lineTotalLengthWithoutFutureMap = new HashMap<>();
        Map<String, Boolean> hasFutureMap = new HashMap<>();
        Map<String, Boolean> lineAllFutureMap = new HashMap<>();
        Map<String, Boolean> dirLoopMap = new HashMap<>();

        if (data.lines != null) {
            parseLines(data.lines, keyCity, dirStations, lineNameMap, lineColorMap,
                    lineCityMap, hasLoopMap, lineTotalLengthMap, lineSpecialMap,
                    lineHasFastMap, lineMaxSpeedMap, dirDirectionTypeMap,
                    dirFutureMap, lineBrakeMap, stationStopTimeMap, lineFormationMap, linePowerKwMap,
                    lineTotalLengthWithoutFutureMap, hasFutureMap, lineAllFutureMap, dirLoopMap,
                    lineFareSystemMap);
        }

        // 5. 限速规则：把 JSON DTO 转成运行时模型，避免算法层依赖 Gson 映射类。
        if (data.speedLimits != null) {
            List<com.rabbitc.subway.data.parse.SpeedLimit> speedLimits = new ArrayList<>();
            for (SpeedLimit sl : data.speedLimits) {
                com.rabbitc.subway.data.parse.SpeedLimit cacheSl = new com.rabbitc.subway.data.parse.SpeedLimit();
                cacheSl.directionKey = sl.directionKey;
                cacheSl.fromStation = sl.fromStation;
                cacheSl.toStation = sl.toStation;
                cacheSl.speedKmh = sl.speedKmh;
                speedLimits.add(cacheSl);
            }
            cache.setSpeedLimits(speedLimits);
        }

        // 6. 存入线路与基础属性到缓存；完成后 MetroGraph 才能安全构建索引。
        cache.setStationStopTimeMap(stationStopTimeMap);
        cache.setDirDirectionTypeMap(dirDirectionTypeMap);
        cache.setDirStations(dirStations);
        cache.setLineNameMap(lineNameMap);
        cache.setLineColorMap(lineColorMap);
        cache.setLineCityMap(lineCityMap);
        cache.setHasLoopMap(hasLoopMap);
        cache.setLineTotalLengthMap(lineTotalLengthMap);
        cache.setLineSpecialMap(lineSpecialMap);
        cache.setLineFareSystemMap(lineFareSystemMap);
        cache.setLineHasFastMap(lineHasFastMap);
        cache.setLineMaxSpeedMap(lineMaxSpeedMap);
        cache.setLineBrakeMap(lineBrakeMap);
        cache.setLineFormationMap(lineFormationMap);
        cache.setLinePowerKwMap(linePowerKwMap);
        cache.setDirFutureMap(dirFutureMap);
        cache.setAllFutureMap(lineAllFutureMap);
        cache.setDirLoopMap(dirLoopMap);

        // 7. 计算分段运营：通过连通分量识别同一线路中的不连续区段。
        Map<String, Boolean> lineSegmentedMap = new HashMap<>();
        for (String lineId : lineNameMap.keySet()) {
            lineSegmentedMap.put(lineId, isLineSegmented(lineId, dirStations));
        }
        cache.setLineSegmentedMap(lineSegmentedMap);

        // 8. 版本信息
        cache.setVersion(data.version != null ? data.version : "未知");
        cache.setUpdateDate(data.updateDate != null ? data.updateDate : "未知");

        // 9. 票价解析：普通分段、线性延伸和特殊线路规则统一交给缓存保存。
        parsePrice(data.price, cache);

        Map<String, String> directionIdMap = buildDirectionIdMap(data.lines);

        // 10. 拥挤规则 (crowd_rules)：保留原始时段和倍率，查询时再按出发时间匹配。
        if (data.crowdRules != null) {
            List<com.rabbitc.subway.data.parse.CrowdRule> rules = new ArrayList<>();
            for (CrowdRule cr : data.crowdRules) {
                String directionKey = directionIdMap.getOrDefault(cr.id, cr.directionKey);
                if (cr.periods != null) {
                    for (CrowdRule.CrowdPeriod period : cr.periods) {
                        com.rabbitc.subway.data.parse.CrowdRule rule = new com.rabbitc.subway.data.parse.CrowdRule();
                        rule.directionKey = directionKey;
                        rule.startTime = period.from;
                        rule.endTime = period.to;
                        rule.factor = period.factor;
                        rule.days = period.days;
                        rules.add(rule);
                    }
                } else {
                    com.rabbitc.subway.data.parse.CrowdRule rule = new com.rabbitc.subway.data.parse.CrowdRule();
                    rule.directionKey = directionKey;
                    rule.startTime = cr.startTime;
                    rule.endTime = cr.endTime;
                    rule.factor = cr.factor;
                    rule.days = cr.days;
                    rules.add(rule);
                }
            }
            cache.setCrowdRules(rules);
        }

        // 11. 行车间隔 (headway_rules)：用于估算站台候车时间。
        if (data.headwayRules != null) {
            List<com.rabbitc.subway.data.parse.HeadwayRule> rules = new ArrayList<>();
            for (HeadwayRule hr : data.headwayRules) {
                if (hr.periods != null) {
                    for (HeadwayRule.HeadwayPeriod period : hr.periods) {
                        com.rabbitc.subway.data.parse.HeadwayRule rule = new com.rabbitc.subway.data.parse.HeadwayRule();
                        rule.lineId = hr.id != null ? hr.id : hr.lineId;
                        rule.startTime = period.from;
                        rule.endTime = period.to;
                        rule.intervalSeconds = period.seconds;
                        rule.days = period.days;
                        rules.add(rule);
                    }
                } else {
                    com.rabbitc.subway.data.parse.HeadwayRule rule = new com.rabbitc.subway.data.parse.HeadwayRule();
                    rule.lineId = hr.lineId != null ? hr.lineId : hr.id;
                    rule.startTime = hr.startTime;
                    rule.endTime = hr.endTime;
                    rule.intervalSeconds = hr.intervalSeconds;
                    rule.days = hr.days;
                    rules.add(rule);
                }
            }
            cache.setHeadwayRules(rules);
        }

        // 12. 运营时间 (open_times)：路径算法据此跳过未营业线路。
        if (data.openTimes != null) {
            List<com.rabbitc.subway.data.parse.OpenTimeRule> openTimes = new ArrayList<>();
            for (OpenTimeRule ot : data.openTimes) {
                com.rabbitc.subway.data.parse.OpenTimeRule rule = new com.rabbitc.subway.data.parse.OpenTimeRule();
                rule.lineId = ot.lineId;
                rule.startTime = ot.startTime;
                rule.endTime = ot.endTime;
                rule.days = ot.days == null ? null : Collections.singletonList(ot.days);
                openTimes.add(rule);
            }
            cache.setOpenTimes(openTimes);
        }

        // 13. 虚拟换乘 (virtual_transfers)：把站外或跨站换乘映射为图上的额外边。
        if (data.virtualTransfers != null) {
            List<com.rabbitc.subway.data.parse.VirtualTransfer> virtualTransfers = new ArrayList<>();
            for (VirtualTransfer vt : data.virtualTransfers) {
                com.rabbitc.subway.data.parse.VirtualTransfer cacheVt = new com.rabbitc.subway.data.parse.VirtualTransfer();
                cacheVt.stationA = vt.stationA;
                cacheVt.stationB = vt.stationB;
                cacheVt.timeMinutes = vt.timeMinutes;
                cacheVt.securityCheck = vt.securityCheck;
                cacheVt.viaDirections = vt.viaDirections;
                cacheVt.futureRemoved = vt.futureRemoved != null && vt.futureRemoved;
                virtualTransfers.add(cacheVt);
            }
            cache.setVirtualTransfers(virtualTransfers);
        }

        // 14. 设置其他信息
        cache.setHasFutureMap(hasFutureMap);
        cache.setLineTotalLengthMapWithoutFuture(lineTotalLengthWithoutFutureMap);

        // 15. 标记缓存有效
        cache.setCacheValid(true);
    }

    // ======================== Gson 对象转 DataCache 核心转换 ========================

    /**
     * 构建方向id地图。
     *
     * @param lines 线路 参数
     * @return 映射结果
     */
    private static Map<String, String> buildDirectionIdMap(Map<String, Line> lines) {
        Map<String, String> result = new HashMap<>();
        if (lines == null) return result;
        for (Map.Entry<String, Line> entry : lines.entrySet()) {
            if (entry.getValue().direction == null) continue;
            for (Direction direction : entry.getValue().direction) {
                if (direction.id != null && direction.start != null && direction.end != null) {
                    result.put(direction.id, GraphKeyUtils.makeDirKey(entry.getKey(), direction.start, direction.end));
                }
            }
        }
        return result;
    }

    /**
     * 解析 v2 站点数组，填充站点坐标表、站点线路状态与站点索引。
     * 站点身份来自条目自带的 name 字段，不再由外层对象键提供。
     *
     * @param stations          v2 站点数组
     * @param stationCoords     输出：站点坐标表（站点名 → [经度, 纬度]）
     * @param stationIndex      输出：站点对象索引
     * @param stationLineStatus 输出：站点线路状态表（站点名 → (线路ID → 状态)）
     */
    private static void parseStations(List<Station> stations,
                                      Map<String, double[]> stationCoords,
                                      Map<String, Station> stationIndex,
                                      Map<String, Map<String, String>> stationLineStatus) {
        for (Station st : stations) {
            if (st == null || st.name == null || st.name.isEmpty()) continue;
            String name = st.name;
            stationIndex.putIfAbsent(name, st);
            stationLineStatus.putIfAbsent(name, new HashMap<>());
            stationCoords.put(name, new double[]{st.lon, st.lat});

            if (st.lines != null) {
                Map<String, String> lineStatusMap = new HashMap<>();
                for (StationLine sl : st.lines) {
                    if (sl == null || sl.id == null) continue;
                    lineStatusMap.put(sl.id, sl.status != null ? sl.status : "operating");
                }
                stationLineStatus.put(name, lineStatusMap);
            }
        }
    }

    /**
     * 把 v2 根级 transfers 展开成运行时换乘索引。状态取 transfer_types 的 status
     * （缺省用类型 id），耗时取规则自带 time，缺省回落到换乘类型的 time；
     * 特殊耗时同时登记正反两个方向。
     */
    private static void parseTransfers(MetroData data,
                                       Map<String, Map<String, String>> transferStatus,
                                       Map<String, Double> specialTransferTimeMap) {
        if (data.transfers == null) return;
        Map<String, TransferType> types = new HashMap<>();
        if (data.transferTypes != null) {
            for (TransferType type : data.transferTypes) {
                if (type != null && type.id != null) types.put(type.id, type);
            }
        }
        for (TransferRule tr : data.transfers) {
            if (tr == null || tr.station == null) continue;
            TransferType type = types.get(tr.type);
            String status = (type != null && type.status != null) ? type.status : tr.type;
            if (status == null) status = "OPERATING";
            String key = tr.from + "|" + tr.to;
            transferStatus.computeIfAbsent(tr.station, k -> new HashMap<>())
                    .put(key, status.toLowerCase(Locale.ROOT));

            double time = tr.time > 0 ? tr.time : (type != null ? type.time : 0);
            if (time > 0) {
                specialTransferTimeMap.put(tr.station + "|" + key, time);
                specialTransferTimeMap.put(tr.station + "|" + tr.to + "|" + tr.from, time);
            }
        }
    }

    /**
     * 解析线路数据，填充方向站点列表、线路属性表以及方向级属性表。
     *
     * <p>遍历每条线路的所有方向，提取以下信息：</p>
     * <ul>
     *   <li>方向站点列表（方向键 → 站点名列表）</li>
     *   <li>线路级属性：名称、颜色、城市、环线、快车、最大速度等</li>
     *   <li>方向级属性：方向类型、未来标记、环线标记等</li>
     *   <li>线路距离：通过去重边计算总长度（含/不含未来方向）</li>
     * </ul>
     *
     * @param lines                          JSON 解析出的线路集合（线路ID → Line）
     * @param keyCity                        默认城市（key_city）
     * @param dirStations                    输出：方向站点表（方向键 → 站点名列表）
     * @param lineNameMap                    输出：线路显示名称表（线路ID → 名称）
     * @param lineColorMap                   输出：线路颜色���（线路ID → #RRGGBB）
     * @param lineCityMap                    输出：线路所属城市表（线路ID → 城市名）
     * @param hasLoopMap                     输出：线路是否有环线（线路ID → boolean）
     * @param lineTotalLengthMap             输出：线路总长度表（线路ID → 公里数）
     * @param lineSpecialMap                 输出：线路是否为特殊线路（线路ID → boolean）
     * @param lineHasFastMap                 输出：线路是否有快车（线路ID → boolean）
     * @param lineMaxSpeedMap                输出：线路最高速度表（线路ID → km/h）
     * @param dirDirectionTypeMap            输出：方向类型表（方向键 → 类型字符串）
     * @param dirFutureMap                   输出：方向未来状态表（方向键 → isFuture）
     * @param lineBrakeMap                   输出：线路制动加速度表（线路ID → m/s²）
     * @param stationStopTimeMap             输出：站点停站时间表（站点名|方向键 → 秒）
     * @param lineFormationMap               输出：线路编组表（线路ID → 编组类型如"6B"）
     * @param linePowerKwMap                 输出：线路功率表（线路ID → kW）
     * @param lineTotalLengthWithoutFutureMap 输出：不含未来站点的线路长度表（线路ID → 公里数）
     * @param hasFutureMap                   输出：线路是否包含未来方向（线路ID → boolean）
     * @param lineAllFutureMap               输出：线路是否全为未来方向（线路ID → boolean）
     * @param dirLoopMap                     输出：方向环线标记（方向键 → isLoop）
     */
    private static void parseLines(Map<String, Line> lines, String keyCity,
                                   Map<String, List<String>> dirStations,
                                   Map<String, String> lineNameMap,
                                   Map<String, String> lineColorMap,
                                   Map<String, String> lineCityMap,
                                   Map<String, Boolean> hasLoopMap,
                                   Map<String, Double> lineTotalLengthMap,
                                   Map<String, Boolean> lineSpecialMap,
                                   Map<String, Boolean> lineHasFastMap,
                                   Map<String, Integer> lineMaxSpeedMap,
                                   Map<String, String> dirDirectionTypeMap,
                                   Map<String, Boolean> dirFutureMap,
                                   Map<String, Double> lineBrakeMap,
                                   Map<String, Double> stationStopTimeMap,
                                   Map<String, String> lineFormationMap,
                                   Map<String, Double> linePowerKwMap,
                                   Map<String, Double> lineTotalLengthWithoutFutureMap,
                                   Map<String, Boolean> hasFutureMap,
                                   Map<String, Boolean> lineAllFutureMap,
                                   Map<String, Boolean> dirLoopMap,
                                   Map<String, String> lineFareSystemMap) {
        for (Map.Entry<String, Line> lineEntry : lines.entrySet()) {
            String lineId = lineEntry.getKey();
            Line line = lineEntry.getValue();
            boolean allFuture = true;

            // 性能参数
            if (line.powerKw > 0) linePowerKwMap.put(lineId, line.powerKw);
            if (line.brake > 0) lineBrakeMap.put(lineId, line.brake);

            String city = line.city != null ? line.city : keyCity;
            String baseName = TextMatchUtils.cleanLineDisplayName(
                    line.name != null ? line.name : lineId);
            String color = line.color != null ? line.color : "#999999";
            if (!color.startsWith("#")) color = "#" + color;
            // 客场城市的线路加城市前缀便于区分；但数据里的 name 若已自带城市名
            // （如「东莞1号线」），再拼就会变成「东莞东莞1号线」，所以先判一次。
            String displayName = (city.equals(keyCity) || baseName.startsWith(city))
                    ? baseName : city + baseName;

            lineMaxSpeedMap.put(lineId, line.maxspeed);
            lineNameMap.put(lineId, displayName);
            lineColorMap.put(lineId, color);
            lineCityMap.put(lineId, city);

            lineSpecialMap.put(lineId, line.special);
            // 计价系统：缺省 metro（根级阶梯），城际/市域/有轨电车各自一套，互不合并
            lineFareSystemMap.put(lineId,
                    (line.fareSystem == null || line.fareSystem.isEmpty()) ? "metro" : line.fareSystem);
            if (line.formation != null && !line.formation.isEmpty()) {
                lineFormationMap.put(lineId, String.join(" / ", line.formation));
            }

            // ---- 方向遍历 & 长度计算合并 ----
            if (line.direction != null) {
                boolean hasLoop = false;
                boolean hasFast = false;
                boolean hasFuture = false;

                // 用于去重边（总长度 & 不含未来方向长度）
                Set<String> edgeSetAll = new HashSet<>();
                Set<String> edgeSetWithoutFuture = new HashSet<>();
                double totalLengthAll = 0.0;
                double totalLengthWithoutFuture = 0.0;

                for (Direction dir : line.direction) {
                    if (dir.isFast) {
                        hasFast = true;
                        continue; // 快车不计入长度
                    }

                    String start = dir.start;
                    String end = dir.end;
                    if (start == null || start.isEmpty() || end == null || end.isEmpty()) {
                        continue;
                    }
                    String dirKey = GraphKeyUtils.makeDirKey(lineId, start, end);

                    // 未来标记
                    if (dir.isFuture) hasFuture = true;
                    else allFuture = false;
                    dirFutureMap.put(dirKey, dir.isFuture);

                    if (dir.isLoop) {
                        hasLoop = true;
                        dirLoopMap.put(dirKey, true);
                        if (dir.directionType != null && !dir.directionType.isEmpty()) {
                            dirDirectionTypeMap.put(dirKey, dir.directionType);
                        }
                    } else {
                        dirLoopMap.put(dirKey, false);
                    }

                    // 站点列表 & 停站时间 & 距离累加
                    List<String> stationNames = new ArrayList<>();
                    if (dir.station != null) {
                        int size = dir.station.size();
                        for (int i = 0; i < size; i++) {
                            DirectionStation ds = dir.station.get(i);
                            String name = ds.name;
                            stationNames.add(name);
                            if (ds.dwellTime != null && ds.dwellTime > 0) {
                                stationStopTimeMap.put(name + "|" + dirKey, ds.dwellTime);
                            }

                            // 计算边长（去重）
                            if (i < size - 1) {
                                String nextName = dir.station.get(i + 1).name;
                                double dist = ds.next != null ? ds.next : 0.0;
                                String key = name.compareTo(nextName) < 0 ?
                                        name + "|" + nextName : nextName + "|" + name;
                                // 未来视图不含「将撤销」方向，所以这类方向只进「现在」里程
                                if (!dir.isFutureRemoved && edgeSetAll.add(key)) {
                                    totalLengthAll += dist;
                                }
                                if (!dir.isFuture && edgeSetWithoutFuture.add(key)) {
                                    totalLengthWithoutFuture += dist;
                                }
                            } else if (dir.isLoop) {
                                // 环线闭合边
                                String firstName = dir.station.get(0).name;
                                double dist = ds.next != null ? ds.next : 0.0;
                                String key = name.compareTo(firstName) < 0 ?
                                        name + "|" + firstName : firstName + "|" + name;
                                if (!dir.isFutureRemoved && edgeSetAll.add(key)) {
                                    totalLengthAll += dist;
                                }
                                if (!dir.isFuture && edgeSetWithoutFuture.add(key)) {
                                    totalLengthWithoutFuture += dist;
                                }
                            }
                        }
                    }
                    dirStations.put(dirKey, stationNames);
                }

                // 线路级属性
                hasLoopMap.put(lineId, hasLoop);
                lineHasFastMap.put(lineId, hasFast);
                lineAllFutureMap.put(lineId, allFuture);

                // 存储长度结果
                lineTotalLengthMap.put(lineId, totalLengthAll);
                lineTotalLengthWithoutFutureMap.put(lineId, totalLengthWithoutFuture);
                hasFutureMap.put(lineId, hasFuture);
            }
        }
    }

    // ======================== 业务计算：分段运营判断 ========================

    /**
     * 判断线路是否为分段运营（即线路的站点组成多个不连通的连通分量）。
     *
     * <p>通过构建邻接表并运行 BFS 连通分量检测来实现。
     * 若存在超过一个连通分量，则该线路为分段运营。</p>
     *
     * @param lineId       线路ID
     * @param dirStations  ���有方向的站点列表
     * @return {@code true} 如果线路存在多个不连通的运营区段
     */
    private static boolean isLineSegmented(String lineId, Map<String, List<String>> dirStations) {
        Map<String, Set<String>> adj = new HashMap<>();

        for (Map.Entry<String, List<String>> entry : dirStations.entrySet()) {
            String dirKey = entry.getKey();
            String[] parts = GraphKeyUtils.parseDirKey(dirKey);
            if (parts.length < 3) continue;
            if (!StationUtils.isFutureDirection(dirKey)) continue;
            if (!parts[0].equals(lineId)) continue;

            List<String> stations = entry.getValue();
            for (int i = 0; i < stations.size() - 1; i++) {
                String a = stations.get(i);
                String b = stations.get(i + 1);
                adj.computeIfAbsent(a, k -> new HashSet<>()).add(b);
                adj.computeIfAbsent(b, k -> new HashSet<>()).add(a);
            }

            // 环线闭合边
            String start = parts[1];
            String end = parts[2];
            if (start.equals(end) && stations.size() > 1) {
                String first = stations.get(0);
                String last = stations.get(stations.size() - 1);
                adj.computeIfAbsent(first, k -> new HashSet<>()).add(last);
                adj.computeIfAbsent(last, k -> new HashSet<>()).add(first);
            }
        }

        if (adj.isEmpty()) return false;

        Set<String> visited = new HashSet<>();
        int components = 0;
        for (String station : adj.keySet()) {
            if (!visited.contains(station)) {
                components++;
                if (components > 1) return true;
                Stack<String> stack = new Stack<>();
                stack.push(station);
                visited.add(station);
                while (!stack.isEmpty()) {
                    String cur = stack.pop();
                    for (String neighbor : adj.getOrDefault(cur, Collections.emptySet())) {
                        if (!visited.contains(neighbor)) {
                            visited.add(neighbor);
                            stack.push(neighbor);
                        }
                    }
                }
            }
        }
        return false;
    }

    // ======================== 票价解析 ========================

    /**
     * 解析票价数据并填充缓存。
     *
     * <p>处理票价体系中的四个核心部分：</p>
     * <ul>
     *   <li><b>计价类型</b>（pricingType）：如 "distance" 按里程计价</li>
     *   <li><b>阶梯区间</b>（segments）：里程范围与对应的票价</li>
     *   <li><b>线性扩展</b>（linearExtension）：超出阶梯上限后的线性计价规则</li>
     *   <li><b>特殊线路规则</b>（specialLines）：特定线路的附加费或独立计价规则</li>
     * </ul>
     * <p>还会设置票价封顶（fareCap）和默认票价（defaultFare）。</p>
     *
     * @param price JSON 解析出的票价对象（可为 null）
     * @param cache 全局数据缓存实例
     */
    private static void parsePrice(Price price, DataCache cache) {        if (price == null) {
            cache.setFareSegments(null);
            cache.setSpecialLineRules(null);
            cache.setDefaultFare(null);
            return;
        }

        cache.setPricingType(price.pricingType != null ? price.pricingType : "distance");

        // 阶梯区间
        if (price.segments != null) {
            List<com.rabbitc.subway.data.parse.FareSegment> segments = new ArrayList<>();
            for (FareSegment fs : price.segments) {
                com.rabbitc.subway.data.parse.FareSegment cacheFs = new com.rabbitc.subway.data.parse.FareSegment();
                cacheFs.rangeStart = fs.rangeStart;
                cacheFs.rangeEnd = fs.rangeEnd;
                cacheFs.fare = fs.fare;
                segments.add(cacheFs);
            }
            cache.setFareSegments(segments);
        }

        // 线性扩展
        if (price.linearExtension != null) {
            com.rabbitc.subway.data.parse.LinearExtension le = new com.rabbitc.subway.data.parse.LinearExtension();
            le.threshold = price.linearExtension.threshold;
            le.baseFare = price.linearExtension.baseFare;
            le.ratePerKm = price.linearExtension.ratePerKm;
            cache.setLinearExtension(le);
        }

        // 特殊线路规则
        if (price.specialLines != null) {
            List<com.rabbitc.subway.data.parse.SpecialLineRule> rules = new ArrayList<>();
            for (SpecialLineRule sp : price.specialLines) {
                com.rabbitc.subway.data.parse.SpecialLineRule rule = new com.rabbitc.subway.data.parse.SpecialLineRule();
                rule.lineId = sp.line;
                rule.useLines = sp.line == null ? null : Collections.singletonList(sp.line);
                rule.all = sp.all ? sp.fare : null;
                rule.defaultFare = sp.all ? sp.fare : null;
                if (sp.segment != null) {
                    rule.surcharge = new ArrayList<>();
                    com.rabbitc.subway.data.parse.Surcharge surcharge = new com.rabbitc.subway.data.parse.Surcharge();
                    surcharge.node_a = sp.segment.from;
                    surcharge.node_b = sp.segment.to;
                    surcharge.price = sp.fare;
                    rule.surcharge.add(surcharge);
                }
                rules.add(rule);
            }
            cache.setSpecialLineRules(rules);
        }

        cache.setFareCap(price.fareCap);
        cache.setDefaultFare(price.defaultFare);

        // ---- 计价系统 ----
        // metro 永远存在，直接继承根级 price.segments / linearExtension；
        // 其余系统来自 price.systems。跨系统默认不合并（各自收起步价）。
        Map<String, com.rabbitc.subway.data.parse.FareSystemRule> systems = new LinkedHashMap<>();
        com.rabbitc.subway.data.parse.FareSystemRule metro =
                new com.rabbitc.subway.data.parse.FareSystemRule();
        metro.id = "metro";
        metro.name = "城市轨道交通";
        metro.mode = "ladder";
        metro.inherited = true;
        metro.combine = true;
        metro.defaultFare = price.defaultFare;
        metro.note = "按里程阶梯计价，全网合并计费";
        systems.put("metro", metro);
        if (price.systems != null) {
            for (com.rabbitc.subway.data.json.FareSystem fs : price.systems) {
                if (fs == null || fs.id == null || fs.id.isEmpty()) continue;
                if ("metro".equals(fs.id)) continue;   // metro 以根级为准
                com.rabbitc.subway.data.parse.FareSystemRule rule =
                        new com.rabbitc.subway.data.parse.FareSystemRule();
                rule.id = fs.id;
                rule.name = fs.name != null ? fs.name : fs.id;
                rule.mode = fs.mode != null ? fs.mode : "ladder";
                rule.baseFare = fs.baseFare;
                rule.ratePerKm = fs.ratePerKm;
                rule.minFare = fs.minFare;
                rule.roundTo = fs.roundTo;
                rule.combine = fs.combine == null || fs.combine;
                rule.defaultFare = fs.defaultFare;
                rule.note = fs.note;
                if (fs.segments != null) {
                    List<com.rabbitc.subway.data.parse.FareSegment> segs = new ArrayList<>();
                    for (FareSegment fseg : fs.segments) {
                        com.rabbitc.subway.data.parse.FareSegment cf =
                                new com.rabbitc.subway.data.parse.FareSegment();
                        cf.rangeStart = fseg.rangeStart;
                        cf.rangeEnd = fseg.rangeEnd;
                        cf.fare = fseg.fare;
                        segs.add(cf);
                    }
                    rule.segments = segs;
                }
                // 阶梯尾端之后的线性延伸：北京市郊铁路「32 公里以上每公里 0.05 元」。
                // 漏拷会导致超过 32 公里后票价被截在尾部阶梯（6 元）不再增长。
                if (fs.linearExtension != null) {
                    com.rabbitc.subway.data.parse.LinearExtension le =
                            new com.rabbitc.subway.data.parse.LinearExtension();
                    le.threshold = fs.linearExtension.threshold;
                    le.baseFare = fs.linearExtension.baseFare;
                    le.ratePerKm = fs.linearExtension.ratePerKm;
                    rule.linearExtension = le;
                }
                systems.put(rule.id, rule);
            }
        }
        cache.setFareSystems(systems);
        cache.setMergeAcrossSystems(Boolean.TRUE.equals(price.mergeAcrossSystems));
    }

}
