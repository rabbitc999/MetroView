package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 经验折损：年限取法 + 差值曲线。
 *
 * 口径来源（用户原话）：
 * - 要求 3~5 年 → 取平均数 4 代入
 * - 要求 1 年以下 → 取 1
 * - 要求 10 年以上 → 取 10
 * - 差值每多 1 年折得更狠，但最多折到 `1 − expPenaltyMax`
 */
class ExperienceRulesTest {

    private val cfg = ScoringConfig.DEFAULT

    // ==================== 要求年限取法 ====================

    /**
     * range。
     */
    @Test
    fun `range label takes midpoint`() {
        assertEquals(4.0, ExperienceRules.requiredYears("3-5年")!!, 1e-9)
        assertEquals(4.0, ExperienceRules.requiredYears("3~5年")!!, 1e-9)
        assertEquals(4.0, ExperienceRules.requiredYears("3至5年")!!, 1e-9)
    }

    /**
     * bound。
     */
    @Test
    fun `bound labels take edge value`() {
        assertEquals(1.0, ExperienceRules.requiredYears("1年以下")!!, 1e-9)
        assertEquals(1.0, ExperienceRules.requiredYears("1年以内")!!, 1e-9)
        assertEquals(10.0, ExperienceRules.requiredYears("10年以上")!!, 1e-9)
        assertEquals(5.0, ExperienceRules.requiredYears("5年以上")!!, 1e-9)
    }

    /**
     * unlimited。
     */
    @Test
    fun `unlimited and fresh grad`() {
        assertNull(ExperienceRules.requiredYears("经验不限"))
        assertNull(ExperienceRules.requiredYears("不限"))
        assertNull(ExperienceRules.requiredYears(""))
        assertNull(ExperienceRules.requiredYears(null))
        assertEquals(0.0, ExperienceRules.requiredYears("应届生")!!, 1e-9)
        assertEquals(0.0, ExperienceRules.requiredYears("在校/应届")!!, 1e-9)
    }

    /**
     * my。
     */
    @Test
    fun `my years parsing`() {
        assertEquals(0.0, ExperienceRules.currentYears("应届")!!, 1e-9)
        assertEquals(1.0, ExperienceRules.currentYears("1年")!!, 1e-9)
        assertEquals(2.0, ExperienceRules.currentYears("1-3年")!!, 1e-9)
        assertEquals(3.0, ExperienceRules.currentYears("3年")!!, 1e-9)
        assertNull(ExperienceRules.currentYears(""))
        assertNull(ExperienceRules.currentYears(null))
    }

    // ==================== 折损曲线 ====================

    /**
     * no。
     */
    @Test
    fun `no gap means no penalty`() {
        // 我 4 年 / 要求 4 年
        assertEquals(1.0, ExperienceRules.factor(4.0, 4.0, cfg), 1e-9)
        // 我 6 年 / 要求 4 年（超配）
        assertEquals(1.0, ExperienceRules.factor(4.0, 6.0, cfg), 1e-9)
    }

    /**
     * penalty。
     */
    @Test
    fun `penalty grows with gap and caps at max`() {
        // 同一份配置下差值越大系数越低
        val f1 = ExperienceRules.factor(1.0, 0.0, cfg)
        val f3 = ExperienceRules.factor(3.0, 0.0, cfg)
        val f5 = ExperienceRules.factor(5.0, 0.0, cfg)
        val f9 = ExperienceRules.factor(9.0, 0.0, cfg)
        assertTrue("f1=$f1 f3=$f3", f1 > f3)
        assertTrue("f3=$f3 f5=$f5", f3 > f5)
        assertTrue("f5=$f5 f9=$f9", f5 >= f9)
        // gap = expGapZero 时吃满折损，gap 再大也不会更低
        assertEquals(1.0 - cfg.expPenaltyMax, f5, 0.01)
        assertEquals(1.0 - cfg.expPenaltyMax, f9, 0.01)
        // 永远不会低于 1 − penaltyMax
        assertTrue(f9 >= 1.0 - cfg.expPenaltyMax - 1e-9)
    }

    /**
     * curve。
     */
    @Test
    fun `curve params are tunable`() {
        // 不允许折损
        val lenient = cfg.copy(expPenaltyMax = 0.0)
        assertEquals(1.0, ExperienceRules.factor(10.0, 0.0, lenient), 1e-9)
        // 折满（penaltyMax = 1 → 系数可到 0）
        val strict = cfg.copy(expPenaltyMax = 1.0, expGapZero = 3.0)
        assertEquals(0.0, ExperienceRules.factor(3.0, 0.0, strict), 0.01)
        // 陡度越大，同样的差值折得越狠
        val soft = cfg.copy(expAlpha = 0.1)
        val hard = cfg.copy(expAlpha = 0.8)
        assertTrue(
            ExperienceRules.factor(1.0, 0.0, hard) < ExperienceRules.factor(1.0, 0.0, soft)
        )
    }

    /**
     * unknown。
     */
    @Test
    fun `unknown requirement falls back to configured factor`() {
        assertEquals(cfg.expUnknownFactor, ExperienceRules.factor(null, 3.0, cfg), 1e-9)
        assertEquals(cfg.expUnknownFactor, ExperienceRules.factor(3.0, null, cfg), 1e-9)
        val keep = cfg.copy(expUnknownFactor = 1.0)
        assertEquals(1.0, ExperienceRules.factor(null, 3.0, keep), 1e-9)
    }

    /**
     * note。
     */
    @Test
    fun `note reads like a sentence`() {
        val note = ExperienceRules.note("3-5年", 4.0, 0.0, 0.6)
        assertTrue(note, note.contains("3-5年") && note.contains("4") && note.contains("差 4 年"))
        val noLimit = ExperienceRules.note("经验不限", null, 0.0, 1.0)
        assertTrue(noLimit, noLimit.contains("不限经验"))
    }
}
