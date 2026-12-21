package com.rabbitc.subway.activity

import android.os.SystemClock
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.rabbitc.subway.data.MetroV2
import com.rabbitc.subway.data.MetroV2.string
import com.rabbitc.subway.utils.CoordinateUtils
import com.rabbitc.subway.utils.LocationHelper
import com.rabbitc.subway.utils.TextMatchUtils

/**
 * 地铁v2视图model。
 */
class MetroV2ViewModel : ViewModel() {
    private var root: JsonObject? = null
    val mapName = MutableLiveData<String>()
    val target = MutableLiveData<Target?>()
    val timing = MutableLiveData(Timing())
    val laps = MutableLiveData<List<Lap>>(emptyList())
    private var lastLapMillis = 0L

    /**
     * 圈/段。
     */
    data class Lap(val target: Target, val seconds: Double, val cumulativeMillis: Long)

    /**
     * timing。
     */
    data class Timing(val started: Long? = null, val elapsed: Long? = null, val offset: Long = 0)
    /**
     * measurement。
     */
    enum class Measurement(val field: String) {
        RUN("run_time_seconds"), TRANSFER("time")
    }
    /**
     * 目标。
     */
    data class Target(
        val kind: Measurement,
        val group: String,
        val label: String,
        val index: Int,
        internal val data: JsonObject,
        val arrival: String? = null,
        val station: String? = null,
        /** 界面显示用标签；内部 label 保持原值以兼容旧会话的匹配键。 */
        val displayLabel: String = label,
    ) {
        val seconds: Double? get() = data.string(kind.field)?.toDoubleOrNull()

        /** 去掉方向内部编号（如“（SZ2-1）”）后的显示名，仅用于界面展示。 */
        val displayGroup: String get() = group.substringBeforeLast("（")
            .takeIf { it != group && it.isNotBlank() } ?: group
    }

    /**
     * 打开并载入指定数据。
     *
     * @param name 名称
     * @param json  JSON 文本
     */
    fun open(name: String, json: String) {
        root = MetroV2.parse(json).deepCopy()
        mapName.value = name
        target.value = null
        timing.value = Timing()
        laps.value = emptyList()
        lastLapMillis = 0
    }

    /**
     * 地图。
     */
    private fun map() = requireNotNull(root) { "请先选择内置地图" }
    private val gson = GsonBuilder().setPrettyPrinting().create()

    // kind 可为空：旧会话中的“停站”类型已移除，Gson 会把它反序列化为 null。
    /**
     * 目标键。
     */
    data class TargetKey(val kind: Measurement?, val group: String, val label: String, val index: Int)
    /**
     * 样本。
     */
    data class Sample(val target: TargetKey, val seconds: Double, val cumulativeMillis: Long)
    /**
     * session。
     */
    data class Session(val asset: String, val target: TargetKey?, val samples: List<Sample>,
                       val elapsed: Long, val lastMark: Long)
    /**
     * change。
     */
    data class Change(val target: Target, val samples: List<Double>) {
        val median: Double get() {
            val sorted = samples.sorted()
            return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
        }
    }

    /**
     * 键。
     */
    private fun Target.key() = TargetKey(kind, group, label, index)

    /**
     * snapshot。
     *
     * @param asset asset 参数
     */
    fun snapshot(asset: String): String = gson.toJson(Session(asset, target.value?.key(),
        laps.value.orEmpty().map { Sample(it.target.key(), it.seconds, it.cumulativeMillis) },
        timing.value?.let { clock ->
            clock.started?.let { SystemClock.elapsedRealtime() - it + clock.offset } ?: clock.elapsed
        } ?: 0L, lastLapMillis))

    /**
     * 恢复。
     *
     * @param session session 参数
     */
    fun restore(session: Session) {
        val index = Measurement.entries.flatMap(::targets).associateBy { it.key() }
        target.value = index[session.target]
        lastLapMillis = session.lastMark
        timing.value = Timing(elapsed = session.elapsed)
        laps.value = session.samples.mapNotNull { sample ->
            index[sample.target]?.let { Lap(it, sample.seconds, sample.cumulativeMillis) }
        }
    }

    /**
     * 变更。
     */
    fun changes(): List<Change> = laps.value.orEmpty().groupBy { it.target.key() }.values.map {
        Change(it.first().target, it.map(Lap::seconds))
    }

