package com.rabbitc.subway.jd.prompt

import com.rabbitc.subway.jd.JdRecord
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdTemplateRender
import com.rabbitc.subway.jd.parse.JdTemplates
import com.rabbitc.subway.jd.parse.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 提示词模板回归：改 `.tmpl` 或 `defaults/` 下的 `.txt` 之后先跑这里。
 *
 * 断言分两类：
 * - 引擎语法（变量、if、for、include、注释、坏模板报错）；
 * - 各场景渲染出来的「必须保住的东西」——字段名、分隔标记、空字段不留空洞。
 *   文案随便改，这几条不能破。
 */
class PromptTemplateTest {

    /**
     * engine。
     */
    private fun engine(vararg snippets: Pair<String, String>): TemplateEngine {
        val map = snippets.toMap()
        return TemplateEngine { map[it] ?: error("没有这个片段：$it") }
    }

    /**
     * prompts方向。
     */
    private fun promptsDir(): File =
        listOf(File("src/main/resources/prompts"), File("app/src/main/resources/prompts"))
            .firstOrNull { it.isDirectory }
            ?: error("找不到 prompts 目录，测试要从仓库根或 app/ 起跑")

    // ==================== 引擎语法 ====================

    /**
     * 变量替换支持嵌套路径且缺失时为空串。
     */
    @Test
    fun `变量替换支持嵌套路径且缺失时为空串`() {
        val e = engine()
        assertEquals("小兔 / 2024", e.renderText("{{me.name}} / {{me.year}}", mapOf("me" to mapOf("name" to "小兔", "year" to 2024))))
        assertEquals("", e.renderText("{{nope}}", emptyMap()))
        assertEquals("", e.renderText("{{a.b.c}}", mapOf("a" to mapOf("b" to emptyMap<String, Any?>()))))
    }

    /**
     * if。
     */
    @Test
    fun `if else 按真值判断`() {
        val tpl = "{% if x %}有{% else %}无{% endif %}"
        val e = engine()
        assertEquals("有", e.renderText(tpl, mapOf("x" to "字")))
        assertEquals("无", e.renderText(tpl, mapOf("x" to "")))
        assertEquals("无", e.renderText(tpl, emptyMap()))
        assertEquals("有", e.renderText(tpl, mapOf("x" to listOf(1))))
    }

    /**
     * 为。
     */
    @Test
    fun `for 循环带 loop 变量且空数组不产出`() {
        val e = engine()
        val tpl = "{% for f in facts %}{{loop_index}}:{{f}}{% if loop_last %}!{% endif %}\n{% endfor %}"
        assertEquals("0:甲\n1:乙!\n", e.renderText(tpl, mapOf("facts" to listOf("甲", "乙"))))
        assertEquals("", e.renderText(tpl, mapOf("facts" to emptyList<String>())))
    }

    /**
     * include。
     */
    @Test
    fun `include 把片段插进来`() {
        val e = engine("snippet" to "公共规则")
        assertEquals("A公共规则B", e.renderText("A{% include \"snippet\" %}B", emptyMap()))
    }

    /**
     * 注释在渲染时丢掉。
     */
    @Test
    fun `注释在渲染时丢掉`() {
        assertEquals("正文", engine().renderText("{# 注释 {{x}} 也一起丢 #}正文", emptyMap()))
    }

    /**
     * 坏模板报错能看懂是缺了什么。
     */
    @Test
    fun `坏模板报错能看懂是缺了什么`() {
        val err = runCatching { engine().renderText("{% if x %}没闭合", emptyMap()) }.exceptionOrNull()
        assertTrue(err?.message.orEmpty().contains("endif"))
    }

    /**
     * 刷新页面展示。
     */
    @Test
    fun `模板文件缺失时报错指向目录`() {
        val err = runCatching { PromptTemplates.render("not_exists_template") }.exceptionOrNull()
        assertTrue(err?.message.orEmpty().contains("prompts/not_exists_template.tmpl"))
    }

    // ==================== 内置模板 ====================

    /**
     * 所有内置模板都能加载并渲染干净。
     */
    @Test
    fun `所有内置模板都能加载并渲染干净`() {
        val dir = promptsDir()
        val templates = dir.walkTopDown().filter { it.extension == "tmpl" }.toList()
        assertTrue("内置模板太少，路径大概不对：$dir", templates.size >= 7)
        templates.forEach { file ->
            val name = file.relativeTo(dir).path.removeSuffix(".tmpl").replace('\\', '/')
            val out = PromptTemplates.render(name)
            assertTrue("$name 渲染为空", out.isNotBlank())
            assertFalse("$name 有没闭合的占位符", out.contains("{{") || out.contains("{%"))
        }
    }

