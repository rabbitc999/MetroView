package com.rabbitc.subway.jd.parse

import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.tanh

/**
 * 岗位评分器，口径对齐 boss-agent-cli `job-search/score.py`：
 * 通勤 20 + 待遇 40 + 薪资 20 + 附加 10，满分 90，经验缩水系数乘总分。
 *
 * 全部常量来自 [ScoringConfig]（可动态配置，默认值 = score.py 校准版）。
 *
 * **三种通勤模式**（前两种用户 2026-12-03 指定，第三种为「所在城市没有地铁」兜底）：
 * - [JobScorer.CommuteMode.METRO]：地铁模式——地铁分钟 + (站距km×10 + 20) 步行接驳；
 * - [JobScorer.CommuteMode.WALK]：纯步行模式（不坐地铁）——距离km×12 + 基准10分钟；
 * - [JobScorer.CommuteMode.MANUAL]：手填模式——直接给门到门分钟数，**完全不碰地铁数据**，
 *   所以城市没有地铁、住处没配站、JD 位置定位不到时都能算分。
 * 三种模式代入同一条 tanh 曲线：score = max·(1 − tanh(α·(x−base)) / tanh(α·(180−base)))。
 */
class JobScorer(private val cfg: ScoringConfig = ScoringConfig.DEFAULT) {

    /**
     * 通勤模式。
     */
    enum class CommuteMode { METRO, WALK, MANUAL }

    /**
     * benefit输入。
     */
    data class BenefitInput(
        val insurance: Double = 0.0,   // 0~5
        val leave: Double = 0.0,       // 0~15（或 单休/大小周/双休 预设）
        val overtime: Double = 0.0,    // 0~15
        val allowance: Double = 0.0,   // 0~5
    )

    /**
     * 输入。
     */
    data class Input(
        val salaryText: String,
        val experienceLabel: String? = null,   // BOSS 标签：经验不限/1-3年/3-5年…
        val commuteMode: CommuteMode = CommuteMode.METRO,
        // METRO 模式输入
        val metroMinutes: Double = 0.0,
        val stationKm: Double = 0.0,
        // WALK 模式输入
        val distanceKm: Double = 0.0,
        // MANUAL 模式输入：门到门单程分钟数
        val manualMinutes: Double = 0.0,
        // 待遇
        val benefit: BenefitInput = BenefitInput(),
        // 附加项
        val doubleWeekend: Boolean = false,
        val fullInsurance: Boolean = false,
        val companySize: Int? = null,
        val keywordHits: Int = 0,
        val fit: Double? = null,               // fit.py 匹配度 0~1，给了优先于关键词数
        val salaryMode: String = "min",        // min / mid / max
        /** 我的经验年限（由「工作经验」配置解析）；给了就走差值曲线，null 退回标签查表。 */
        val currentYears: Double? = null,
    )

    /**
     * part。
     */
    data class Part(val score: Double, val max: Double, val detail: Map<String, String> = emptyMap())

    /**
     * output。
     */
    data class Output(
        val commute: Part,
        val benefit: Part,
        val salary: Part,
        val extra: Part,
        val total: Double,
        val maxTotal: Double,
        val experienceFactor: Double,
        val experienceNote: String,
        val verdict: String,
        val tier: String,
    )

    /**
     * clamp。
     *
     * @param v v 参数
     * @param low low 参数
     * @param high high 参数
     */
    fun clamp(v: Double, low: Double, high: Double) = max(low, min(high, v))

