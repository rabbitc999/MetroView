package com.rabbitc.subway.jd.parse

import com.rabbitc.subway.jd.prompt.PromptTemplates
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 招呼语模板与 AI 提示词（可外置为 `filesDir/jd/templates.json`，设置页可编辑）。
 *
 * 四个可编辑项：
 * - [greetingFull]  招呼语正文（降级模板，无 Key 时用）
 * - [greetingShort] 招呼语短版（正文里的 `{{short}}` 会替换成它）
 * - [greetingAiSystem] AI 写招呼语的 system 提示词
 * - [resumeAiSystem]   AI 定制简历的 system 提示词
 *
 * 默认文案不在这个文件里，在 `resources/prompts/defaults/` 目录的 `.txt`（见 [DefaultTexts]）：
 * 改默认提示词只改文本文件，不用动 Kotlin。用户改过的内容存 templates.json，优先级更高。
 *
 * 占位符写法 `{{name}}`，可用变量见 [PLACEHOLDERS]；未知占位符原样保留（便于用户写注释）。
 * 需要「有这条素材才出这一段」时写 `{% if fact2 %} … {% endif %}`，渲染见 [JdTemplateRender]。
 */
@Serializable
data class JdTemplates(
    val greetingFull: String = DefaultTexts.greetingFull,
    val greetingShort: String = DefaultTexts.greetingShort,
    val greetingAiSystem: String = DefaultTexts.greetingSystem,
    val resumeAiSystem: String = DefaultTexts.resumeSystem,
) {
    companion object {
        val DEFAULT: JdTemplates = JdTemplates()

        /** 招呼语正文可用变量；设置页「占位符说明」直接读这里。 */
        val PLACEHOLDERS: List<Pair<String, String>> = listOf(
            "name" to "姓名",
            "year" to "毕业年份",
            "major" to "专业",
            "degree" to "学历",
            "company" to "公司名（没有则空）",
            "company_of" to "「公司名的」（没有则空）",
            "position" to "岗位名（没有则「这个岗位」）",
            "location" to "「（商圈）」（没有则空）",
            "fact1" to "方向素材第 1 条",
            "fact2" to "方向素材第 2 条",
            "closing" to "结尾语（按方向）",
            "direction" to "方向 key（embedded / ai / backend…）",
            "salary" to "薪资原文",
            "experience" to "经验要求",
            "education" to "学历要求",
            "skills" to "JD 技能标签（顿号分隔）",
            "short" to "短版招呼语（仅正文可用）",
        )

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
        }

        /**
         * 从 JSON 字符串反序列化。
         *
         * @param text 文本
         */
        fun fromJson(text: String?): JdTemplates {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching { json.decodeFromString(serializer(), text) }
                .map { it.migrated() }
                .getOrDefault(DEFAULT)
        }

        /**
         * 序列化为 JSON 字符串。
         *
         * @param t t 参数
         */
        fun toJson(t: JdTemplates): String = json.encodeToString(serializer(), t)
    }

    /**
     * 旧默认提示词的一次性升级。
     *
     * 保存设置时四项提示词是**整份**写进 templates.json 的，所以哪怕用户从没动过简历提示词，
     * 文件里也钉着一份老默认值——新版改了默认提示词（项目 1~3 → 最多 4、加 JD 原文说明；
     * 后来 OCR 功能下线再把「截图/PDF 识别」改成中性的「粘贴或识别」）就永远到不了老用户手里。
     *
     * 这里只在「文件里的内容 = 某个历史版本的默认值」时替换成新默认；
     * 用户真改过的内容一个字符都不动（宁可让他自己在设置页点「恢复默认」）。
     * 新增快照：[LEGACY_RESUME_SYSTEM_V1]（1.1.3 及更早）、[LEGACY_RESUME_SYSTEM_V2]（1.1.4~1.3.0）。
     */
    internal fun migrated(): JdTemplates {
        val upgraded = when (resumeAiSystem.trim()) {
            LEGACY_RESUME_SYSTEM_V1.trim(), LEGACY_RESUME_SYSTEM_V2.trim() -> DefaultTexts.resumeSystem
            else -> resumeAiSystem
        }
        return if (upgraded == resumeAiSystem) this else copy(resumeAiSystem = upgraded)
    }
}

