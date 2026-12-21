package com.rabbitc.subway.jd.parse

import com.rabbitc.subway.jd.prompt.PromptTemplates

/**
 * 占位符替换与排版清理。
 *
 * 两条渲染路径，按模板内容自动选：
 * - 只有 `{{name}}`：走本地正则（[fill]），**未知 key 原样保留**，方便用户在界面上看出写错了；
 * - 出现 `{%`：交给 [PromptTemplates.renderText]（模板引擎），支持 `{% if %}` / `{% for %}`，
 *   代价是未知变量渲染成空串——控制块本来就要「有没有」的语义，两套规则混着来更容易出错。
 */
object JdTemplateRender {

    /*
     * 注意右花括号必须转义成 `\}`。
     *
     * Android 的 java.util.regex 底下跑的是 ICU，`\{\{…}}` 这种「结尾不转义」的写法在桌面上
     * 能过（OpenJDK 把孤立的 `}` 当普通字符），到 ICU 直接抛 PatternSyntaxException。
     * 更坑的是这里在 object 的 <clinit> 里——一旦抛，类初始化失败，之后每次访问都变成
     * NoClassDefFoundError，message 只剩类名，看着像「类丢了」，其实是正则语法问题。
     */
    private val PH = Regex("""\{\{\s*([a-zA-Z_0-9]+)\s*\}\}""")
    private val PH_ONLY_LINE = Regex("""^\s*\{\{\s*([a-zA-Z_0-9]+)\s*\}\}\s*$""")

    /** 模板里是否写了控制块（`{% if %}` / `{% for %}`）；有就走引擎。 */
    fun hasControlFlow(text: String): Boolean = text.contains("{%")

    /**
     * 把 `{{key}}` 换成 [vars] 里的值。
     *
     * 两条细节（只对纯占位符模板成立）：
     * - **整行只有一个空占位符**（如素材缺失时的 `{{fact2}}`）→ 整行去掉，不留空行；
     * - **未知 key**（用户写错的占位符）→ 原样保留，方便在界面上看出写错了。
     *
     * 写了 `{% if %}` 的模板改走引擎：条件块自己决定出不出，未知变量为空串。
     */
    fun fill(text: String, vars: Map<String, String>): String {
        if (hasControlFlow(text)) return PromptTemplates.renderText(text, vars)
        return text.split("\n").mapNotNull { line ->
            PH_ONLY_LINE.find(line)?.let { m ->
                val v = vars[m.groupValues[1]]
                if (v != null && v.isEmpty()) return@mapNotNull null
            }
            PH.replace(line) { m -> vars[m.groupValues[1]] ?: m.value }
        }.joinToString("\n")
    }

    /** 行尾空白清掉、连续空行压成一个、整体 trim（占位符为空时不留空洞）。 */
    fun tidy(text: String): String = PromptTemplates.tidy(text)

    /** 招呼语渲染：先渲染短版，再把 `{{short}}` 填进正文。 */
    fun greeting(
        tpl: JdTemplates,
        jd: JdFields,
        profile: UserProfile,
        direction: String,
        location: String?,
    ): String {
        val vars = variables(jd, profile, direction, location)
        val short = tidy(fill(tpl.greetingShort, vars))
        return tidy(fill(tpl.greetingFull, vars + ("short" to short)))
    }

    /** AI 提示词渲染：同一套变量，模板里没写占位符就等于原样使用。 */
    fun prompt(text: String, jd: JdFields, profile: UserProfile, direction: String, location: String?): String =
        fill(text, variables(jd, profile, direction, location)).trim()

    /**
     * variables。
     */
    fun variables(
        jd: JdFields,
        profile: UserProfile,
        direction: String,
        location: String?,
    ): Map<String, String> {
        val facts = profile.directionFacts[direction] ?: profile.directionFacts["general"] ?: emptyList()
        val company = jd.company?.takeIf { it.isNotBlank() }
        return mapOf(
            "name" to profile.name,
            "year" to profile.graduationYear.toString(),
            "major" to profile.major,
            "degree" to profile.degree,
            "company" to company.orEmpty(),
            "company_of" to (company?.let { "${it}的" } ?: ""),
            "position" to (jd.title ?: "这个岗位"),
            "location" to (location?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""),
            "fact1" to (facts.getOrNull(0) ?: ""),
            "fact2" to (facts.getOrNull(1) ?: ""),
            "closing" to (profile.directionClosing[direction] ?: profile.directionClosing["general"].orEmpty()),
            "direction" to direction,
            "salary" to (jd.salary ?: ""),
            "experience" to (jd.experience ?: ""),
            "education" to (jd.education ?: ""),
            "skills" to jd.skills.joinToString("、"),
        )
    }
}
