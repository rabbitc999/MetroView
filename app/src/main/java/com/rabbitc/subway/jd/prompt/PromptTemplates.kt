package com.rabbitc.subway.jd.prompt

import java.util.concurrent.ConcurrentHashMap

/**
 * 模板加载入口：模板放 `app/src/main/resources/prompts/`，随 APK 作为 Java 资源打进包，
 * 运行时从 classpath 读；单元测试用同一套 classpath，不需要 Android Context。
 *
 * 改提示词只改文本文件，不用重新编译 Kotlin：
 * - `prompts/` 下的 `.tmpl`：开发者维护的提示词，走模板引擎，可写 `{{变量}}` / `{% if %}` / `{% for %}`；
 * - `prompts/defaults/` 下的 `.txt`：设置页里「用户可编辑」的四项默认文案，按原文读——
 *   里面本来就是给用户填的 `{{name}}` 占位符，再渲染一遍会被吃掉。
 */
object PromptTemplates {

    private val engine = TemplateEngine(::read)
    private val cache = ConcurrentHashMap<String, String>()

    /** 按模板名渲染并收拾空白；缺变量输出空串，不抛错。 */
    fun render(name: String, model: Map<String, Any?> = emptyMap()): String =
        tidy(engine.render(name, model))

    /** 直接读原文（不渲染），给用户可编辑的默认文案用。 */
    fun raw(name: String): String = read(name).trimEnd()

    /** 渲染内存里的一段模板文本（设置页里用户自己写的模板）。 */
    fun renderText(source: String, model: Map<String, Any?> = emptyMap()): String =
        tidy(engine.renderText(source, model))

    /**
     * 行尾空白清掉、连续空行压成一个、整体 trim。
     *
     * 模板里 `{% if %}` 不成立时，块外的换行会残留一两行空白；这一步统一收掉，
     * 免得提示词里出现「空字段留下的洞」。渲染用户模板时也共用同一口径。
     */
    fun tidy(text: String): String =
        text.replace(Regex("""[ \t]+$""", RegexOption.MULTILINE), "")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()

    /**
     * 读取。
     *
     * @param name 名称
     */
    private fun read(name: String): String = cache.computeIfAbsent(name) {
        val loader = PromptTemplates::class.java.classLoader
        val suffixes = listOf(".tmpl", ".txt")
        val stream = suffixes.asSequence()
            .mapNotNull { suffix -> loader?.getResourceAsStream("prompts/$name$suffix") }
            .firstOrNull()
            ?: error("缺少提示词模板：prompts/$name.tmpl" + "（或 .txt）")
        stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