/**
 * 四项默认文案的原文，放 `resources/prompts/defaults/` 目录的 `.txt`。
 *
 * 按**原文**读、不过模板引擎：里面的 `{{name}}` 是留给用户的占位符，渲染一遍会被吃成空串。
 * 文件缺失会在第一次用到时抛错（提示缺哪个文件）——那说明打包/资源路径坏了，不该静默降级。
 */
internal object DefaultTexts {
    val greetingFull: String by lazy { PromptTemplates.raw("defaults/greeting_full") }
    val greetingShort: String by lazy { PromptTemplates.raw("defaults/greeting_short") }
    val greetingSystem: String by lazy { PromptTemplates.raw("defaults/greeting_system") }
    val resumeSystem: String by lazy { PromptTemplates.raw("defaults/resume_system") }
}

/**
 * 1.1.3 及更早的简历提示词（项目 1~3 个、无 JD 原文 OCR 说明）。
 *
 * 只为 [JdTemplates.migrated] 识别「用户存的是老默认值」用，**不要拿去当默认**。
 * 文字必须原文照抄，多一个空格都会导致迁移失配。
 */
internal const val LEGACY_RESUME_SYSTEM_V1 = """你是简历定制助手。输入是一份真实主简历 md 与一个 JD，输出针对该 JD 的定制简历底稿 md。
硬约束：
1. 数字、经历、项目细节一律来自主简历，禁止编造或夸大；
2. 保持 md2resume 输入格式：头部字段（# 姓名 / intention: / phone: / email: / major: / education: / github: / theme: / version:）+ ## 二级标题段落（个人优势/公司项目/个人项目/工作经历/教育经历），条目「### 标题 | 起始 | 结束」；头部允许一行写 2~3 个字段（用 | 分隔），节省版面；
3. 「个人优势」按与 JD 的相关度重排并微调措辞（不得改数字），首条必须直击 JD 核心要求；
4. 项目按相关性挑 1~3 个，弱相关的删除——简历上多一个弱项目会稀释主项目可信度；
5. 「技能标签」按 JD 关键词调整顺序（仍然只用主简历里出现过的技能）；
6. intention 行写本次 JD 的目标岗位；version 行注明「定制版（岗位名）」；
7. 总量控制在两页 A4 可排下的规模（md 正文不超过 90 行）。
只输出 md 正文，不要任何解释。"""

/**
 * 1.1.4~1.3.0 的简历提示词（项目最多 4 个、仍写「截图/PDF 识别（OCR）」）。
 *
 * OCR 图像识别下线后默认提示词改成中性的「粘贴或识别」，这份是改动前的逐字快照，
 * 只用于 [JdTemplates.migrated] 识别老用户钉在 templates.json 里的旧默认，不要拿去当默认。
 */
internal const val LEGACY_RESUME_SYSTEM_V2 = """你是简历定制助手。输入是一份真实主简历 md 与一个 JD，输出针对该 JD 的定制简历底稿 md。
硬约束：
1. 数字、经历、项目细节一律来自主简历，禁止编造或夸大；
2. 保持 md2resume 输入格式：头部字段（# 姓名 / intention: / phone: / email: / major: / education: / github: / theme: / version:）+ ## 二级标题段落（个人优势/项目经历/工作经验/教育经历），条目「### 标题 | 起始 | 结束」；头部允许一行写 2~3 个字段（用 | 分隔），节省版面；
3. 「个人优势」按与 JD 的相关度重排并微调措辞（不得改数字），首条必须直击 JD 核心要求；
4. 项目只从主简历「项目经历」里已有的项目里挑，**最多 4 个**（按与 JD 的相关度排序后取前 4 个，不足 4 个就全用）；弱相关的删除——简历上多一个弱项目会稀释主项目可信度。禁止新增主简历里没有的项目；
5. 「技能标签」按 JD 关键词调整顺序（仍然只用主简历里出现过的技能）；
6. intention 行写本次 JD 的目标岗位；version 行注明「定制版（岗位名）」；
7. 总量控制在两页 A4 可排下的规模（md 正文不超过 90 行）。
关于 JD 原文：下面的 JD 正文是软件从截图/PDF 里**识别（OCR）出来的文本**，可能有错字、漏字、断行错乱或串行，请按语义理解其本意，不要因为个别错别字就误判要求；若某个要求因识别不清而无法确定，宁可按宽松理解处理，也不要编造出主简历里没有的能力去迎合。
只输出 md 正文，不要任何解释。"""
