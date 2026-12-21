package com.rabbitc.subway.jd.commute

import android.content.Context
import com.google.gson.Gson
import com.rabbitc.subway.algorithm.MetroGraph
import com.rabbitc.subway.data.SearchWeight
import com.rabbitc.subway.data.json.MetroData
import com.rabbitc.subway.data.json.Station
import com.rabbitc.subway.utils.CoordinateUtils
import java.util.LinkedHashMap

/**
 * 求职助手专用的「按目标城市」地铁查询。
 *
 * 不复用 DataLoader 的全局缓存，也不切主规划器的当前城市：
 * 直接读 `assets/map/<城市>地铁.json` 建独立图，算完即走。
 *
 * 地图文件存在隐含城市（例如深圳地铁包含东莞、惠州；广州地铁也包含东莞），
 * 因此先按 `key_city` 找，找不到再扫 `other_cities`，返回多个候选由调用方选。
 */
object JdCityMetro {

    /**
     * bundle。
     */
    data class Bundle(
        val mapCity: String,
        val engine: CommuteEngine,
        val stations: Map<String, DoubleArray>,
    )

    /**
     * 元信息。
     */
    data class Meta(val file: String, val keyCity: String, val otherCities: List<String>)

    private val gson = Gson()
    private val metaCache = mutableListOf<Meta>()
    private val bundles = object : LinkedHashMap<String, Bundle>(2, 0.75f, true) {
        /**
         * 删除eldestentry。
         *
         * @param eldest eldest 参数
         */
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bundle>?): Boolean =
            size > 3
    }

    /**
     * candidates。
     *
     * @param context 上下文
     * @param rawCity raw城市 参数
     */
    @Synchronized
    fun candidates(context: Context, rawCity: String?): List<Meta> {
        val city = JdCommuteResolver.normalizeCity(rawCity)
        if (city.isBlank()) return emptyList()
        val metas = metas(context)
        return metas.filter { it.keyCity == city } +
            metas.filter { it.keyCity != city && it.otherCities.contains(city) }
    }

    /**
     * bundle。
     *
     * @param context 上下文
     * @param meta 元信息 参数
     */
    @Synchronized
    fun bundle(context: Context, meta: Meta): Bundle? {
        bundles[meta.file]?.let { return it }
        val json = runCatching {
            context.assets.open("map/${meta.file}").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return null
        val data = runCatching {
            gson.fromJson(json, MetroData::class.java)
        }.getOrNull() ?: return null
        if (data.stations.isNullOrEmpty() || data.lines.isNullOrEmpty()) return null
        val graph = runCatching {
            MetroGraph().apply { buildGraphs(data, meta.keyCity) }
        }.getOrNull() ?: return null
        val stations = data.stations.associate { st: Station -> st.name to doubleArrayOf(st.lon, st.lat) }
        val bundle = Bundle(
            mapCity = meta.keyCity,
            engine = CommuteEngine(graph, SearchWeight.fromContext(context)),
            stations = stations,
        )
        bundles[meta.file] = bundle
        return bundle
    }

    /** 站点名直接出现在商圈/区名里，取最长匹配。 */
    fun matchStation(stations: Map<String, DoubleArray>, text: String): Pair<String, DoubleArray>? {
        if (text.isBlank()) return null
        val name = stations.keys
            .asSequence()
            .filter { it.length >= 2 && text.contains(it) }
            .maxByOrNull { it.length }
            ?: return null
        return name to (stations[name] ?: return null)
    }

    /** 坐标找最近站（候选文件内部比较，不会拿别的城市站点来凑）。 */
    fun nearestStation(stations: Map<String, DoubleArray>, lon: Double, lat: Double): Pair<String, Double>? {
        var best: String? = null
        var bestMeters = Double.MAX_VALUE
        for ((name, c) in stations) {
            if (c.size < 2 || c[0].isNaN() || c[1].isNaN()) continue
            val meters = CoordinateUtils.haversineDistance(lon, lat, c[0], c[1])
            if (meters < bestMeters) {
                bestMeters = meters
                best = name
            }
        }
        return best?.let { it to bestMeters }
    }

    /**
     * metas。
     *
     * @param context 上下文
     */
    @Synchronized
    private fun metas(context: Context): List<Meta> {
        if (metaCache.isNotEmpty()) return metaCache
        val names = runCatching {
            context.assets.list("map")?.filter { it.endsWith(".json") }.orEmpty()
        }.getOrElse { emptyList() }
        for (name in names) {
            val head = runCatching {
                context.assets.open("map/$name").use { input ->
                    val bytes = ByteArray(8192)
                    val n = input.read(bytes)
                    String(bytes, 0, n.coerceAtLeast(0), Charsets.UTF_8)
                }
            }.getOrNull() ?: continue
            val key = Regex("\"key_city\"\\s*:\\s*\"([^\"]+)\"").find(head)
                ?.groupValues?.get(1) ?: continue
            val block = Regex("\"other_cities\"\\s*:\\s*\\[([^\\]]*)]", RegexOption.DOT_MATCHES_ALL)
                .find(head)?.groupValues?.get(1).orEmpty()
            val others = Regex("\"([^\"]+)\"").findAll(block).map { it.groupValues[1] }.toList()
            metaCache += Meta(name, JdCommuteResolver.normalizeCity(key), others.map { JdCommuteResolver.normalizeCity(it) })
        }
        return metaCache
    }
}
