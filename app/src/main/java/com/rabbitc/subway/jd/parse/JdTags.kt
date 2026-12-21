package com.rabbitc.subway.jd.parse

/** 标签行清洗：拆 OCR 分隔符、去空串、去纯标点与“无/暂无”这类占位。 */
object JdTags {

    private val STRONG_SEP = Regex("[|｜、]+")
    private val SPLIT = Regex("[|｜、,，·•]+")
    private val EDGE = " \t·•-—/|｜,，、"
    private val EMPTY_WORDS = setOf("无", "暂无", "不限", "其他", "若干", "面议")

    /** `STM32,|,计算机相关专业` → `["STM32", "计算机相关专业"]`；普通句子仍按空白拆。 */
    fun split(line: String): List<String> {
        val strong = STRONG_SEP.containsMatchIn(line)
        val parts = if (strong) line.split(SPLIT) else line.split(Regex("\\s+"))
        return parts.map { it.trim { c -> c in EDGE } }
            .filter { useful(it) }
            .distinct()
    }

    /**
     * 清洗tags。
     *
     * @param items items 参数
     */
    fun cleanTags(items: List<String>): List<String> =
        items.flatMap { split(it) }
            .map { it.trim { c -> c in EDGE } }
            .filter { useful(it) }
            .distinct()

    /** 职责/要求是句子，只去项目符号和空行，不按逗号切。 */
    fun cleanLines(items: List<String>): List<String> =
        items.map { it.trim().trimStart('·', '•', '-', '—', '*', ' ') }
            .filter { it.isNotBlank() && it.length >= 2 }
            .distinct()

    /**
     * useful。
     *
     * @param s s 参数
     */
    private fun useful(s: String): Boolean =
        s.isNotBlank() &&
            s.length <= 40 &&
            s.any { it.isLetterOrDigit() } &&
            s !in EMPTY_WORDS
}
