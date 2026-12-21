package com.rabbitc.subway.jd.commute

import android.content.Context
import android.text.TextUtils
import com.rabbitc.subway.data.DataCache
import com.rabbitc.subway.utils.AmapGeo
import com.rabbitc.subway.utils.CoordinateUtils

/**
 * 一条 JD 的通勤结论（含两端步行），供评分与详情页展示。
 *
 * [ok] 为 true 表示「家 → 公司所在站」的地铁行程算出来了；[cityMatched] 为 false
 * 表示 JD 城市与当前加载的地铁数据不一致，此时哪怕算出数值也不可信。
 */
data class JdCommute(
    val homeStation: String = "",
    val companyStation: String = "",
    val walkToStationMeters: Double = 0.0,
    val walkFromStationMeters: Double = 0.0,
    val metroMinutes: Double = 0.0,
    val totalMinutes: Double = 0.0,
    val transfers: Int = 0,
    val fare: Double = 0.0,
    val stationKm: Double = 0.0,
    val homeToCompanyKm: Double = 0.0,
    val routeDesc: String = "",
    val ok: Boolean = false,
    val cityMatched: Boolean = true,
    /** 目标城市没有地铁数据，本次是按步行/手填兜底，不是地铁结果。 */
    val walkOnly: Boolean = false,
    val message: String = "",
)

/**
 * JD ↔ 通勤解析器：把 JD 里的「城市·区·商圈」落到地铁站，再算家到该站的通勤。
 *
 * 落点策略（三级）：
 * 1. 高德 POI/地理编码（有 `amap_api_key` 时启用，最准）：`区+商圈` → 坐标 → 最近站；
 * 2. 站点名直配：商圈或区名里直接出现地铁站名（如「科技园」命中「高新园」以外的同名站）；
 * 3. 都失败则返回失败结论，由 UI 提示手填公司最近站（[resolveToStation]）。
 *
 * 住处侧沿用「通勤距离」页的 `commute_settings`（home_station / home_distance /
 * home_lon / home_lat），步行速度与膨胀系数也走同一套配置，保证口径一致。
 *
 * 网络与建图都有阻塞，**必须在后台线程调用**。
 */
class JdCommuteResolver(private val context: Context) {

    /** 公司落点：站名 + 直线距离 + 坐标（坐标可能为 NaN）。 */
    private data class Place(
        val station: String,
        val straightMeters: Double,
        val lon: Double,
        val lat: Double,
    )

    /**
     * 住处。
     */
    private data class Home(
        val station: String,
        val walkingMeters: Double,
        val lon: Double,
        val lat: Double,
    ) {
        val hasCoord: Boolean get() = !lon.isNaN() && !lat.isNaN()
    }

    // ==================== 对外入口 ====================

    /**
     * 按 JD 的目标城市解析通勤：独立读取该城市地图，不切主规划器的当前城市。
     * 目标城市可能没有自己的文件（如东莞在深圳/广州地图的 other_cities 里），
     * 这时会依次尝试所有包含它的地图。
     */
    fun resolve(city: String?, district: String?, area: String?, address: String? = null): JdCommute {
        val home = loadHome()
            ?: return JdCommute(message = "未配置住处：请到「设置 → 住处位置」填最近地铁站")
        val targetCity = normalizeCity(city).ifBlank { normalizeCity(DataCache.getInstance().keyCity) }
        val metas = JdCityMetro.candidates(context, targetCity)
        if (metas.isEmpty()) {
            return walkFallback(home, targetCity, address, area, district)
        }

        val coord = geocode(targetCity, address, area, district)
        val text = listOfNotNull(address, area, district).joinToString("")
        var best: JdCommute? = null
        for (meta in metas) {
            val bundle = JdCityMetro.bundle(context, meta) ?: continue
            val place = placeIn(bundle, coord, text) ?: continue
            val result = combine(home, place, bundle, targetCity)
            if (result.ok) return result
            if (best == null) best = result
        }
        return best ?: walkFallback(home, targetCity, address, area, district)
    }

