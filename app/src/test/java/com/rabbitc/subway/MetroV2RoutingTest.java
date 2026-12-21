package com.rabbitc.subway;

import com.rabbitc.subway.algorithm.MetroGraph;
import com.rabbitc.subway.algorithm.FareCalculator;
import com.rabbitc.subway.algorithm.TimeCalculator;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DataParser;
import com.rabbitc.subway.data.PathResult;
import com.rabbitc.subway.data.RouteSegment;
import com.rabbitc.subway.data.SearchWeight;
import com.rabbitc.subway.data.MetroV2;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.StationUtils;

import org.junit.After;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 单元测试：MetroV2RoutingTest。
 */
public class MetroV2RoutingTest {
    private final DataCache cache = DataCache.getInstance();

    /**
     * 清空内存与磁盘缓存。
     */
    @After
    public void clearCache() {
        cache.clear();
    }

    /**
     * v1地图是否rejected。
     */
    @Test(expected = com.google.gson.JsonParseException.class)
    public void v1MapIsRejected() {
        MetroV2.INSTANCE.parse("{\"stations\":{\"A\":{}},\"lines\":{}}");
    }

    /**
     * 为空documentcannot替换激活地图。
     */
    @Test(expected = IllegalArgumentException.class)
    public void emptyDocumentCannotReplaceActiveMap() throws Exception {
        cache.setJsonData("{\"stations\":[],\"lines\":{}}");
        DataParser.parse();
    }

    /**
     * measuredrundwell与换乘reach路线calculations。
     */
    @Test
    public void measuredRunDwellAndTransferReachRouteCalculations() throws Exception {
        cache.setJsonData("{"
                + "\"key_city\":\"测试\","
                + "\"operation_params\":{\"entry_time\":0,\"dwell_time\":30},"
                + "\"stations\":[{\"name\":\"A\"},{\"name\":\"B\"},{\"name\":\"C\"}],"
                + "\"lines\":{"
                + "\"L1\":{\"direction\":[{\"start\":\"A\",\"end\":\"B\",\"station\":["
                + "{\"name\":\"A\",\"next\":1.2,\"dwell_time\":19,\"run_time_seconds\":83.5},{\"name\":\"B\"}]}]},"
                + "\"L2\":{\"direction\":[{\"start\":\"B\",\"end\":\"C\",\"station\":["
                + "{\"name\":\"B\",\"next\":1},{\"name\":\"C\"}]}]}},"
                + "\"transfers\":[{\"type\":\"OPERATING\",\"station\":\"B\",\"from\":\"L1\",\"to\":\"L2\",\"time\":47.5}]}");
        DataParser.parse();
        assertEquals(2.0, FareCalculator.calcBaseFare(1.2), 0.001);
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());

        String first = GraphKeyUtils.makeDirKey("L1", "A", "B");
        String second = GraphKeyUtils.makeDirKey("L2", "B", "C");
        assertEquals(1.2, graph.getDistanceInDirection(first, "A", "B"), 0.001);
        assertEquals(83.5, graph.computeRunTime(1.2, 80, "L1", first, "A", "B"), 0.001);
        assertEquals(19.0, cache.getStationStopTimeMap().get("A|" + first), 0.001);
        assertEquals(47.5, StationUtils.getTransferTime("B", first, second), 0.001);
        assertTrue(graph.computeRunTime(1.2, 80, "L1", first, "B", "A") != 83.5);