    /** 通勤分。返回 (score, totalMinutes, breakdown)。 */
    fun commuteScore(input: Input): Triple<Double, Double, Map<String, String>> {
        val (total, base, breakdown) = when (input.commuteMode) {
            CommuteMode.METRO -> {
                val walk = input.stationKm * cfg.metroWalkMinutesPerKm + cfg.metroWalkBaseMinutes
                Triple(
                    input.metroMinutes + walk,
                    cfg.metroWalkBaseMinutes,
                    mapOf(
                        "mode" to "地铁",
                        "metro_minutes" to fmt(input.metroMinutes),
                        "walk_minutes" to fmt(walk),
                    ),
                )
            }
            CommuteMode.WALK -> {
                val total = input.distanceKm * cfg.walkMinutesPerKm + cfg.walkBaseMinutes
                Triple(
                    total,
                    cfg.walkBaseMinutes,
                    mapOf(
                        "mode" to "纯步行",
                        "distance_km" to fmt(input.distanceKm),
                        "walk_minutes" to fmt(total),
                    ),
                )
            }
            CommuteMode.MANUAL -> {
                // 手填的就是门到门分钟，没有「接驳基准」可扣，base 取 0
                Triple(
                    input.manualMinutes,
                    0.0,
                    mapOf(
                        "mode" to "手填",
                        "manual_minutes" to fmt(input.manualMinutes),
                    ),
                )
            }
        }
        val span = max(0.0, total - base)
        val ceiling = tanh(cfg.commuteAlpha * (cfg.commuteZeroMinutes - base))
        val raw = tanh(cfg.commuteAlpha * span) / ceiling
        val score = clamp(cfg.commuteFull * (1.0 - raw), 0.0, cfg.commuteFull)
        return Triple(round1(score), round1(total), breakdown + ("total_minutes" to fmt(total)))
    }

    /**
     * 解析薪资。
     *
     * @param text 文本
     */
    fun parseSalary(text: String): Pair<Double, Double>? {
        val range = Regex("""(\d+(?:\.\d+)?)\s*[kK千]?\s*[-~到至]\s*(\d+(?:\.\d+)?)\s*[kK千]?""").find(text)
        var (low, high) = if (range != null) {
            range.groupValues[1].toDouble() to range.groupValues[2].toDouble()
        } else {
            val single = Regex("""(\d+(?:\.\d+)?)\s*[kK千]?""").find(text) ?: return null
            val v = single.groupValues[1].toDouble()
            v to v
        }
        if (low > 100 || high > 100) { low /= 1000.0; high /= 1000.0 }   // 元 → k
        if (high < low) { val t = low; low = high; high = t }
        return low to high
    }

    /**
     * 薪资评分。
     *
     * @param text 文本
     * @param mode 模式
     */
    fun salaryScore(text: String, mode: String = "min"): Part {
        val (low, high) = parseSalary(text)
            ?: return Part(0.0, cfg.salaryMax, mapOf("error" to "薪资无法解析: $text"))
        val value = when (mode) {
            "mid" -> (low + high) / 2.0
            "max" -> high
            else -> low
        }
        val ceiling = tanh(cfg.salaryAlpha * (cfg.salaryFullK - cfg.salaryZeroK))
        val raised = tanh(cfg.salaryAlpha * (value - cfg.salaryZeroK))
        val score = if (raised <= 0) 0.0 else min(cfg.salaryMax, cfg.salaryMax * raised / ceiling)
        return Part(round1(score), cfg.salaryMax, mapOf(
            "range_k" to "${fmt(low)}k-${fmt(high)}k",
            "mode" to mode,
            "value_k" to fmt(value),
        ))
    }

    /** 待遇 40：insurance 5 + leave 15 + overtime 15 + allowance 5（上限均可配置）。 */
    fun benefitScore(b: BenefitInput): Part {
        val items = mapOf(
            "insurance" to clamp(b.insurance, 0.0, cfg.benefitInsuranceMax),
            "leave" to clamp(b.leave, 0.0, cfg.benefitLeaveMax),
            "overtime" to clamp(b.overtime, 0.0, cfg.benefitOvertimeMax),
            "allowance" to clamp(b.allowance, 0.0, cfg.benefitAllowanceMax),
        )
        val max = cfg.benefitInsuranceMax + cfg.benefitLeaveMax + cfg.benefitOvertimeMax + cfg.benefitAllowanceMax
        return Part(round1(items.values.sum()), max, items.mapValues { fmt(it.value) })
    }

    /** 附加分：五个布尔项各 2 分（可配置）。 */
    fun extraScore(totalMinutes: Double, input: Input): Part {
        val fit = input.fit
        val (matchLabel, matchHit) = if (fit != null) {
            "简历匹配度>=60%" to (fit >= cfg.fitThreshold)
        } else {
            "JD关键词命中>=3" to (input.keywordHits >= 3)
        }
        val checks = linkedMapOf(
            "双休" to input.doubleWeekend,
            "足额五险一金" to input.fullInsurance,
            "20~99人" to (input.companySize != null && input.companySize in 20..99),
            matchLabel to matchHit,
            "单程<=45分钟" to (totalMinutes <= 45.0),
        )
        val score = checks.values.count { it } * cfg.extraEach
        return Part(score, cfg.extraEach * 5,
            mapOf("hits" to checks.filterValues { it }.keys.joinToString("|"),
                "misses" to checks.filterValues { !it }.keys.joinToString("|")))
    }

