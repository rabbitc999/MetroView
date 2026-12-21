package com.rabbitc.subway.jd.commute

import android.content.Context
import com.rabbitc.subway.algorithm.MetroGraph
import com.rabbitc.subway.algorithm.TimeCalculator
import com.rabbitc.subway.data.DataCache
import com.rabbitc.subway.data.SearchWeight

/**
 * 一次「站到站」地铁行程的纯数值结果（不含两端步行）。
 *
 * 与 `CommuteActivity` 批量计算的口径完全一致：距离取线路里程、时间取
 * [TimeCalculator.computeTotalTime]（含进站、候车、停站与换乘）、票价取
 * [com.rabbitc.subway.data.PathResult.totalMoney]。
 */
data class MetroLeg(
    val from: String,
    val to: String,
    val km: Double,
    val minutes: Double,
    val transfers: Int,
    val fare: Double,
    val stationCount: Int,
    val routeDesc: String,
    val found: Boolean,
)

/**
 * 通勤计算内核：把原本散在 [com.rabbitc.subway.activity.CommuteActivity] 里的
 * 「建图 → 求路 → 里程/时间/票价」流程抽出来，供求职助手复用。
 *
 * 线程模型：内部对 [graph] 加锁，单线程串行求路（JD 评分一次只算一到两条路线，
 * 不需要批量并行）。构建代价较高，建议一次评分会话复用一个实例。
 */
class CommuteEngine(
    private val graph: MetroGraph,
    private val weight: SearchWeight,
) {

    /** 站到站行程；任一站名为空或不可达时返回 `found = false`。 */
    @Synchronized
    fun leg(from: String, to: String): MetroLeg {
        if (from.isBlank() || to.isBlank()) return notFound(from, to)
        if (from == to) {
            return MetroLeg(from, to, 0.0, 0.0, 0, 0.0, 0, "同站，无需乘坐地铁", true)
        }
        val result = graph.findTransferPath(from, to, weight) ?: return notFound(from, to)
        if (result.transfers < 0 || result.path.isNullOrEmpty()) return notFound(from, to)
        val minutes = TimeCalculator.computeTotalTime(
            result.path, graph, weight, System.currentTimeMillis()
        ) / 60.0
        return MetroLeg(
            from = from,
            to = to,
            km = graph.computePathDistance(result.path),
            minutes = minutes,
            transfers = result.transfers,
            fare = result.totalMoney,
            stationCount = (graph.getUniqueStationCount(result.path) - 1).coerceAtLeast(0),
            routeDesc = graph.formatRouteWithDirection(result.path) ?: "",
            found = true,
        )
    }

    /**
     * notfound。
     *
     * @param from 从 参数
     * @param to 转为 参数
     */
    private fun notFound(from: String, to: String) = MetroLeg(
        from, to, 0.0, 0.0, 0, 0.0, 0, "未找到可用地铁路线", false
    )

    companion object {
        /**
         * 用当前已加载的城市地铁数据建图；数据未就绪时返回 null。
         *
         * 权重取用户在设置页保存的偏好（[SearchWeight.fromContext]），
         * 保证求职助手的通勤分钟数与「通勤分析」页看到的数值一致。
         */
        fun create(context: Context?): CommuteEngine? {
            val cache = DataCache.getInstance()
            val data = cache.metroData ?: return null
            val city = cache.keyCity ?: return null
            val graph = MetroGraph()
            return try {
                graph.buildGraphs(data, city)
                val weight = if (context != null) SearchWeight.fromContext(context)
                else SearchWeight(0.02, 0.5, 0.2, 0.01, 0.1, 0.1)
                CommuteEngine(graph, weight)
            } catch (e: Exception) {
                null
            }
        }
    }
}