        long now = 1_700_000_000_000L;
        List<String> path = List.of(first + "|A", first + "|B");
        double wait = TimeCalculator.computeTransferWaitTime(first, now, cache);
        double total = TimeCalculator.computeTotalTime(
                path, graph, new SearchWeight(0, 0, 0, 1, 0), now);
        assertEquals(83.5 + 19 + wait, total, 0.001);
    }

    /**
     * same线路branch换乘是否passable与notcounted。
     */
    @Test
    public void sameLineBranchTransferIsPassableAndNotCounted() throws Exception {
        cache.setJsonData("{"
                + "\"key_city\":\"测试\","
                + "\"operation_params\":{\"entry_time\":0,\"dwell_time\":0},"
                + "\"stations\":[{\"name\":\"A\"},{\"name\":\"B\"},{\"name\":\"C\"}],"
                + "\"lines\":{\"L1\":{\"direction\":["
                + "{\"start\":\"A\",\"end\":\"B\",\"station\":[{\"name\":\"A\",\"next\":1},{\"name\":\"B\"}]},"
                + "{\"start\":\"B\",\"end\":\"A\",\"station\":[{\"name\":\"B\",\"next\":1},{\"name\":\"A\"}]},"
                + "{\"start\":\"C\",\"end\":\"B\",\"station\":[{\"name\":\"C\",\"next\":1},{\"name\":\"B\"}]},"
                + "{\"start\":\"B\",\"end\":\"C\",\"station\":[{\"name\":\"B\",\"next\":1},{\"name\":\"C\"}]}"
                + "]}}}");
        DataParser.parse();
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());

        PathResult result = graph.findTransferPath(
                "A", "C", new SearchWeight(1, 0.5, 0, 0.01, 0.1, 0));
        assertTrue(result.path.contains(GraphKeyUtils.makeDirKey("L1", "A", "B") + "|A"));
        assertTrue(result.path.contains(GraphKeyUtils.makeDirKey("L1", "B", "C") + "|C"));
        assertEquals(0, result.transfers);
    }

    /**
     * 站点link数组是否parsednatively。
     */
    @Test
    public void stationLinkArrayIsParsedNatively() throws Exception {
        cache.setJsonData("{"
                + "\"key_city\":\"测试\","
                + "\"operation_params\":{\"entry_time\":0,\"dwell_time\":0},"
                + "\"stations\":[{\"name\":\"A\",\"lon\":0,\"lat\":0,"
                + "\"link\":[\"https://baike.baidu.com/item/A%E7%AB%99\"]}],"
                + "\"lines\":{\"L1\":{\"direction\":[{\"start\":\"A\",\"end\":\"B\",\"station\":["
                + "{\"name\":\"A\",\"next\":1},{\"name\":\"B\"}]}]}}}");
        DataParser.parse();
        var station = cache.getStationIndex().get("A");
        assertEquals(1, station.link.size());
        assertEquals("https://baike.baidu.com/item/A%E7%AB%99", station.link.get(0));
    }

    /**
     * missingterminal距离falls返回转为reverse方向。
     */
    @Test
    public void missingTerminalDistanceFallsBackToReverseDirection() throws Exception {
        // 正向 B→D 漏写 next，反向 D→B 有距离；两个方向都必须可达，否则正反查询不对称。
        cache.setJsonData("{"
                + "\"key_city\":\"测试\","
                + "\"operation_params\":{\"entry_time\":0,\"dwell_time\":0},"
                + "\"stations\":[{\"name\":\"A\"},{\"name\":\"B\"},{\"name\":\"D\"}],"
                + "\"lines\":{\"L1\":{\"direction\":["
                + "{\"start\":\"A\",\"end\":\"D\",\"station\":["
                + "{\"name\":\"A\",\"next\":1},{\"name\":\"B\"},{\"name\":\"D\"}]},"
                + "{\"start\":\"D\",\"end\":\"A\",\"station\":["
                + "{\"name\":\"D\",\"next\":1},{\"name\":\"B\",\"next\":1},{\"name\":\"A\"}]}"
                + "]}}}");
        DataParser.parse();
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());

        SearchWeight weight = new SearchWeight(1, 0.5, 0, 0.01, 0.1, 0);
        long fixedTime = 1_700_000_000_000L;
        PathResult forward = graph.findTransferPath("A", "D", weight, fixedTime);
        PathResult reverse = graph.findTransferPath("D", "A", weight, fixedTime);

        assertTrue(forward.path.contains(GraphKeyUtils.makeDirKey("L1", "A", "D") + "|D"));
        assertTrue(reverse.path.contains(GraphKeyUtils.makeDirKey("L1", "D", "A") + "|A"));
        assertEquals(0, forward.transfers);
        assertEquals(0, reverse.transfers);
    }

    /**
     * 环线方向类型ignorecaseshowsinnerouter。
     */
    @Test
    public void loopDirectionTypeIgnoreCaseShowsInnerOuter() throws Exception {
        cache.setJsonData("{"
                + "\"key_city\":\"测试\","
                + "\"operation_params\":{\"entry_time\":0,\"dwell_time\":0},"
                + "\"stations\":[{\"name\":\"X\"},{\"name\":\"Y\"},{\"name\":\"Z\"}],"
                + "\"lines\":{\"L2\":{\"direction\":["
                + "{\"start\":\"X\",\"end\":\"Y\",\"is_loop\":true,\"direction_type\":\"OUTER\","
                + "\"station\":[{\"name\":\"X\",\"next\":1},{\"name\":\"Y\",\"next\":1},{\"name\":\"Z\",\"next\":1}]},"
                + "{\"start\":\"X\",\"end\":\"Z\",\"is_loop\":true,\"direction_type\":\"INNER\","
                + "\"station\":[{\"name\":\"X\",\"next\":1},{\"name\":\"Z\",\"next\":1},{\"name\":\"Y\",\"next\":1}]}"
                + "]}}}");
        DataParser.parse();
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());

        PathResult outer = graph.findTransferPath(
                "X", "Y", new SearchWeight(1, 0.5, 0, 0.01, 0.1, 0));
        List<RouteSegment> outerSegments = graph.getRouteSegments(outer.path);
        assertEquals("Y（外环）", outerSegments.get(0).direction);

        PathResult inner = graph.findTransferPath(
                "X", "Z", new SearchWeight(1, 0.5, 0, 0.01, 0.1, 0));
        List<RouteSegment> innerSegments = graph.getRouteSegments(inner.path);
        assertEquals("Z（内环）", innerSegments.get(0).direction);
    }
}
