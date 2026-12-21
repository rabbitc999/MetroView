package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 评分器单测：锚点数值直接对齐 boss-agent-cli score.py 的校准注释
 * （80 分钟 = 10 分、20 分钟满分、180 分钟 0 分、5k 生存线、8k=15 分、20k=20 分）。
 */
class JobScorerTest {

    private val scorer = JobScorer()

    /**
     * 输入。
     */
    private fun input(
        metroMinutes: Double = 0.0, stationKm: Double = 0.0, distanceKm: Double = 0.0,
        mode: JobScorer.CommuteMode = JobScorer.CommuteMode.METRO,
        salary: String = "15-30K",
    ) = JobScorer.Input(
        salaryText = salary,
        commuteMode = mode,
        metroMinutes = metroMinutes,
        stationKm = stationKm,
        distanceKm = distanceKm,
    )

    // ---------------- 通勤 ----------------
    /**
     * 通勤。
     */
    @Test
    fun `commute anchors match score py`() {
        // 20 分钟（0 地铁 + 0km，只有 20 分钟接驳基准）→ 满分 20
        val a = scorer.commuteScore(input(metroMinutes = 0.0, stationKm = 0.0))
        assertEquals(20.0, a.first, 0.05)
        // 80 分钟 = 10 分锚点：metro 60 + 接驳基准 20 = 80 分钟单程
        val b = scorer.commuteScore(input(metroMinutes = 60.0, stationKm = 0.0))
        assertEquals(80.0, b.second, 0.1)
        assertEquals(10.0, b.first, 0.1)
        // 3 小时 0 分
        val c = scorer.commuteScore(input(metroMinutes = 160.0, stationKm = 0.0))
        assertEquals(0.0, c.first, 0.05)
        // 接驳步行：0.8km 站距 → 0.8*10+20 = 28 分钟步行
        val d = scorer.commuteScore(input(metroMinutes = 30.0, stationKm = 0.8))
        assertEquals(58.0, d.second, 0.1)
    }

    /**
     * 步行。
     */
    @Test
    fun `walk mode second scheme`() {
        // 纯步行模式：2km → 2*12 + 10 = 34 分钟单程
        val r = scorer.commuteScore(input(distanceKm = 2.0, mode = JobScorer.CommuteMode.WALK))
        assertEquals(34.0, r.second, 0.1)
        assertEquals("纯步行", r.third["mode"])
        // 34 分钟通勤属于「可接受」区间：分数明显高于同距离地铁模式的均值锚点以上
        assertTrue(r.first > 10.0)
        // 10km 纯步行 = 130 分钟 → 接近 0 分
        val far = scorer.commuteScore(input(distanceKm = 10.0, mode = JobScorer.CommuteMode.WALK))
        assertTrue("far=${far.first}", far.first < 5.0)
        // 0.5km 纯步行 = 16 分钟 < base 20？base=10 → span=6 → 高分
        val near = scorer.commuteScore(input(distanceKm = 0.5, mode = JobScorer.CommuteMode.WALK))
        assertTrue(near.first > 18.0)
    }

    // ---------------- 薪资 ----------------
    /**
     * 薪资。
     */
    @Test
    fun `salary anchors`() {
        // 8k = 15 分（校准点）
        assertEquals(15.0, scorer.salaryScore("8-12K").score, 0.1)
        // 20k = 20 分（满分）
        assertEquals(20.0, scorer.salaryScore("20-40K").score, 0.1)
        // 4k 低于 5k 生存线 → 0
        assertEquals(0.0, scorer.salaryScore("4-6K").score, 0.1)
        // 元写法换算
        assertEquals(15.0, scorer.salaryScore("8000-12000").score, 0.1)
        // 无法解析
        assertEquals(0.0, scorer.salaryScore("面议").score, 0.001)
    }

