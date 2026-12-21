package com.rabbitc.subway.jd.parse

/**
 * 地址兜底提取：模型没给 address 时，从原文里按三条路径找。
 *
 * 1. 显式标签：「地址 / 工作地址 / 上班地点 / 面试地址」后面的值；
 * 2. 带街道级关键词的整行：路/街/道/号/大厦/广场/园区/科创城/科技园/工业园/楼/层；
 * 3. 以上都没有时返回 null，交给通勤解析退到商圈/区名/站名直配。
 *
 * 只是「深圳·南山区」这种城市行政区划不算详细地址，避免和 location 重复。
 */
object JdAddress {

    private val LABEL = Regex(
        "(?i)(?:公司|工作|上班|办公|面试|应聘)?地址\\s*[:：]\\s*(.{2,100})",
    )
    private val LABEL_ONLY = Regex("(?i)^(?:公司|工作|上班|办公|面试|应聘)?地址\\s*[:：]?\\s*$")

    private val STREET_WORDS = listOf(
        "路", "街", "大道", "号", "大厦", "广场", "园区", "科创城", "科技园", "工业园",
        "产业园", "中心", "大楼", "楼", "层", "室", "栋", "座", "基地",
    )
    private val BAD_WORDS = listOf(
        "薪资", "经验", "学历", "邮箱", "电话", "网址", "福利", "职责", "要求",
        "发布时间", "截止", "招聘", "人数", "双休", "五险",
    )

    /**
     * extract。
     *
     * @param text 文本
     */
    fun extract(text: String): String? {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        return labeled(lines) ?: scoredLine(lines)
    }

    /** 标签优先；标签后面为空时取下一行（截图转文字经常把值换到下一行）。 */
    private fun labeled(lines: List<String>): String? {
        lines.forEachIndexed { i, line ->
            LABEL.find(line)?.groupValues?.getOrNull(1)?.let { value ->
                clean(value)?.let { return it }
            }
            if (LABEL_ONLY.matches(line)) {
                lines.getOrNull(i + 1)?.let { next ->
                    clean(next)?.let { return it }
                }
            }
        }
        return null
    }

    /** 无标签时按「街道级关键词 + 城市/区」给每行打分，取最高分且过阈值的一行。 */
    private fun scoredLine(lines: List<String>): String? {
        var best: String? = null
        var bestScore = 0
        for (line in lines) {
            if (line.length !in 4..120) continue
            if (BAD_WORDS.any { line.contains(it) }) continue
            val streetHits = STREET_WORDS.count { line.contains(it) }
            if (streetHits == 0) continue
            var score = streetHits
            if (CITY.containsMatchIn(line)) score += 2
            if (DISTRICT.containsMatchIn(line)) score += 2
            if (line.startsWith("广东省") || line.startsWith("深圳市")) score += 1
            if (score > bestScore) {
                bestScore = score
                best = line
            }
        }
        return if (bestScore >= 3) best?.let { clean(it) } else null
    }

    private val CITY = Regex("(?:北京|上海|广州|深圳|天津|重庆|成都|南京|苏州|杭州|武汉|西安|郑州|合肥|徐州|东莞|佛山|长沙|宁波|青岛|厦门|福州|昆明|南昌|无锡|常州|温州|珠海|中山|惠州)")
    private val DISTRICT = Regex("(?:区|县|镇|街道)")

    /**
     * 清洗。
     *
     * @param raw raw 参数
     */
    private fun clean(raw: String): String? {
        val v = raw.trim()
            .trim('：', ':', ' ', '，', ',', '。')
            .replace(Regex("\\s+"), " ")
        if (v.length < 4) return null
        if (BAD_WORDS.any { v.contains(it) }) return null
        // 纯行政区划/纯商圈不算详细地址
        if (!STREET_WORDS.any { v.contains(it) }) return null
        return v
    }
}
