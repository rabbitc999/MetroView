package com.rabbitc.subway.jd.parse

import kotlin.math.round
import kotlin.math.tanh

/**
 * 经验匹配规则：把「岗位要求经验」和「我的经验」都折算成年数，按差值给折损系数。
 *
 * 要求年限的取法（用户口径）：
 * - `3-5年` → 取中位数 **4**
 * - `1年以下` → 取上界 **1**
 * - `10年以上` → 取下界 **10**
 * - `经验不限` / 无法识别 → 不折损
 *
 * 折损曲线与通勤同思路，用 tanh 收口：
 * `factor = 1 − penaltyMax × tanh(α·gap) / tanh(α·gapZero)`，gap = 要求 − 我的（>0 才折）。
 * 参数见 [ScoringConfig.expPenaltyMax] / [expGapZero] / [expAlpha]，可在设置页调。
 */
object ExperienceRules {

    /**
     * 岗位要求年限；null 表示「不限/无法识别」，此时不折损。
     *
     * 解析顺序：先按区间（`a-b年`）取中点，再按 `a年以上` / `a年以下` 取边界，
     * 最后处理「不限 / 应届 / 在校」这类文字标签。
     */
    fun requiredYears(label: String?): Double? {
        val raw = label?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (raw.contains("不限") || raw.contains("无经验") || raw.contains("不限经验")) return null
        if (raw.contains("应届") || raw.contains("在校")) return 0.0
        if (raw.contains("1年以内") || raw.contains("1年以下")) return 1.0

        // a-b年（含 3~5 / 3至5）
        Regex("""(\d{1,2}(?:\.\d)?)\s*[-~–—至]\s*(\d{1,2}(?:\.\d)?)""").find(raw)?.let { m ->
            val a = m.groupValues[1].toDoubleOrNull() ?: return@let
            val b = m.groupValues[2].toDoubleOrNull() ?: return@let
            return (a + b) / 2
        }
        // a年以上 / a年以上经验
        Regex("""(\d{1,2}(?:\.\d)?)\s*年以上""").find(raw)?.let { m ->
            return m.groupValues[1].toDoubleOrNull()
        }
        // a年以下
        Regex("""(\d{1,2}(?:\.\d)?)\s*年以下""").find(raw)?.let { m ->
            return m.groupValues[1].toDoubleOrNull()
        }
        // 单个年数
        Regex("""(\d{1,2}(?:\.\d)?)\s*年""").find(raw)?.let { m ->
            return m.groupValues[1].toDoubleOrNull()
        }
        return null
    }

    /**
     * 「我的经验」文字 → 年数。
     *
     * 支持 `应届`（0）、`1年`、`1-3年`（取中点 2）、`3~5年`、纯数字；
     * 无法识别返回 null（调用方退回旧的标签查表口径）。
     */
    fun currentYears(text: String?): Double? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (raw.contains("应届") || raw.contains("在校") || raw == "无" || raw.contains("实习")) return 0.0
        Regex("""(\d{1,2}(?:\.\d)?)\s*[-~–—至]\s*(\d{1,2}(?:\.\d)?)""").find(raw)?.let { m ->
            val a = m.groupValues[1].toDoubleOrNull() ?: return@let
            val b = m.groupValues[2].toDoubleOrNull() ?: return@let
            return (a + b) / 2
        }
        Regex("""(\d{1,2}(?:\.\d)?)""").find(raw)?.let { m ->
            return m.groupValues[1].toDoubleOrNull()
        }
        return null
    }

    /** 折损系数：gap ≤ 0 → 1.0；gap 越大系数越低，最低 `1 − penaltyMax`。 */
    fun factor(required: Double?, current: Double?, cfg: ScoringConfig): Double {
        if (required == null || current == null) return cfg.expUnknownFactor
        val gap = required - current
        if (gap <= 0.0) return 1.0
        val denom = tanh(cfg.expAlpha * cfg.expGapZero).takeIf { it > 0.0 } ?: return 1.0
        val ratio = tanh(cfg.expAlpha * gap) / denom
        val penalty = cfg.expPenaltyMax * ratio.coerceIn(0.0, 1.0)
        return round((1.0 - penalty) * 100) / 100.0
    }

    /** 说明文字：「3-5年 ≈ 4年 − 我 0年 → ×0.71」。 */
    fun note(label: String?, required: Double?, current: Double?, factor: Double): String {
        if (required == null) return "${label ?: "未提供"} → 不限经验，×1.0"
        if (current == null) return "${label ?: "未提供"} → 缺我的经验年限，×$factor"
        val gap = required - current
        val rel = if (gap > 0) "差 ${fmt(gap)} 年" else "满足"
        return "${label ?: "未提供"} ≈ ${fmt(required)} 年 · 我 ${fmt(current)} 年 · $rel → ×$factor"
    }

    /**
     * 格式化文本内容。
     *
     * @param v v 参数
     */
    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else (round(v * 10) / 10).toString()
}