    /** 手动指定公司最近地铁站（POI 定位失败时的兜底，也用于人工修正）。 */
    fun resolveToStation(companyStation: String, straightMeters: Double = 0.0, city: String? = null): JdCommute {
        val home = loadHome()
            ?: return JdCommute(message = "未配置住处：请到「设置 → 住处位置」填最近地铁站")
        val targetCity = normalizeCity(city).ifBlank { normalizeCity(DataCache.getInstance().keyCity) }
        val metas = JdCityMetro.candidates(context, targetCity)
        if (metas.isEmpty()) {
            return JdCommute(
                homeStation = home.station,
                companyStation = companyStation,
                walkOnly = true,
                message = "没有「$targetCity」的地铁数据：改用「手填分钟」直接填通勤时间",
            )
        }
        val place = Place(companyStation, straightMeters, Double.NaN, Double.NaN)
        var best: JdCommute? = null
        for (meta in metas) {
            val bundle = JdCityMetro.bundle(context, meta) ?: continue
            if (!bundle.stations.containsKey(companyStation)) continue
            val result = combine(home, place, bundle, targetCity)
            if (result.ok) return result
            if (best == null) best = result
        }
        // 指定的站名不在目标城市候选图里时，仍返回一个失败结论说明原因
        return best ?: JdCommute(
            homeStation = home.station,
            companyStation = companyStation,
            message = "「$companyStation」不在「$targetCity」的地铁数据中",
        )
    }

    // ==================== 内部实现 ====================

    /**
     * combine。
     *
     * @param home 住处 参数
     * @param place place 参数
     * @param bundle bundle 参数
     * @param targetCity 目标城市 参数
     */
    private fun combine(home: Home, place: Place, bundle: JdCityMetro.Bundle, targetCity: String): JdCommute {
        val prefs = context.getSharedPreferences(PREFS_COMMUTE, Context.MODE_PRIVATE)
        val walkSpeed = AmapGeo.walkSpeed(prefs).toDouble()
        val inflate = AmapGeo.walkInflate(prefs).toDouble()

        // 住处侧：手填站优先，否则用 GPS 就近站（只在目标城市图内找）
        var homeStation = home.station
        var walkTo = home.walkingMeters
        var homeLon = home.lon
        var homeLat = home.lat
        if (TextUtils.isEmpty(homeStation)) {
            if (!home.hasCoord) return JdCommute(message = "未配置住处：请到「设置 → 住处位置」填最近地铁站")
            val nearest = JdCityMetro.nearestStation(bundle.stations, homeLon, homeLat)
                ?: return JdCommute(message = "「$targetCity」地铁数据里没有可用站点坐标")
            homeStation = nearest.first
            walkTo = AmapGeo.inflateWalkMeters(nearest.second, inflate.toFloat()).toDouble()
        }

        // 公司侧步行：直线 × 膨胀系数
        val walkFrom = if (place.straightMeters > 0)
            AmapGeo.inflateWalkMeters(place.straightMeters, inflate.toFloat()).toDouble()
        else 0.0

        // 家 → 公司直线距离（纯步行模式口径）
        val straightKm = if (homeLon.isNaN() || place.lon.isNaN()) {
            // 拿不到两端坐标时退化用站点里程，宁可保守也不编数字
            0.0
        } else {
            CoordinateUtils.haversineDistance(homeLon, homeLat, place.lon, place.lat) * inflate / 1000.0
        }

        val engine = bundle.engine
        if (!bundle.stations.containsKey(homeStation)) {
            return JdCommute(
                homeStation = homeStation,
                companyStation = place.station,
                walkFromStationMeters = walkFrom,
                cityMatched = false,
                message = "住处站「$homeStation」不在「$targetCity」地铁数据中：请切住处站，或用手填分钟",
            )
        }
        val leg = engine.leg(homeStation, place.station)
        val walkMinutes = (walkTo + walkFrom) / walkSpeed.coerceAtLeast(1.0)

        // 家到公司总里程：优先真实直线距离，退化时用「步行 + 地铁里程」
        val totalKm = if (straightKm > 0) straightKm else walkTo / 1000.0 + leg.km + walkFrom / 1000.0

        return JdCommute(
            homeStation = homeStation,
            companyStation = place.station,
            walkToStationMeters = walkTo,
            walkFromStationMeters = walkFrom,
            metroMinutes = leg.minutes,
            totalMinutes = leg.minutes + walkMinutes,
            transfers = leg.transfers,
            fare = leg.fare,
            stationKm = (walkTo + walkFrom) / 1000.0,
            homeToCompanyKm = totalKm,
            routeDesc = leg.routeDesc,
            ok = leg.found,
            message = if (leg.found) "" else "两地之间未找到可用地铁路线",
        )
    }