    /**
     * 经验缩水系数。
     *
     * - 给了 [currentYears]：按「要求年限 − 我的年限」的差值曲线折损（[ExperienceRules]），
     *   要求 3-5 年取中位 4、1 年以下取 1、10 年以上取 10；
     * - 没给：退回旧的 BOSS 标签查表（兼容历史 scoring.json 与老调用方）。
     */
    fun experienceFactor(label: String?, currentYears: Double? = null): Pair<Double, String> {
        if (currentYears != null) {
            val required = ExperienceRules.requiredYears(label)
            val factor = ExperienceRules.factor(required, currentYears, cfg)
            return factor to ExperienceRules.note(label, required, currentYears, factor)
        }
        return legacyExperienceFactor(label)
    }

    /** 旧口径：识别 BOSS 标签；无法识别按 1.0 并注明。 */
    private fun legacyExperienceFactor(label: String?): Pair<Double, String> {
        val raw = label?.trim().orEmpty()
        if (raw.isEmpty()) return 1.0 to "未提供"
        val key = when {
            raw in setOf("经验不限", "不限经验", "不限") -> "不限"
            raw in setOf("在校", "在校/应届", "应届") -> "应届"
            raw == "1年以下" || raw == "1年以内" -> "1年以内"
            cfg.experienceFactors.containsKey(raw) -> raw
            else -> Regex("""(\d{1,2})""").find(raw)?.let { m ->
                val y = m.value.toDouble()
                when {
                    y <= 1 -> "不限"; y <= 3 -> "1-3年"; y <= 5 -> "3-5年"; y <= 10 -> "5-10年"; else -> "10年以上"
                }
            } ?: return 1.0 to "无法识别($raw)"
        }
        val f = cfg.experienceFactors[key] ?: 1.0
        return f to "$key → ×$f"
    }

    /**
     * verdict。
     *
     * @param total total 参数
     */
    fun verdict(total: Double): String = when {
        total >= cfg.tierDirect -> "极其合适：跳过确认，直接做定制稿"
        total >= cfg.tierKey -> "重点投：先弹确认框，确认后做定制稿"
        total >= cfg.tierMaybe -> "可投：先弹确认框"
        total >= cfg.tierWatch -> "观望：先弹确认框，大概率不投"
        else -> "不投：< ${cfg.tierWatch.toInt()} 绝对不合适，直接回绝"
    }

    /**
     * tier。
     *
     * @param total total 参数
     */
    fun tier(total: Double): String = when {
        total >= cfg.tierDirect -> "直接投"
        total >= cfg.tierKey -> "重点投"
        total >= cfg.tierMaybe -> "可投"
        total >= cfg.tierWatch -> "观望"
        else -> "回绝"
    }

    /**
     * 计算岗位匹配评分。
     *
     * @param input 输入 参数
     */
    fun score(input: Input): Output {
        val (cScore, totalMinutes, cDetail) = commuteScore(input)
        val commute = Part(cScore, cfg.commuteFull, cDetail)
        val benefit = benefitScore(input.benefit)
        val salary = salaryScore(input.salaryText, input.salaryMode)
        val extra = extraScore(totalMinutes, input)
        val total = commute.score + benefit.score + salary.score + extra.score
        val (factor, factorNote) = experienceFactor(input.experienceLabel, input.currentYears)
        val adjusted = round1(total * factor)
        return Output(
            commute, benefit, salary, extra,
            total = adjusted,
            maxTotal = cfg.commuteFull + cfg.benefitInsuranceMax + cfg.benefitLeaveMax +
                cfg.benefitOvertimeMax + cfg.benefitAllowanceMax + cfg.salaryMax + cfg.extraEach * 5,
            experienceFactor = factor,
            experienceNote = factorNote,
            verdict = verdict(adjusted),
            tier = tier(adjusted),
        )
    }

    /**
     * 格式化文本内容。
     *
     * @param v v 参数
     */
    private fun fmt(v: Double) = if (v == v.toLong().toDouble()) v.toLong().toString() else round1(v).toString()
    /**
     * round1。
     *
     * @param v v 参数
     */
    private fun round1(v: Double) = round(v * 10) / 10
}
