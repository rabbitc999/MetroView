package com.rabbitc.subway.jd

import com.rabbitc.subway.jd.commute.JdCommute
import com.rabbitc.subway.jd.parse.DirectionDetector
import com.rabbitc.subway.jd.parse.ExperienceRules
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdScore
import com.rabbitc.subway.jd.parse.JobScorer
import com.rabbitc.subway.jd.parse.ScoringConfig
import com.rabbitc.subway.jd.parse.UserProfile

/**
 * 一条 JD 的完整评估结果：通勤结论 + 90 分制工作评分 + 100 分制简历匹配 + 方向判定。
 *
 * 两个分数口径不同，别混着看：
 * - [score] 回答「这份工作值不值得投」（通勤/待遇/薪资/附加）；
 * - [match] 回答「我的简历和它像不像」（城市/薪资/经验/学历/关键词/福利）。
 */
data class JdAnalysis(
    val fields: JdFields,
    val commute: JdCommute,
    val score: JobScorer.Output,
    val match: JdScore.Result,
    val direction: String,
    val directionDetail: Map<String, Int>,
    val mode: JobScorer.CommuteMode,
)

/**
 * 把「解析结果 + 通勤结论 + 用户配置」拼成评分器入参。
 *
 * 福利（待遇 40 分）全部从 JD 文本里识别关键词，识别不到就记 0 分——宁可低分也不编数字，
 * 用户可在详情页手工勾选后重算。
 */
object JdAnalyzer {

    /** 各方向的展示名。 */
    val DIRECTION_LABELS = mapOf(
        "embedded" to "嵌入式",
        "compiler" to "编译器/工具链",
        "ai" to "AI 应用",
        "backend" to "后端",
        "general" to "通用",
    )

    /**
     * 方向标签。
     *
     * @param key 键
     */
    fun directionLabel(key: String): String = DIRECTION_LABELS[key] ?: key

    /** JD 正文（标题 + 职责 + 要求 + 原文），用于方向识别与关键词命中。 */
    fun corpus(fields: JdFields): String = buildString {
        fields.title?.let { append(it).append('\n') }
        if (fields.responsibilities.isNotEmpty()) append(fields.responsibilities.joinToString("\n")).append('\n')
        if (fields.requirements.isNotEmpty()) append(fields.requirements.joinToString("\n")).append('\n')
        fields.jdText?.let { append(it) }
    }

    /** 从福利标签 + 正文识别待遇四维（五险一金 / 假期 / 加班 / 补贴）。 */
    fun benefitInput(fields: JdFields, cfg: ScoringConfig = ScoringConfig.DEFAULT): JobScorer.BenefitInput {
        val tags = fields.welfare.joinToString("|")
        val body = listOf(fields.jdText.orEmpty(), fields.title.orEmpty()).joinToString("|")
        val text = "$tags|$body"

        val insurance = when {
            text.contains("六险一金") -> cfg.benefitInsuranceMax
            text.contains("五险一金") -> cfg.benefitInsuranceMax - 1.0
            text.contains("五险") -> cfg.benefitInsuranceMax - 2.0
            else -> 0.0
        }.let { base ->
            val extra = if (text.contains("补充医疗") || text.contains("商业保险")) 1.0 else 0.0
            (base + extra).coerceAtMost(cfg.benefitInsuranceMax)
        }

        val leave = when {
            text.contains("大小周") -> cfg.benefitLeaveMax * 0.55
            text.contains("单休") -> cfg.benefitLeaveMax * 0.2
            text.contains("双休") -> cfg.benefitLeaveMax
            else -> 0.0
        }.let { base ->
            val extra = if (text.contains("弹性工作") || text.contains("带薪年假")) 2.0 else 0.0
            (base + extra).coerceAtMost(cfg.benefitLeaveMax)
        }

        val overtime = when {
            text.contains("不加班") || text.contains("无加班") || text.contains("准点下班") -> cfg.benefitOvertimeMax
            text.contains("加班少") || text.contains("偶尔加班") -> cfg.benefitOvertimeMax * 0.7
            text.contains("996") || text.contains("加班多") || text.contains("经常加班") -> cfg.benefitOvertimeMax * 0.2
            else -> 0.0
        }.let { base ->
            val extra = if (text.contains("加班补助") || text.contains("加班费")) 2.0 else 0.0
            (base + extra).coerceAtMost(cfg.benefitOvertimeMax)
        }

        val allowanceKeys = listOf(
            "年终奖", "餐补", "交通补贴", "房补", "股票", "期权", "体检", "团建", "节日福利",
        )
        val allowance = allowanceKeys.count { text.contains(it) }.toDouble()
            .coerceAtMost(cfg.benefitAllowanceMax)

        return JobScorer.BenefitInput(insurance, leave, overtime, allowance)
    }

