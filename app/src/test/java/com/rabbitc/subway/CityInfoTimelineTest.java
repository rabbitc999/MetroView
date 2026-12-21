package com.rabbitc.subway;

import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DataParser;
import com.rabbitc.subway.utils.LegendBuilder;

import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 城市详情页按时间轴区分线路：现有线路、纯规划线路、未来变化标签的口径。 */
public class CityInfoTimelineTest {
    private final DataCache cache = DataCache.getInstance();

    /**
     * 清空内存与磁盘缓存。
     */
    @After
    public void clearCache() {
        cache.clear();
    }

    /**
     * beijing线路列表splits当前与planned线路。
     */
    @Test
    public void beijingLineListSplitsCurrentAndPlannedLines() throws Exception {
        File file = new File("src/main/assets/map/北京地铁.json");
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        cache.setJsonData(json);
        DataParser.parse();

        // 当前已开通的 1 号线、13 号线有现在里程；22 号线只有未来里程。
        assertTrue(LegendBuilder.hasCurrentLength(cache, "B1"));
        assertTrue(LegendBuilder.hasCurrentLength(cache, "B13"));
        assertFalse(LegendBuilder.hasCurrentLength(cache, "B22"));
        assertFalse(LegendBuilder.hasCurrentLength(cache, "R1"));
        assertTrue(LegendBuilder.hasFutureLength(cache, "B22"));
        assertTrue(LegendBuilder.hasFutureLength(cache, "R1"));

        // 现有线路上的未来变化标签：B1 延长、B13 缩减、B2 不变。
        assertEquals("未来延伸", LegendBuilder.futureChangeTag(cache, "B1"));
        assertEquals("未来缩减", LegendBuilder.futureChangeTag(cache, "B13"));
        assertNull(LegendBuilder.futureChangeTag(cache, "B2"));
    }

    /**
     * guangzhouremoveddirectionsarereported作为未来shrink。
     */
    @Test
    public void guangzhouRemovedDirectionsAreReportedAsFutureShrink() throws Exception {
        File file = new File("src/main/assets/map/广州地铁.json");
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        cache.setJsonData(json);
        DataParser.parse();

        // 3 号线现在有天河客运站支线、未来撤销；10 号线未来延伸到杨箕东。
        assertTrue(LegendBuilder.hasCurrentLength(cache, "G3"));
        assertTrue(LegendBuilder.hasFutureLength(cache, "G3"));
        assertEquals("未来缩减", LegendBuilder.futureChangeTag(cache, "G3"));
        assertEquals("未来延伸", LegendBuilder.futureChangeTag(cache, "G10"));
    }
}