    /**
     * 导出数据。
     *
     * @param changes 变更 参数
     */
    fun export(changes: List<Pair<Change, Double>>): String {
        val previous = changes.map { (change, _) -> change.target.data.get(change.target.kind.field) }
        try {
            for ((change, seconds) in changes) change.target.data.addProperty(change.target.kind.field, seconds)
            return gson.toJson(map())
        } finally {
            changes.forEachIndexed { index, (change, _) ->
                val value = previous[index]
                if (value == null) change.target.data.remove(change.target.kind.field)
                else change.target.data.add(change.target.kind.field, value)
            }
        }
    }

    /**
     * 地图城市。
     */
    fun mapCity(): String? = map().string("key_city")

    /**
     * coverage。
     */
    data class Coverage(val points: Map<String, Pair<Double, Double>>, val edges: List<CoverageEdge>)
    /**
     * coverage边。
     */
    data class CoverageEdge(val start: String, val end: String, val samples: Int)

    /**
     * coverage。
     */
    fun coverage(): Coverage {
        val counts = laps.value.orEmpty().groupingBy { it.target.key() }.eachCount()
        val edges = targets(Measurement.RUN).mapNotNull { target ->
            val start = target.station ?: return@mapNotNull null
            val end = target.arrival ?: return@mapNotNull null
            CoverageEdge(start, end, counts[target.key()] ?: 0)
        }
        val points = map().getAsJsonArray("stations").asList().mapNotNull {
            val station = it.asJsonObject
            val name = station.string("name") ?: return@mapNotNull null
            val lon = station.string("lon")?.toDoubleOrNull() ?: return@mapNotNull null
            val lat = station.string("lat")?.toDoubleOrNull() ?: return@mapNotNull null
            if (lon.isFinite() && lat.isFinite()) name to (lon to lat) else null
        }.toMap()
        return Coverage(points, edges)
    }

    /**
     * 删除圈/段。
     *
     * @param index 索引
     */
    fun removeLap(index: Int) {
        laps.value = laps.value.orEmpty().toMutableList().apply { removeAt(index) }
    }

    /** 根据分段记录页面的结果一次性应用修改和删除。 */
    fun updateLaps(edited: Map<Int, Double>, removed: Set<Int>) {
        laps.value = laps.value.orEmpty().mapIndexedNotNull { index, lap ->
            if (index in removed) null
            else edited[index]?.let { lap.copy(seconds = it) } ?: lap
        }
        target.value = target.value
    }

    /**
     * 选择。
     *
     * @param selected 选中 参数
     */
    fun select(selected: Target) {
        target.value = selected
    }

    /**
     * 选择测量对象并立刻开始计时。
     *
     * <p>手动选择「区间 / 换乘」和站点探测器选目标都走这里：选完就开始跑表，
     * 省掉「选完再点一次开始计时」。如果计时器本来就在跑，只换对象、不重开表。</p>
     */
    fun selectAndStart(selected: Target) {
        target.value = selected
        val clock = timing.value
        if (clock?.started == null) {
            timing.value = Timing(started = SystemClock.elapsedRealtime(), offset = clock?.elapsed ?: 0L)
        }
    }

    /**
     * 「下一段」：先自动保存当前段的计时，再切到新对象、清空计时并立刻重新开始。
     *
     * <p>保存条件用 [canMark]：本段已经记过（当前计时归零、没有待记录时间）就跳过，
     * 不会重复记一条 0 秒的记录。</p>
     *
     * @param selected 用户从「选择下一段」列表里挑的对象
     * @return 是否顺手把上一段记进了分段记录
     */
    fun selectNextAndStart(selected: Target): Boolean {
        // 1. 自动保存上一段：只有「本段确实跑过时间」才记；记过了（已归零）或一秒都没跑就跳过
        val saved = target.value != null && canMark() && currentLapMillis() > 0
        if (saved) {
            markLap()
        }
        // 2. 切换到下一段
        target.value = selected
        // 3. 清空当前计时并立即开跑（与最后一条记录的累计时间对齐，避免时间轴倒退）
        clearTiming()
        timing.value = Timing(started = SystemClock.elapsedRealtime(), offset = lastLapMillis)
        return saved
    }

    /**
     * toggle计时器。
     */
    fun toggleTimer() {
        check(target.value != null) { "请先选择测量对象" }
        val now = SystemClock.elapsedRealtime()
        val start = timing.value?.started
        if (start == null) {
            timing.value = Timing(started = now, offset = timing.value?.elapsed ?: 0)
        } else {
            timing.value = Timing(elapsed = now - start + (timing.value?.offset ?: 0))
        }
    }

