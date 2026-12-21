package com.rabbitc.subway.jd.parse

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** AI 端点配置（DeepSeek 等 OpenAI 兼容服务）。 */
@Serializable
data class AiConfig(
    val baseUrl: String = "https://api.deepseek.com",
    val model: String = "deepseek-flash",
    val temperature: Double = 0.7,
    val maxOutputTokens: Int = 4096,
    /** 提供方标识，压缩策略按 {provider, model} 精确匹配；旧配置缺省不影响行为。 */
    val provider: String = "",
    /** 不落库：运行时传入（设置页/环境变量）。 */
    val apiKey: String = "",
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * 从 JSON 字符串反序列化。
         *
         * @param text 文本
         */
        fun fromJson(text: String?): AiConfig =
            if (text.isNullOrBlank()) AiConfig()
            else runCatching { json.decodeFromString(serializer(), text) }.getOrDefault(AiConfig())
    }
}

/**
 * 个人配置持久化（profile.json / ai.json / scoring.json / resume_main.md）。
 *
 * 目录约定：
 * - Android App：context.filesDir/config/
 * - JVM 测试/桌面：任意目录
 */
class ProfileStore(
    dir: File,
    private val defaultResumeMd: () -> String,
) {
    private val dir = dir.apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    // ---- 个人信息 / 项目集 / 偏好 ----
    /**
     * 加载个人资料。
     */
    fun loadProfile(): UserProfile =
        runCatching {
            json.decodeFromString(UserProfile.serializer(), dir.resolve("profile.json").readText())
        }.getOrElse { UserProfile() }

    /**
     * 保存个人档案。
     *
     * @param p p 参数
     */
    fun saveProfile(p: UserProfile) {
        dir.resolve("profile.json").writeText(json.encodeToString(UserProfile.serializer(), p))
    }

    // ---- AI 端点（key 不落库时也可传 env）----
    /**
     * 加载ai配置。
     */
    fun loadAiConfig(): AiConfig = AiConfig.fromJson(runCatching {
        dir.resolve("ai.json").readText()
    }.getOrNull())

    /**
     * 保存ai配置。
     *
     * @param c c 参数
     */
    fun saveAiConfig(c: AiConfig) {
        dir.resolve("ai.json").writeText(json.encodeToString(AiConfig.serializer(), c))
    }

    // ---- 评分口径 ----
    /**
     * 加载scoring配置。
     */
    fun loadScoringConfig(): ScoringConfig =
        ScoringConfig.fromJson(runCatching { dir.resolve("scoring.json").readText() }.getOrNull())

    /**
     * 保存scoring配置。
     *
     * @param c c 参数
     */
    fun saveScoringConfig(c: ScoringConfig) {
        dir.resolve("scoring.json").writeText(
            Json { prettyPrint = true }.encodeToString(ScoringConfig.serializer(), c)
        )
    }

    // ---- 简历主稿（md，AI 定制的基线）----
    /**
     * 加载resumemd。
     */
    fun loadResumeMd(): String =
        runCatching { dir.resolve("resume_main.md").readText() }.getOrElse { defaultResumeMd() }

    /**
     * 保存resumemd。
     *
     * @param md md 参数
     */
    fun saveResumeMd(md: String) {
        dir.resolve("resume_main.md").writeText(md)
    }

    // ---- JD 解析规则（jd_rules.json）----
    /** 坏文件/坏正则都兜底为默认规则，不让解析整条链路挂掉。 */
    fun loadRules(): JdRules =
        JdRules.fromJson(runCatching { dir.resolve("jd_rules.json").readText() }.getOrNull())

    /**
     * 保存规则。
     *
     * @param r r 参数
     */
    fun saveRules(r: JdRules) {
        dir.resolve("jd_rules.json").writeText(JdRules.toJson(r))
    }

    /**
     * 重置规则。
     */
    fun resetRules() {
        dir.resolve("jd_rules.json").delete()
    }

    // ---- 招呼语模板与 AI 提示词（templates.json）----
    /**
     * 加载templates。
     */
    fun loadTemplates(): JdTemplates =
        JdTemplates.fromJson(runCatching { dir.resolve("templates.json").readText() }.getOrNull())

    /**
     * 保存templates。
     *
     * @param t t 参数
     */
    fun saveTemplates(t: JdTemplates) {
        dir.resolve("templates.json").writeText(JdTemplates.toJson(t))
    }

    /**
     * 重置templates。
     */
    fun resetTemplates() {
        dir.resolve("templates.json").delete()
    }
}
