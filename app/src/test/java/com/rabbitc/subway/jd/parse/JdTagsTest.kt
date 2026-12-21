package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** OCR 标签行清洗：分隔符拆分、空标签与占位词过滤。 */
class JdTagsTest {

    /**
     * splits。
     */
    @Test
    fun `splits pipe and comma stm32 row`() {
        assertEquals(
            listOf("STM32", "计算机相关专业"),
            JdTags.split("STM32,|,计算机相关专业"),
        )
    }

    /**
     * dedupes。
     */
    @Test
    fun `dedupes and drops empty or placeholder tags`() {
        assertEquals(
            listOf("C", "FreeRTOS", "双休"),
            JdTags.cleanTags(listOf("C,,|,FreeRTOS", "|", "无", "暂无", "双休", "C")),
        )
    }

    /**
     * keeps。
     */
    @Test
    fun `keeps requirement sentences intact`() {
        assertEquals(
            listOf("负责固件开发，调试与维护", "熟悉 C 语言"),
            JdTags.cleanLines(listOf("· 负责固件开发，调试与维护", "- 熟悉 C 语言", "   ")),
        )
    }

    /**
     * skill。
     */
    @Test
    fun `skill row in jd parser handles ocr separators`() {
        val text = """
            嵌入式软件工程师
            15-25K
            深圳·南山区
            职位详情
            STM32,|,计算机相关专业
            职责描述
            负责固件开发
        """.trimIndent()
        val fields = JdParser.parseText(text)
        assertTrue(fields.skills.contains("STM32"))
        assertTrue(fields.skills.contains("计算机相关专业"))
    }
}