    // ---------------- 待遇 / 附加 ----------------
    /**
     * benefit。
     */
    @Test
    fun `benefit and extra`() {
        val b = scorer.benefitScore(JobScorer.BenefitInput(insurance = 5.0, leave = 15.0, overtime = 15.0, allowance = 5.0))
        assertEquals(40.0, b.score, 0.01)
        // 超上限截断
        val b2 = scorer.benefitScore(JobScorer.BenefitInput(insurance = 99.0, leave = 8.0, overtime = 0.0, allowance = 0.0))
        assertEquals(13.0, b2.score, 0.01)
        // 附加：全中 = 10
        val e = scorer.extraScore(30.0, JobScorer.Input(
            salaryText = "15-30K", doubleWeekend = true, fullInsurance = true,
            companySize = 50, keywordHits = 4,
        ))
        assertEquals(10.0, e.score, 0.01)
    }

    // ---------------- 经验缩水 + 档位 ----------------
    /**
     * experience。
     */
    @Test
    fun `experience factor and tier`() {
        assertEquals(0.8 to "3-5年 → ×0.8", scorer.experienceFactor("3-5年"))
        assertEquals(1.0 to "未提供", scorer.experienceFactor(null))
        assertEquals(0.9, scorer.experienceFactor("1-3年").first, 1e-9)
        assertEquals(0.6, scorer.experienceFactor("5-10年").first, 1e-9)
        assertEquals("直接投", scorer.tier(85.0))
        assertEquals("重点投", scorer.tier(75.0))
        assertEquals("可投", scorer.tier(55.0))
        assertEquals("观望", scorer.tier(50.0))
        assertEquals("回绝", scorer.tier(30.0))
    }

    // ---------------- 经验差值曲线（新口径） ----------------
    /**
     * experience。
     */
    @Test
    fun `experience uses gap curve when my years known`() {
        // 我 0 年（应届）：要求越多年限折得越狠，3-5 年取中位 4
        val fresh = 0.0
        val f1 = scorer.experienceFactor("1年以下", fresh).first
        val f4 = scorer.experienceFactor("3-5年", fresh).first
        val f10 = scorer.experienceFactor("10年以上", fresh).first
        assertTrue("1年以下=$f1", f1 > 0.6)
        assertTrue("f1=$f1 f4=$f4", f1 > f4)
        assertTrue("f4=$f4 f10=$f10", f4 >= f10)
        // 1 年以下 → 差 1 年，不应折到「最多折」那么狠
        assertTrue("f1=$f1", f1 > 1.0 - ScoringConfig.DEFAULT.expPenaltyMax)

        // 我 4 年：3-5 年刚好满足 → 不打折（旧查表口径是 0.8）
        assertEquals(1.0, scorer.experienceFactor("3-5年", 4.0).first, 1e-9)
        // 我 4 年对 10 年以上 → 差 6 年，吃满折损
        assertEquals(
            1.0 - ScoringConfig.DEFAULT.expPenaltyMax,
            scorer.experienceFactor("10年以上", 4.0).first,
            0.01,
        )
        // 说明文字带上差值
        assertTrue(scorer.experienceFactor("3-5年", 1.0).second.contains("差 3 年"))
    }

    /**
     * tier。
     */
    @Test
    fun `tier no longer shrinks when i already meet the requirement`() {
        val base = JobScorer.Input(
            salaryText = "15-30K",
            experienceLabel = "3-5年",
            metroMinutes = 18.5,
            stationKm = 0.8,
            benefit = JobScorer.BenefitInput(insurance = 5.0, leave = 15.0, overtime = 15.0, allowance = 5.0),
            doubleWeekend = true,
            fullInsurance = true,
            companySize = 1000,
            keywordHits = 4,
        )
        val legacy = scorer.score(base)
        val met = scorer.score(base.copy(currentYears = 5.0))
        // 我 5 年满足要求 → 系数 1.0，总分高于旧查表口径（0.8）
        assertEquals(1.0, met.experienceFactor, 1e-9)
        assertTrue("legacy=${legacy.total} met=${met.total}", met.total > legacy.total)
    }

