package com.rabbitc.subway.jd.parse

/**
 * 本地匹配评分，口径对齐 boss-agent-cli `match_score.py`：
 * 城市 25 / 薪资 25 / 经验 20 / 学历 15 / 关键词 10 / 福利 5，封顶 100。
 *
 * criteria 来自 App 内「求职期望」设置；任一维度未配置则该维度不计分
 * （与 match_score 的 preferences 缺省行为一致）。
 */
object JdScore {

    /** 求职期望（用户设置）。salary 形如 "20-30K"。 */
    data class Criteria(
        val city: String? = null,
        val salary: String? = null,
        val experience: String? = null,
        val education: String? = null,
        val query: String? = null,
    )

    /**
     * 结果。
     */
    data class Result(
        val score: Int,
        val reasons: List<String>,
        val mismatches: List<String>,
    )

    private val EDU_ORDER = listOf(
        "初中及以下", "高中", "中专/中技", "大专", "本科", "硕士", "博士",
    )

    /**
     * 解析薪资range。
     *
     * @param s s 参数
     */
    fun parseSalaryRange(s: String?): Pair<Int, Int>? {
        if (s.isNullOrBlank()) return null
        val m = Regex("""(\d{1,3})\s*[-~]\s*(\d{1,3})\s*[Kk千]?""").find(s) ?: return null
        val a = m.groupValues[1].toIntOrNull() ?: return null
        val b = m.groupValues[2].toIntOrNull() ?: return null
        if (a > b) return null
        return a to b
    }

    /**
     * 计算岗位匹配评分。
     *
     * @param job job 参数
     * @param criteria criteria 参数
     */
    fun score(job: JdFields, criteria: Criteria): Result {
        val reasons = ArrayList<String>()
        val mismatch = ArrayList<String>()
        var score = 0

        // 城市 25
        val cityTarget = criteria.city?.trim().takeUnless { it.isNullOrEmpty() }
        if (cityTarget != null) {
            if (job.city?.contains(cityTarget) == true) {
                score += 25; reasons.add("城市匹配")
            } else mismatch.add("城市不匹配")
        }

        // 薪资 25
        val salTarget = criteria.salary?.trim().takeUnless { it.isNullOrEmpty() }
        if (salTarget != null) {
            val c = parseSalaryRange(job.salary)
            val r = parseSalaryRange(salTarget)
            if (c != null && r != null) {
                if (c.second >= r.first) {
                    score += 25; reasons.add("薪资满足预期")
                } else mismatch.add("薪资低于预期")
            }
        }

        // 经验 20
        val expTarget = criteria.experience?.trim().takeUnless { it.isNullOrEmpty() }
        if (expTarget != null) {
            if (job.experience != null && meetsExperience(job.experience!!, expTarget)) {
                score += 20; reasons.add("经验满足要求")
            } else mismatch.add("经验低于要求")
        }

        // 学历 15
        val eduTarget = criteria.education?.trim().takeUnless { it.isNullOrEmpty() }
        if (eduTarget != null) {
            if (job.education != null && meetsEducation(job.education!!, eduTarget)) {
                score += 15; reasons.add("学历满足要求")
            } else mismatch.add("学历低于要求")
        }

        // 关键词 10
        val q = criteria.query?.trim()?.lowercase().takeUnless { it.isNullOrEmpty() }
        if (q != null) {
            val titleText = (job.title ?: "") + " " + job.skills.joinToString(" ")
            if (titleText.lowercase().contains(q)) {
                score += 10; reasons.add("关键词直接命中")
            }
        }

        // 福利 5
        if (job.welfare.isNotEmpty()) {
            score += 5; reasons.add("福利信息完整")
        }

        return Result(minOf(score, 100), reasons, mismatch)
    }

    /** 经验阈值：要求 "3-5年" 时，JD 上限 >= 要求下限即满足（宽松口径，同 meets_experience_threshold 语义）。 */
    fun meetsExperience(jobExp: String, target: String): Boolean {
        val j = parseExpYears(jobExp)
        val t = parseExpYears(target)
        if (j == null || t == null) return true
        return j.second >= t.first
    }

    /**
     * 解析expyears。
     *
     * @param s s 参数
     */
    private fun parseExpYears(s: String): Pair<Int, Int>? {
        val m = Regex("""(\d{1,2})\s*[-~]\s*(\d{1,2})\s*年""").find(s)
        if (m != null) return (m.groupValues[1].toIntOrNull() ?: return null) to (m.groupValues[2].toIntOrNull() ?: return null)
        val m1 = Regex("""(\d{1,2})\s*年(以上|以内)?""").find(s)
        if (m1 != null) {
            val v = m1.groupValues[1].toIntOrNull() ?: return null
            return if (m1.groupValues[2] == "以内") 0 to v else v to 99
        }
        return null
    }

    /** 学历阈值：要求「本科」时，JD 学历等级 <= 要求等级即满足（要求越低越宽松）。 */
    fun meetsEducation(jobEdu: String, target: String): Boolean {
        val j = EDU_ORDER.indexOf(jobEdu.trim())
        val t = EDU_ORDER.indexOf(target.trim())
        if (j < 0 || t < 0) return true
        return j <= t
    }
}