    /**
     * 默认文案从资源读且仍是用户可编辑的原文。
     */
    @Test
    fun `默认文案从资源读且仍是用户可编辑的原文`() {
        val dir = promptsDir()
        val def = JdTemplates.DEFAULT
        assertTrue(def.greetingFull.contains("{{name}}"))
        assertTrue("占位符被渲染掉了，说明走错了读取路径", def.greetingFull.contains("{{company_of}}"))
        assertTrue("简历提示词丢了「最多 4 个」口径", def.resumeAiSystem.contains("最多 4 个"))
        assertTrue("简历提示词丢了原文可能不准的说明", def.resumeAiSystem.contains("粘贴或识别"))
        assertEquals(
            dir.resolve("defaults/greeting_full.txt").readText(Charsets.UTF_8).trimEnd(),
            def.greetingFull,
        )
    }

    /**
     * 视觉抽取模板字段名与解析器一致。
     */
    @Test
    fun `视觉抽取模板字段名与解析器一致`() {
        val text = Prompts.jdVision()
        listOf(
            "rawText", "salaryMinK", "salaryMaxK", "salaryMonths", "companyStage", "companyScale",
            "workSchedule", "skills", "responsibilities", "requirements", "welfare", "hrName",
        ).forEach { assertTrue("字段 $it 不在提示词里，模型会漏读", text.contains(it)) }
        assertTrue("必须要求只输出 JSON", text.contains("只输出一个 JSON 对象"))
    }

    // ==================== 场景渲染 ====================

    /**
     * 招呼语。
     */
    @Test
    fun `招呼语 user 段带上岗位事实与素材`() {
        val jd = JdFields(
            title = "嵌入式软件工程师",
            company = "安克创新",
            salary = "15-30K",
            skills = listOf("C/C++", "RTOS"),
            jdText = "负责驱动开发",
        )
        val profile = UserProfile().copy(
            name = "小兔",
            graduationYear = 2025,
            major = "计算机",
            degree = "本科",
            directionFacts = mapOf("embedded" to listOf("事实甲")),
            directionClosing = mapOf("embedded" to "可以聊。"),
        )
        val text = Prompts.greetingUser(jd, profile, "embedded", "深圳", profile.projects.take(2))
        listOf(
            "【岗位信息】", "公司：安克创新", "岗位：嵌入式软件工程师（深圳）",
            "薪资：15-30K；经验：未写；学历：未写",
            "【JD 正文】", "负责驱动开发", "【技能标签】C/C++、RTOS",
            "【我的信息】小兔，2025 届 计算机 本科", "【方向素材（embedded）】", "- 事实甲",
            "【候选项目集】", "【结尾参考】可以聊。", "请生成招呼语。",
        ).forEach { assertTrue("招呼语提示词缺「$it」", text.contains(it)) }
    }

    /**
     * 招呼语提示词空字段不留空洞。
     */
    @Test
    fun `招呼语提示词空字段不留空洞`() {
        val profile = UserProfile().copy(directionFacts = emptyMap(), directionClosing = emptyMap())
        val text = Prompts.greetingUser(JdFields(), profile, "general", null, emptyList())
        assertFalse("没有正文却出了 JD 正文块", text.contains("【JD 正文】"))
        assertFalse("没有技能却出了技能块", text.contains("【技能标签】"))
        assertFalse("没有候选项目却出了项目块", text.contains("【候选项目集】"))
        assertFalse("留下了空行洞", text.contains("\n\n\n"))
    }

    /**
     * 简历。
     */
    @Test
    fun `简历 user 段原文整段在前面`() {
        val jd = JdFields(title = "嵌入式软件工程师", company = "安克创新", salary = "15-30K·16薪", skills = listOf("C/C++"))
        val raw = "嵌入式软件工程师\n任职要求：\n- 加分项：有 Mesh 组网经验者优先"
        val text = Prompts.resumeUser(jd, UserProfile(), "embedded", raw, "更偏底层", "# 张三\n## 项目经历\n")
        listOf(
            "【JD 信息】", "公司：安克创新；岗位：嵌入式软件工程师；薪资：15-30K·16薪",
            "方向判定：embedded", "技能标签：C/C++",
            "【JD 原文】", "粘贴或识别", "错字",
            "===== 原文开始 =====", "加分项：有 Mesh 组网经验者优先", "===== 原文结束 =====",
            "补充定制要求：更偏底层", "【偏好行业】", "【偏好标签】", "【主简历 md】", "## 项目经历",
        ).forEach { assertTrue("简历提示词缺「$it」", text.contains(it)) }
        // 原文在前、主简历在后：模型先看清要求再裁
        assertTrue(text.indexOf("===== 原文开始 =====") < text.indexOf("【主简历 md】"))
    }