    // ---------------- 端到端 ----------------
    /**
     * 计算岗位匹配评分。
     */
    @Test
    fun `end to end score`() {
        // Anker 岗：15-30K、1-3年、地铁 18.5 分钟+0.8km 站距、待遇好、20-99 人
        val out = scorer.score(JobScorer.Input(
            salaryText = "15-30K",
            experienceLabel = "1-3年",
            metroMinutes = 18.5,
            stationKm = 0.8,
            benefit = JobScorer.BenefitInput(insurance = 5.0, leave = 15.0, overtime = 15.0, allowance = 5.0),
            doubleWeekend = true,
            fullInsurance = true,
            companySize = 1000,
            keywordHits = 4,
        ))
        // 通勤 46.5 分钟≈15.9 + 薪资 15k≈19.9 + 待遇 40 + 附加 6（非20~99人、单程>45）= 81.8 × 0.9 ≈ 73.6
        assertTrue("total=${out.total}", out.total > 70 && out.total < 80)
        assertEquals("重点投", out.tier)
        assertEquals(0.9, out.experienceFactor, 1e-9)
    }

    // ---------------- 口径动态配置 ----------------
    /**
     * scoring。
     */
    @Test
    fun `scoring config overrides apply`() {
        // 自定义口径：生存线 8k、薪资满分 30k、步行 15 分钟/km、经验不打折
        val cfg = ScoringConfig(
            salaryZeroK = 8.0, salaryFullK = 30.0, salaryAlpha = 0.32425,
            walkMinutesPerKm = 15.0, walkBaseMinutes = 5.0,
            experienceFactors = mapOf("1-3年" to 1.0),
        )
        val s = JobScorer(cfg)
        // 生存线抬到 8k：6k 在自定义口径下归零（默认口径 >0）——证明口径已动态生效
        val custom6 = s.salaryScore("6-10K").score
        val default6 = scorer.salaryScore("6-10K").score
        assertEquals(0.0, custom6, 0.01)
        assertTrue("default6=$default6", default6 > 0)
        // 1-3 年不再缩水
        assertEquals(1.0, s.experienceFactor("1-3年").first, 1e-9)
        // 纯步行 2km：2*15+5 = 35 分钟
        val w = s.commuteScore(input(distanceKm = 2.0, mode = JobScorer.CommuteMode.WALK))
        assertEquals(35.0, w.second, 0.1)
        // JSON 序列化往返
        val json = kotlinx.serialization.json.Json.encodeToString(ScoringConfig.serializer(), cfg)
        val back = ScoringConfig.fromJson(json)
        assertEquals(cfg.salaryZeroK, back.salaryZeroK, 1e-9)
        assertEquals(cfg.walkMinutesPerKm, back.walkMinutesPerKm, 1e-9)
        assertEquals(1.0, back.experienceFactors["1-3年"]!!, 1e-9)
        // 坏 JSON 兜底默认
        assertEquals(ScoringConfig.DEFAULT.salaryAlpha, ScoringConfig.fromJson("{{{bad").salaryAlpha, 1e-9)
    }

    // ---------------- 方向检测 ----------------
    /**
     * 方向。
     */
    @Test
    fun `direction detect matches boss-agent-cli`() {
        val embedded = "负责 MCU 平台应用程序开发，FreeRTOS 任务调度，UART/SPI/I2C 外设驱动"
        assertEquals("embedded", DirectionDetector.detect(embedded))
        val compiler = "维护编译器词法分析与 AST 优化，LLVM 后端代码生成"
        assertEquals("compiler", DirectionDetector.detect(compiler))
        val ai = "开发 Agent 工具链与 LLM 大模型接入，MCP 协议"
        assertEquals("ai", DirectionDetector.detect(ai))
        val backend = "Spring/SpringBoot 微服务，MyBatis + Redis + Kafka，MVC 分层，JVM 调优"
        assertEquals("backend", DirectionDetector.detect(backend))
        // 只有 1 个命中 → general
        assertEquals("general", DirectionDetector.detect("STM32 相关经验优先"))
        // 详情
        assertEquals(8, DirectionDetector.detail(embedded)["embedded"])
        assertNull(null)
    }
}
