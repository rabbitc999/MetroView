package com.rabbitc.subway;

import com.google.gson.Gson;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DataParser;
import com.rabbitc.subway.data.json.MetroData;

import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

/** 内置地图必须全部能被原生 v2 DTO 直接解析，不再依赖任何 v1 转换层。 */
public class BuiltInMapsV2Test {
    private final DataCache cache = DataCache.getInstance();

    /**
     * 清空内存与磁盘缓存。
     */
    @After
    public void clearCache() {
        cache.clear();
    }

    /**
     * everybuilt在地图parses作为v2。
     */
    @Test
    public void everyBuiltInMapParsesAsV2() throws Exception {
        File dir = new File("src/main/assets/map");
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        assertNotNull(files);
        assertFalse(files.length == 0);

        Gson gson = new Gson();
        for (File file : files) {
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            MetroData data = gson.fromJson(json, MetroData.class);
            assertNotNull(file.getName() + " 缺少 stations 数组", data.stations);
            assertFalse(file.getName() + " 站点为空", data.stations.isEmpty());
            assertFalse(file.getName() + " 线路为空", data.lines.isEmpty());

            cache.clear();
            cache.setJsonData(json);
            DataParser.parse();
            assertNotNull(file.getName() + " 无法建立运行时索引", cache.getMetroData());
            cache.clear();
        }
    }
}