    /**
     * 简历提示词没有原文或补充要求时不出现这些块。
     */
    @Test
    fun `简历提示词没有原文或补充要求时不出现这些块`() {
        val text = Prompts.resumeUser(JdFields(), UserProfile(), "general", null, null, "主稿")
        assertFalse("没有原文却出了原文块", text.contains("【JD 原文】"))
        assertFalse("没有补充要求却出了要求行", text.contains("补充定制要求"))
        assertTrue(text.contains("主稿"))
    }

    /**
     * 聊天页快捷指令仍守着事实边界。
     */
    @Test
    fun `聊天页快捷指令仍守着事实边界`() {
        val greeting = Prompts.quickGreeting()
        assertTrue(greeting.contains("招呼语"))
        assertTrue("招呼语要附短版，别只剩长版", greeting.contains("短版"))
        val resume = Prompts.quickResume()
        assertTrue(resume.contains("不得编造"))
        assertTrue("简历最多 4 个项目的老口径不能丢", resume.contains("最多 4 个"))
    }

    /**
     * 压缩提示词逐轮带上角色和正文。
     */
    @Test
    fun `压缩提示词逐轮带上角色和正文`() {
        val text = Prompts.compaction(listOf("user" to "我想投后端", "assistant" to "好的"))
        assertTrue(text.contains("user: 我想投后端"))
        assertTrue(text.contains("assistant: 好的"))
        assertTrue("摘要口径丢了", text.contains("摘要"))
    }

    /**
     * 聊天上下文注入带评分与条件行。
     */
    @Test
    fun `聊天上下文注入带评分与条件行`() {
        val record = JdRecord(
            fields = JdFields(
                title = "嵌入式", company = "安克", salary = "15-30K",
                city = "深圳", district = "南山区",
                address = "宝安区雪花科创城 1 栋 6 楼",
                jdText = "负责驱动开发", jobType = "全职", headcount = "招 2 人",
            ),
            scoreTotal = 78.5,
            scoreMax = 90.0,
            tier = "值得投",
        )
        val text = Prompts.chatJdContext(record)
        listOf(
            "【当前 JD】嵌入式 @ 安克", "薪资：15-30K", "地点：深圳·南山区",
            "地址：宝安区雪花科创城 1 栋 6 楼", "其他：全职 · 招 2 人",
            "匹配度：78.5/90.0（值得投）", "正文：负责驱动开发",
        ).forEach { assertTrue("JD 上下文缺「$it」", text.contains(it)) }

        val bare = Prompts.chatJdContext(JdRecord(fields = JdFields()))
        assertFalse(bare.contains("地址："))
        assertFalse(bare.contains("其他："))
        assertFalse(bare.contains("正文："))
        assertFalse(bare.contains("薪资："))
    }

    /**
     * 个人背景上下文列项目集。
     */
    @Test
    fun `个人背景上下文列项目集`() {
        val text = Prompts.chatProfileContext(
            UserProfile().copy(name = "小兔", graduationYear = 2025, major = "计算机", degree = "本科"),
        )
        assertTrue(text.startsWith("【我的背景】小兔，2025 届 计算机 本科"))
        assertTrue(text.contains("- STM32H7"))
    }

    /**
     * 聊天。
     */
    @Test
    fun `聊天 system 段只讲口径不夹私货`() {
        val text = Prompts.chatSystem()
        assertTrue(text.contains("求职助手"))
        assertTrue("富内容出口别删，模型靠这句知道能出图", text.contains("```svg"))
    }

    // ==================== 用户可编辑模板 ====================

    /**
     * 用户模板也能写控制块。
     */
    @Test
    fun `用户模板也能写控制块`() {
        val jd = JdFields(title = "测试岗")
        val profile = UserProfile().copy(
            name = "小兔",
            directionFacts = mapOf("general" to listOf("甲")),
        )
        val tpl = "第一段{{name}}\n{% if fact2 %}{{fact2}}\n{% endif %}结尾"
        val out = JdTemplateRender.prompt(tpl, jd, profile, "general", null)
        assertEquals("第一段小兔\n结尾", out)
    }

    /**
     * 纯占位符模板仍保留未知占位符。
     */
    @Test
    fun `纯占位符模板仍保留未知占位符`() {
        assertEquals("保留 {{nope}} 原样", JdTemplateRender.fill("保留 {{nope}} 原样", emptyMap()))
        assertFalse(JdTemplateRender.hasControlFlow("我是{{name}}"))
        assertTrue(JdTemplateRender.hasControlFlow("{% if name %}我{% endif %}"))
    }
}
