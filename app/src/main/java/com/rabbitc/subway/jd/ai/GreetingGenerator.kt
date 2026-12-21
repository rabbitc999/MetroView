package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import com.rabbitc.subway.jd.parse.DirectionDetector
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdTemplateRender
import com.rabbitc.subway.jd.parse.JdTemplates
import com.rabbitc.subway.jd.parse.UserProfile
import com.rabbitc.subway.jd.prompt.Prompts

/**
 * 招呼语生成：AI 主路径（DeepSeek）+ 模板降级（对齐 boss-agent-cli build_greeting）。
 *
 * AI 版会把「个人信息配置」（项目集/优势/期望）附进 prompt，按 JD 方向挑事实，
 * 输出格式同模板口径：第一段自我介绍 + 两段项目事实 + 结尾动作，附短版。
 *
 * 降级模板与 AI 提示词都来自 [JdTemplates]（`filesDir/jd/templates.json`，设置页可编辑），
 * 不传时用默认模板（等于改造前的写死文案）。
 */
class GreetingGenerator(
    private val client: AiClient? = null,
    private val endpoint: AiConfig? = null,
    private val templates: JdTemplates = JdTemplates.DEFAULT,
) {

    /**
     * 结果。
     */
    data class Result(val text: String, val source: String, val direction: String)

    /**
     * generate。
     *
     * @param jd jd 参数
     * @param profile 个人资料 参数
     * @param location 定位 参数
     */
    fun generate(jd: JdFields, profile: UserProfile, location: String? = null): Result {
        val corpus = (listOf(jd.jdText, jd.title, jd.company).filterNotNull() + jd.skills).joinToString("\n")
        val direction = DirectionDetector.detect(corpus)
        val ai = runCatching { aiGreeting(jd, profile, direction, location) }.getOrNull()
        if (!ai.isNullOrBlank()) return Result(ai, "ai", direction)
        return Result(templateGreeting(jd, profile, direction, location), "template", direction)
    }

    // ---------------- AI ----------------
    /**
     * ai问候语。
     *
     * @param jd jd 参数
     * @param profile 个人资料 参数
     * @param direction 方向 参数
     * @param location 定位 参数
     */
    private fun aiGreeting(jd: JdFields, profile: UserProfile, direction: String, location: String?): String? {
        val client = client ?: return null
        val ep = endpoint?.takeIf { it.apiKey.isNotBlank() } ?: return null
        val projects = profile.projects.filter { p ->
            p.tags.any { tag -> DirectionDetector.detail(jd.jdText ?: "").keys.any { tag.contains(it, true) } } ||
                (jd.jdText?.contains(p.name, ignoreCase = true) == true)
        }.ifEmpty { profile.projects.take(2) }

        val system = JdTemplateRender.prompt(templates.greetingAiSystem, jd, profile, direction, location)
        // user 段（JD 事实 / 我的素材 / 候选项目集）全部由模板拼，空字段的块在模板里就消失了
        val user = Prompts.greetingUser(jd, profile, direction, location, projects)
        return client.complete(ep, listOf(
            AiClient.Message("system", system),
            AiClient.Message("user", user),
        )).trim()
    }

    // ---------------- 模板降级（boss-agent-cli build_greeting 口径，模板可编辑） ----------------
    /**
     * 模板问候语。
     *
     * @param jd jd 参数
     * @param profile 个人资料 参数
     * @param direction 方向 参数
     * @param location 定位 参数
     */
    fun templateGreeting(jd: JdFields, profile: UserProfile, direction: String, location: String?): String =
        JdTemplateRender.greeting(templates, jd, profile, direction, location)
}