    /**
     * 没有地铁图时的兜底（如宿州）：
     * 有住处与公司坐标就按直线距离算纯步行；坐标不全则明确提示手填分钟。
     */
    private fun walkFallback(
        home: Home,
        targetCity: String,
        address: String?,
        area: String?,
        district: String?,
    ): JdCommute {
        val coord = geocode(targetCity, address, area, district)
        if (!home.hasCoord || coord == null) {
            return JdCommute(
                homeStation = home.station,
                walkOnly = true,
                message = if (targetCity.isBlank()) "JD 没有城市信息：请补城市，或用「手填分钟」"
                else "「$targetCity」没有地铁数据，且缺少住处/公司坐标：请用「手填分钟」",
            )
        }
        val prefs = context.getSharedPreferences(PREFS_COMMUTE, Context.MODE_PRIVATE)
        val inflate = AmapGeo.walkInflate(prefs).toDouble()
        val km = CoordinateUtils.haversineDistance(home.lon, home.lat, coord[0], coord[1]) * inflate / 1000.0
        return JdCommute(
            homeStation = home.station.ifBlank { "住处" },
            companyStation = "公司",
            homeToCompanyKm = km,
            totalMinutes = km * 12.0 + 10.0,
            walkOnly = true,
            ok = true,
            message = "「$targetCity」没有地铁数据，按直线步行估算",
        )
    }

    /**
     * 高德定位：详细地址 → 商圈 → 区名，逐级尝试；都没有才走站名直配。
     * 地址里的「1-3年」这类脏值不会一次失败就整单放弃。
     */
    private fun geocode(city: String, address: String?, area: String?, district: String?): DoubleArray? {
        val key = apiKey()
        if (key.isEmpty() || city.isBlank()) return null
        val queries = listOf(address, area, district)
            .mapNotNull { it?.trim()?.takeIf { q -> q.isNotBlank() } }
            .distinct()
        for (query in queries) {
            val coord = runCatching { AmapGeo.resolveAddress(query, city, key) }.getOrNull()
            if (coord != null && coord.size >= 2) return coord
        }
        return null
    }

    /** 在指定候选图里落公司站：坐标最近站优先，其次站名直配。 */
    private fun placeIn(bundle: JdCityMetro.Bundle, coord: DoubleArray?, text: String): Place? {
        if (coord != null && coord.size >= 2) {
            val nearest = JdCityMetro.nearestStation(bundle.stations, coord[0], coord[1])
            if (nearest != null) return Place(nearest.first, nearest.second, coord[0], coord[1])
        }
        val hit = JdCityMetro.matchStation(bundle.stations, text) ?: return null
        val c = hit.second
        return Place(hit.first, 0.0, c.getOrNull(0) ?: Double.NaN, c.getOrNull(1) ?: Double.NaN)
    }

    /**
     * 加载住处。
     */
    private fun loadHome(): Home? {
        val p = context.getSharedPreferences(PREFS_COMMUTE, Context.MODE_PRIVATE)
        val station = p.getString("home_station", "").orEmpty().trim()
        val meters = p.getString("home_distance", "").orEmpty().trim().toDoubleOrNull() ?: 0.0
        val lon = p.getString("home_lon", "").orEmpty().trim().toDoubleOrNull() ?: Double.NaN
        val lat = p.getString("home_lat", "").orEmpty().trim().toDoubleOrNull() ?: Double.NaN
        if (station.isEmpty() && lon.isNaN()) return null
        return Home(station, meters, lon, lat)
    }

    /**
     * api键。
     */
    private fun apiKey(): String =
        context.getSharedPreferences("amap_settings", Context.MODE_PRIVATE)
            .getString("amap_api_key", "").orEmpty().trim()

    companion object {
        private const val PREFS_COMMUTE = "commute_settings"

        /** 去掉「市」「地铁」等后缀再比，兼容「深圳」「深圳市」「深圳地铁」。 */
        fun normalizeCity(raw: String?): String {
            var s = raw.orEmpty().trim()
            while (s.endsWith("地铁")) s = s.removeSuffix("地铁")
            while (s.endsWith("市")) s = s.removeSuffix("市")
            return s
        }

    }
}
