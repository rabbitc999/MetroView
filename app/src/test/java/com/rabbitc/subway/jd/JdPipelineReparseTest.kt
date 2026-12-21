package com.rabbitc.subway.jd

import com.rabbitc.subway.jd.parse.JdParser
import com.rabbitc.subway.jd.parse.JdRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「改识别原文 → 重新识别」的语义保护。
 *
 * 关键点：重解析只换 [JdRecord.fields] 与 [JdRecord.rawText]，用户在详情页做过的决定
 * （通勤口径、手填分钟、公司站、投递状态、已生成的招呼语与简历）必须原样留着——
 * 否则用户改一个错字，「已投」状态和辛苦生成的简历就一起没了。
 */
class JdPipelineReparseTest {

    private val original = """
        嵌入式Linux应用工程师
        深圳海清智元科技股份有限公司
        13-16K·13薪
        深圳·南山区·科技园
        1-3年 本科
        岗位职责：
        1. 负责嵌入式 Linux 应用开发与调试
        2. 熟悉 C/C++ 与多线程编程
    """.trimIndent()

    /**
     * 记录。
     */
    private fun record(): JdRecord {
        val fields = JdParser.parseText(original, JdRules.DEFAULT)
        return JdRecord(
            id = "fixed-id",
            fields = fields,
            rawText = original,
            source = JdRecord.SOURCE_SHOT,
            scoreTotal = 67.8,
            tier = "可投",
            mode = "MANUAL",
            manualStation = "高新南",
            manualMinutes = 45.0,
            status = JdRecord.STATUS_SENT,
            greeting = "你好，我是…",
            tailoredResumeMd = "# 简历",
            matchScore = 40,
        )
    }

    /**
     * reparse。
     */
    @Test
    fun `reparse replaces fields and raw text`() {
        val r = record()
        val fixed = original.replace("13-16K·13薪", "18-22K·14薪")
            .replace("1-3年", "3-5年")
            .replace("深圳·南山区·科技园", "深圳·福田区·车公庙")
        val out = JdPipeline.reparse(r, fixed, JdRules.DEFAULT)

        assertEquals(fixed, out.rawText)
        // 薪资/经验/位置都按新文本重来
        assertEquals("18-22K·14薪", out.fields.salary)
        assertEquals(18, out.fields.salaryMinK)
        assertEquals(22, out.fields.salaryMaxK)
        assertEquals(14, out.fields.salaryMonths)
        assertEquals("3-5年", out.fields.experience)
        assertEquals("福田区", out.fields.district)
        // AI 拿的是 jdText，它也得是新文本里的正文
        assertTrue(out.fields.jdText.orEmpty().contains("嵌入式 Linux 应用开发"))
    }

    /**
     * reparse。
     */
    @Test
    fun `reparse keeps user decisions`() {
        val r = record()
        val out = JdPipeline.reparse(r, original.replace("13-16K·13薪", "18-22K·14薪"))
        assertEquals(r.id, out.id)
        assertEquals(JdRecord.SOURCE_SHOT, out.source)
        assertEquals("MANUAL", out.mode)
        assertEquals("高新南", out.manualStation)
        assertEquals(45.0, out.manualMinutes, 0.0)
        assertEquals(JdRecord.STATUS_SENT, out.status)
        assertEquals("你好，我是…", out.greeting)
        assertEquals("# 简历", out.tailoredResumeMd)
        // 分数是快照，重解析不动它，等 analyze 重新写
        assertEquals(67.8, out.scoreTotal, 0.0)
        assertTrue(out.updatedAt >= r.updatedAt)
    }

    /**
     * reparse。
     */
    @Test
    fun `reparse with fewer lines clears what is gone`() {
        // 把薪资行删掉：salary 必须变成空，不能留着上一次的 13-16K
        val withoutSalary = original.lines().filterNot { it.contains("13-16K") }.joinToString("\n")
        val out = JdPipeline.reparse(record(), withoutSalary, JdRules.DEFAULT)
        assertEquals(null, out.fields.salary)
        assertEquals(null, out.fields.salaryMinK)
    }
}