    /** 停表并把「当前计时」归零，保留分段记录和已选测量对象。记录本段后也会自动走这里。 */
    fun clearTiming() {
        // 从最后一条记录的累计时间继续，作为新的计时基准：
        // 界面上「当前计时」回到 00:00，但整场实测的累计时间轴不会倒退。
        lastLapMillis = laps.value.orEmpty().lastOrNull()?.cumulativeMillis ?: 0L
        timing.value = Timing(elapsed = lastLapMillis)
    }

    /** 当前分段已用毫秒数：总计时减去最后一次标记的时刻。 */
    fun currentLapMillis(now: Long = SystemClock.elapsedRealtime()): Long {
        val clock = timing.value ?: return 0L
        val total = clock.started?.let { now - it + clock.offset } ?: clock.elapsed ?: 0L
        return (total - lastLapMillis).coerceAtLeast(0L)
    }

    /**
     * 判断mark是否成立。
     */
    fun canMark(): Boolean {
        val clock = timing.value ?: return false
        return target.value != null && (clock.started != null || (clock.elapsed ?: 0) > lastLapMillis)
    }

    /**
     * mark圈/段。
     */
    fun markLap() {
        val selected = requireNotNull(target.value) { "请先选择测量对象" }
        val clock = requireNotNull(timing.value)
        val total = clock.started?.let { SystemClock.elapsedRealtime() - it + clock.offset } ?: clock.elapsed
            ?: error("请先开始计时")
        check(total > lastLapMillis) { "没有待记录的时间" }
        val seconds = (total - lastLapMillis) / 1000.0
        lastLapMillis = total
        laps.value = laps.value.orEmpty() + Lap(selected, seconds, total)
        // 记录后保持在当前测量对象上，不自动跳到下一段（换段交给「下一段」按钮手动选）。
        // 同时自动停表并把“当前计时”归零：下一段直接从 00:00 起测，不用手动清空。
        clearTiming()
    }

    /**
     * 编辑圈/段。
     *
     * @param index 索引
     * @param seconds 秒数
     */
    fun editLap(index: Int, seconds: Double) {
        require(seconds.isFinite() && seconds > 0) { "请输入大于零的秒数" }
        val list = laps.value.orEmpty().toMutableList()
        val lap = list[index]
        list[index] = lap.copy(seconds = seconds)
        laps.value = list
        target.value = target.value
    }

    /**
     * nexttargets。
     */
    fun nextTargets(): List<Target> {
        val current = target.value ?: return emptyList()
        if (current.kind == Measurement.TRANSFER) {
            val runs = targets(Measurement.RUN)
            return (runs.filter { it.station == current.station }.take(3)
                .ifEmpty { runs.take(1) })
        }
        val arrival = current.arrival ?: current.station ?: return emptyList()
        val allRuns = targets(Measurement.RUN)
        val nextRuns = allRuns
            .filter { it.group == current.group && it.index > current.index }
            .sortedBy { it.index }
            .take(1)
        val transfers = targets(Measurement.TRANSFER).filter { it.group == arrival }
        val fallbackRuns = if (nextRuns.isEmpty()) {
            allRuns.filter { it.station == arrival }.take(1)
        } else emptyList()
        val fallbackTransfers = if (transfers.isEmpty()) {
            targets(Measurement.TRANSFER).filter { it.station == arrival || it.group == arrival }.take(3)
        } else emptyList()
        val suggestions = nextRuns + fallbackRuns + transfers + fallbackTransfers
        return suggestions.ifEmpty { allRuns.take(1) }
    }

