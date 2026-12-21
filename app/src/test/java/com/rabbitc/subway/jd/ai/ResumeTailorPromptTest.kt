package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdTemplates
import com.rabbitc.subway.jd.parse.UserProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 简历定制的**离线**测试：不调 API，只验证发给 AI 的消息组装。
 *
 * 覆盖两件 1.1.4 的口径：
 * 1. JD **原文**必须整段出现在消息里（只用解析出的 jdText 会丢要求/加分项）；
 * 2. 原文要标明是粘贴/识别文本、可能不准，且这句话和「最多 4 个项目」都写在
 *    **可编辑的提示词**里（templates.json），不是代码里写死。
 */
class ResumeTailorPromptTest {

    /** 记录请求体、返回假回复的客户端，用来截获真正发出去的内容。 */
    private class CaptureClient : AiClient() {
        var lastBody: String? = null
        /**
         * 标记任务完成并收尾。
         *
         * @param endpoint endpoint 参数
         * @param messages messages 参数
         */
        override fun complete(endpoint: AiConfig, messages: List<AiClient.Message>): String {
            lastBody = Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(AiClient.Message.serializer()),
                messages,
            )
            return "# 假简历\n## 项目经历\n"
        }
    }

    /**
     * 返回当前接口配置。
     */
    private fun endpoint() = AiConfig(apiKey = "test-key")

    /**
     * jd。
     */
    private fun jd() = JdFields(
        title = "嵌入式软件工程师",
        salary = "15-30K·16薪",
        company = "安克创新",
        skills = listOf("C/C++", "RTOS"),
        // 解析器只抽到一段，原文里还有「加分项」没被抽出来——这正是要原文的理由
        jdText = "负责嵌入式软件方案设计与开发",
    )

    private val rawOcr = """
        嵌入式软件工程师
        岗 岗位职责：
        - 负责嵌入式软件方案设计与开发，对整机功能、稳定性与性能负责
        任职要求：
        - 熟悉 C/C++ 基础、操作系统、数据结构
        - 加分项：有 Mesh 组网经验者优先
    """.trimIndent()

    private val mainMd = """
        # 张三
        ## 项目经历
        ### 项目甲 | 2024年01月 | 2024年12月
        - 做了甲
    """.trimIndent()

    /**
     * raw。
     */
    @Test
    fun `raw jd text is sent whole with text caveat`() {
        val client = CaptureClient()
        val tailor = ResumeTailor(client, endpoint(), JdTemplates.DEFAULT)
        tailor.tailor(jd(), UserProfile(), mainMd, rawJdText = rawOcr)

        val body = client.lastBody ?: error("没有发出请求")
        // 原文整段在位（包括解析器没抽到的加分项）
        assertTrue("应包含原文里的加分项", body.contains("加分项：有 Mesh 组网经验者优先"))
        assertTrue("应包含原文开头", body.contains("嵌入式软件工程师"))
        // 明确标注是粘贴/识别文本、可能不准
        assertTrue("应说明文本来源", body.contains("粘贴或识别"))
        assertTrue("应说明可能不准确", body.contains("错字"))
        // 原文用分隔标记包起来，避免与主稿混淆
        assertTrue(body.contains("===== 原文开始 ====="))
        assertTrue(body.contains("===== 原文结束 ====="))
        // 主稿仍然完整
        assertTrue(body.contains("项目甲"))
    }

    /**
     * raw。
     */
    @Test
    fun `raw text wins over parsed jdText`() {
        val client = CaptureClient()
        val tailor = ResumeTailor(client, endpoint(), JdTemplates.DEFAULT)
        tailor.tailor(jd(), UserProfile(), mainMd, rawJdText = rawOcr)
        val body = client.lastBody ?: error("没有发出请求")
        // 解析出的那一段本来就包含在原文里，这里只断言原文的独有内容在位
        assertTrue(body.contains("有 Mesh 组网经验者优先"))
    }

    /**
     * falls。
     */
    @Test
    fun `falls back to parsed jdText when raw is blank`() {
        val client = CaptureClient()
        val tailor = ResumeTailor(client, endpoint(), JdTemplates.DEFAULT)
        tailor.tailor(jd(), UserProfile(), mainMd, rawJdText = "  ")
        val body = client.lastBody ?: error("没有发出请求")
        assertTrue("应回落到解析出的正文", body.contains("负责嵌入式软件方案设计与开发"))
    }

    /**
     * 默认。
     */
    @Test
    fun `default prompt allows up to 4 projects and mentions text caveat`() {
        val sys = JdTemplates.DEFAULT.resumeAiSystem
        assertTrue("默认提示词应写明最多 4 个项目", sys.contains("最多 4 个"))
        assertTrue("默认提示词应提到 JD 原文粘贴/识别、可能不准", sys.contains("粘贴或识别"))
        // 旧的「1~3 个」与「截图/PDF 识别（OCR）」口径都必须已去掉
        assertFalse("不应再限制 1~3 个", sys.contains("1~3 个"))
        assertFalse("OCR 功能已下线，不应再写死 OCR 来源", sys.contains("截图/PDF"))
    }

    /**
     * legacy。
     */
    @Test
    fun `legacy saved default is migrated to new default`() {
        // 老用户 templates.json 里钉着的是旧默认值（用户没改过）
        val legacy = JdTemplates(resumeAiSystem = LEGACY_RESUME_PROMPT_FOR_TEST)
        val json = JdTemplates.toJson(legacy)
        val loaded = JdTemplates.fromJson(json)
        assertEquals(JdTemplates.DEFAULT.resumeAiSystem, loaded.resumeAiSystem)
    }

    /**
     * legacy。
     */
    @Test
    fun `legacy v2 saved default is migrated to new default`() {
        // 1.1.4~1.3.0 的用户钉着的是含「截图/PDF 识别（OCR）」的旧默认
        val legacy = JdTemplates(resumeAiSystem = LEGACY_RESUME_PROMPT_V2_FOR_TEST)
        val json = JdTemplates.toJson(legacy)
        val loaded = JdTemplates.fromJson(json)
        assertEquals(JdTemplates.DEFAULT.resumeAiSystem, loaded.resumeAiSystem)
    }

    /**
     * 用户。
     */
    @Test
    fun `user edited prompt is never overwritten`() {
        val custom = "我自己的提示词：随便挑项目"
        val loaded = JdTemplates.fromJson(JdTemplates.toJson(JdTemplates(resumeAiSystem = custom)))
        assertEquals(custom, loaded.resumeAiSystem)
    }

    /**
     * 提示词。
     */
    @Test
    fun `prompt is user editable via templates json`() {
        val custom = JdTemplates(resumeAiSystem = "最多挑 2 个项目，其余忽略")
        val client = CaptureClient()
        ResumeTailor(client, endpoint(), custom).tailor(jd(), UserProfile(), mainMd, rawJdText = rawOcr)
        val body = client.lastBody ?: error("没有发出请求")
        val msgs = Json.parseToJsonElement(body).jsonArray
        val system = msgs.first { it.jsonObject["role"]?.jsonPrimitive?.content == "system" }
            .jsonObject["content"]!!.jsonPrimitive.content
        assertEquals("最多挑 2 个项目，其余忽略", system.trim())
    }

    private companion object {
        /** 与 JdTemplates 里两份旧默认同文（同模块 internal 常量，直接引用保证不漂移）。 */
        val LEGACY_RESUME_PROMPT_FOR_TEST = com.rabbitc.subway.jd.parse.LEGACY_RESUME_SYSTEM_V1
        val LEGACY_RESUME_PROMPT_V2_FOR_TEST = com.rabbitc.subway.jd.parse.LEGACY_RESUME_SYSTEM_V2
    }
}