    /** 公司规模标签 → 人数近似（"20-99人" → 60，"10000人以上" → 10000）。 */
    fun parseCompanySize(label: String?): Int? {
        val raw = label?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val nums = Regex("""\d+""").findAll(raw).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.isEmpty()) return null
        return if (nums.size >= 2) (nums[0] + nums[1]) / 2 else nums[0]
    }

    /** 简历匹配口径的求职期望，全部来自用户配置。 */
    fun criteriaOf(profile: UserProfile): JdScore.Criteria = JdScore.Criteria(
        city = profile.expectCity,
        salary = profile.expectSalary,
        experience = profile.expectExperience,
        education = profile.expectEducation,
        query = profile.expectKeywords,
    )

    /**
     * 综合评估。
     *
     * @param mode 通勤模式：METRO 用 [JdCommute.metroMinutes]，WALK 用 [JdCommute.homeToCompanyKm]，
     *             MANUAL 直接用 [manualMinutes]（不查地铁数据）
     */
    fun evaluate(
        fields: JdFields,
        commute: JdCommute,
        profile: UserProfile,
        mode: JobScorer.CommuteMode = JobScorer.CommuteMode.METRO,
        cfg: ScoringConfig = ScoringConfig.DEFAULT,
        manualMinutes: Double = 0.0,
    ): JdAnalysis {
        val scorer = JobScorer(cfg)
        val corpus = corpus(fields)
        val tagsHit = profile.preferredTags.count { it.isNotBlank() && corpus.contains(it, ignoreCase = true) }

        val input = JobScorer.Input(
            salaryText = fields.salary.orEmpty(),
            experienceLabel = fields.experience,
            commuteMode = mode,
            // totalMinutes 已含两端步行，这里只传列车时间，步行由评分器按 stationKm 再加一次
            metroMinutes = commute.metroMinutes,
            stationKm = commute.stationKm,
            distanceKm = commute.homeToCompanyKm,
            manualMinutes = manualMinutes,
            benefit = benefitInput(fields, cfg),
            doubleWeekend = hasWeekend(fields),
            fullInsurance = hasFullInsurance(fields),
            companySize = parseCompanySize(fields.companyScale),
            keywordHits = tagsHit,
            salaryMode = "min",
            // 「我的经验」取简历配置里的工作经验（应届=0），走差值曲线
            currentYears = ExperienceRules.currentYears(profile.workYears)
                ?: ExperienceRules.currentYears(profile.expectExperience),
        )
        // 通勤本身没算出来（城市不符/未配住处）时不能用 0 分钟骗满分，按零分处理
        val score = if (commute.ok) scorer.score(input) else scorer.score(
            input.copy(
                commuteMode = mode,
                metroMinutes = cfg.commuteZeroMinutes,
                distanceKm = 999.0,
                manualMinutes = cfg.commuteZeroMinutes,
            )
        )

        return JdAnalysis(
            fields = fields,
            commute = commute,
            score = score,
            match = JdScore.score(fields, criteriaOf(profile)),
            direction = DirectionDetector.detect(corpus),
            directionDetail = DirectionDetector.detail(corpus),
            mode = mode,
        )
    }

    /**
     * 判断weekend是否成立。
     *
     * @param fields fields 参数
     */
    private fun hasWeekend(fields: JdFields): Boolean {
        val text = fields.welfare.joinToString("|") + "|" + fields.jdText.orEmpty()
        if (text.contains("大小周") || text.contains("单休")) return false
        return text.contains("双休")
    }

    /**
     * 判断fullinsurance是否成立。
     *
     * @param fields fields 参数
     */
    private fun hasFullInsurance(fields: JdFields): Boolean {
        val text = fields.welfare.joinToString("|") + "|" + fields.jdText.orEmpty()
        return text.contains("五险一金") || text.contains("六险一金")
    }
}