    /**
     * targets。
     *
     * @param kind kind 参数
     */
    fun targets(kind: Measurement): List<Target> = buildList {
        val document = map()
        val lines = document.getAsJsonObject("lines")
        /**
         * 线路名称。
         *
         * @param id 标识符
         */
        fun lineName(id: String?): String {
            if (id == null) return "未知线路"
            val line = lines?.get(id)?.takeIf { it.isJsonObject }?.asJsonObject
            return TextMatchUtils.cleanLineDisplayName(line?.string("name")) ?: id
        }
        if (kind == Measurement.TRANSFER) {
            for (entry in document.getAsJsonArray("transfers")?.asList().orEmpty()) {
                val rule = entry.asJsonObject
                val from = rule.string("from")
                val to = rule.string("to")
                add(Target(kind, rule.string("station").orEmpty(),
                    "${from.orEmpty()} → ${to.orEmpty()}", -1, rule,
                    station = rule.string("station"),
                    displayLabel = "${lineName(from)} → ${lineName(to)}"))
            }
        } else if (kind == Measurement.RUN) {
            // 状态写在全局 stations[].lines[].status 中；旧逻辑只查方向站点对象，
            // 因此深圳 13 号线这些 pending 站从未被过滤，测量列表仍显示未开通区间。
            val closedByLine = MetroV2.closedStations(document)
            for ((lineId, line) in document.getAsJsonObject("lines")?.entrySet().orEmpty()) {
                val lineName = TextMatchUtils.cleanLineDisplayName(line.asJsonObject.string("name")) ?: lineId
                val directions = line.asJsonObject.getAsJsonArray("direction")?.asList().orEmpty()
                for ((number, entry) in directions.withIndex()) {
                    val direction = entry.asJsonObject
                    if (direction.get("is_future")?.asBoolean == true) continue
                    val stations = direction.getAsJsonArray("station")?.asList().orEmpty()
                    val closedNames = closedByLine[lineId].orEmpty()
                    val closedIndices = stations.mapIndexedNotNull { idx, item ->
                        val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapIndexedNotNull null
                        val name = obj.string("name")
                        val dirClosed = obj.string("status")?.lowercase()
                            ?.let { it == "pending" || it == "closed" } == true
                        val embeddedClosed = obj.getAsJsonArray("lines")?.asList().orEmpty().any { lineEntry ->
                            val lineObj = lineEntry.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
                            val status = lineObj.string("status")?.lowercase()
                            lineObj.string("id") == lineId && (status == "pending" || status == "closed")
                        }
                        if ((name != null && name in closedNames) || dirClosed || embeddedClosed) idx else null
                    }.toSet()

                    // 测量分组同样不显示未开通的数据终点：深圳 13 号线应显示深圳湾口岸。
                    val effectiveEndIndex = stations.indices.reversed().firstOrNull { it !in closedIndices }
                    val effectiveEnd = effectiveEndIndex?.let { stations[it].asJsonObject.string("name") }
                        ?: direction.string("end")
                        ?: stations.lastOrNull()?.asJsonObject?.string("name")
                    val id = direction.string("id") ?: "$lineId-${number + 1}"
                    val group = "$lineName · 开往 ${effectiveEnd.orEmpty()}（$id）"

                    // 未开通站不能作为计时端点：跳过它，并把被它隔开的相邻可测站
                    // 合并成一个区间。例如「石鼓 → 西丽高铁站(pending) → 高新北」
                    // 合并为「石鼓 → 高新北」；连续尾部未开通站则整段不生成测量目标。
                    for ((index, item) in stations.withIndex()) {
                        if (index in closedIndices) continue
                        val station = item.asJsonObject
                        val name = station.string("name") ?: continue
                        if (station.string("next") == null) continue

                        var arrivalIndex = -1
                        var cursor = index + 1
                        while (cursor < stations.size) {
                            if (cursor !in closedIndices) {
                                arrivalIndex = cursor
                                break
                            }
                            cursor++
                        }
                        if (arrivalIndex < 0 && direction.get("is_loop")?.asBoolean == true) {
                            cursor = 0
                            while (cursor < index) {
                                if (cursor !in closedIndices) {
                                    arrivalIndex = cursor
                                    break
                                }
                                cursor++
                            }
                        }
                        if (arrivalIndex < 0) continue

                        val arrival = stations[arrivalIndex].asJsonObject.string("name") ?: continue
                        add(Target(kind, group, "$name → $arrival", index, station, arrival, name))
                    }
                }
            }
        }
    }

    /**
     * 附近。
     *
     * @param longitude 经度（WGS-84）
     * @param latitude 纬度（WGS-84）
     * @param radius 半径
     */
    fun nearby(longitude: Double, latitude: Double, radius: Double): List<LocationHelper.NearbyStation> {
        val center = CoordinateUtils.toGcj02IfInChina(longitude, latitude)
        return map().getAsJsonArray("stations").asList().mapNotNull { item ->
            val station = item.asJsonObject
            val name = station.string("name") ?: return@mapNotNull null
            val lon = station.string("lon")?.toDoubleOrNull() ?: return@mapNotNull null
            val lat = station.string("lat")?.toDoubleOrNull() ?: return@mapNotNull null
            val distance = CoordinateUtils.haversineDistance(center[0], center[1], lon, lat)
            if (distance <= radius) LocationHelper.NearbyStation(name, distance) else null
        }.sortedBy { it.distanceMeters }
    }
}
