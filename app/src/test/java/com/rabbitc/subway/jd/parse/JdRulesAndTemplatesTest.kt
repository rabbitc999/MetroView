package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则与模板外置：改配置要真的改变行为，坏配置不能把链路搞挂。
 */
class JdRulesAndTemplatesTest {

    private val jdText = """
        测试工程师
        15-25K
        深圳·南山区·科技园
        3-5年  本科
        岗位职责：
        1. 负责自动化测试平台建设
        2. 编写接口测试用例
        任职要求：
        1. 熟悉 Python
        福利：五险一金+双休
    """.trimIndent()

    // ==================== 规则：可改 ====================

    /**
     * custom。
     */
    @Test
    fun `custom noise list filters extra lines`() {
        val rules = JdRules.DEFAULT.copy(noiseContain = JdRules.DEFAULT.noiseContain + "广告位")
        // 默认规则会把「本机已拦截」这类过滤掉；自定义再追加一条业务噪声
        assertTrue(JdParser.isNoise(JdLine("这里有广告位"), rules))
        assertFalse(JdParser.isNoise(JdLine("这里有广告位"), JdRules.DEFAULT))
    }

    /**
     * custom。
     */
    @Test
    fun `custom section heads change section split`() {
        val body = JdParser.fromText("【我的职责】\n1. 做事\n【我要的条件】\n1. 会做事")
        val rules = JdRules.DEFAULT.copy(sectionHeads = JdRules.DEFAULT.sectionHeads + listOf("我的职责", "我要的条件"))
        val sections = JdParser.splitSections(body, rules)
        assertTrue(sections.containsKey("我的职责"))
        assertTrue(sections.containsKey("我要的条件"))
    }

    /**
     * custom。
     */
    @Test
    fun `custom responsibility keys change mapping`() {
        val custom = JdRules.DEFAULT.copy(responsibilityKeys = listOf("我要的条件"))
        val f = JdParser.parseText(
            "岗位名 10-20K\n岗位职责：\n1. 旧职责\n任职要求：\n1. 新条件",
            custom,
        )
        // 「岗位职责」不在候选表里 → 职责取「我要的条件」对应的段落（此处没有，故为空或来自其他键）
        assertTrue(f.responsibilities.none { it.contains("旧职责") })
        assertEquals(listOf("新条件"), f.requirements)
    }

    /**
     * custom。
     */
    @Test
    fun `custom welfare words are recognized`() {
        val rules = JdRules.DEFAULT.copy(welfareWords = listOf("补充医疗"))
        val f = JdParser.parseText("岗位名 10-20K\n岗位职责：\n1. 做事\n公司提供补充医疗", rules)
        assertTrue(f.welfare.contains("补充医疗"))
    }

    // ==================== 规则：坏配置兜底 ====================

    /**
     * broken。
     */
    @Test
    fun `broken regex falls back and reports warning`() {
        val bad = JdRules.DEFAULT.copy(rxSalary = "([unclosed")
        // 不崩，且能报出是哪个字段坏了
        assertTrue(JdParser.ruleWarnings(bad).contains("rxSalary"))
        // 其余规则照常工作
        val f = JdParser.parseText(jdText, bad)
        assertNotNull(f)
    }

    /**
     * broken。
     */
    @Test
    fun `broken json falls back to default`() {
        assertEquals(JdRules.DEFAULT, JdRules.fromJson("{not json"))
        assertNull(JdRules.parseOrNull("{not json"))
        assertEquals(JdRules.DEFAULT, JdRules.fromJson(""))
    }

    /**
     * 规则。
     */
    @Test
    fun `rules survive json round trip`() {
        val custom = JdRules.DEFAULT.copy(
            noiseExact = listOf("x"),
            welfareWords = listOf("a", "b"),
            rxSalary = """(\d+)\s*K""",
        )
        val back = JdRules.fromJson(JdRules.toJson(custom))
        assertEquals(custom, back)
    }

    // ==================== 模板 ====================

    /**
     * 问候语。
     */
    @Test
    fun `greeting placeholders are filled`() {
        val jd = JdFields().apply {
            title = "嵌入式工程师"
            company = "测试公司"
        }
        val profile = UserProfile().copy(
            name = "小兔",
            directionFacts = mapOf("general" to listOf("事实一", "事实二")),
            directionClosing = mapOf("general" to "可以聊。"),
        )
        val tpl = JdTemplates.DEFAULT.copy(
            greetingFull = "我是{{name}}，投{{company_of}}{{position}}{{location}}。\n{{fact1}}\n{{fact2}}\n{{closing}}",
            greetingShort = "短：{{name}}-{{position}}",
        )
        val out = JdTemplateRender.greeting(tpl, jd, profile, "general", "科技园")
        assertTrue(out, out.contains("我是小兔"))
        assertTrue(out, out.contains("测试公司的嵌入式工程师（科技园）"))
        assertTrue(out, out.contains("事实一") && out.contains("事实二"))
        assertTrue(out, out.contains("可以聊。"))
        // 正文里引用了 {{short}} 才会展开短版；这里没引用 → 不出现
        assertFalse(out.contains("短："))
    }

    /**
     * 为空。
     */
    @Test
    fun `empty placeholders do not leave blank holes`() {
        val tpl = JdTemplates.DEFAULT.copy(
            greetingFull = "开头\n{{fact1}}\n{{fact2}}\n结尾",
            greetingShort = "",
        )
        val jd = JdFields()
        val profile = UserProfile().copy(directionFacts = emptyMap(), directionClosing = emptyMap())
        val out = JdTemplateRender.greeting(tpl, jd, profile, "general", null)
        assertFalse(out, out.contains("\n\n\n"))
        assertEquals("开头\n结尾", out)
    }

    /**
     * 默认。
     */
    @Test
    fun `default template keeps original shape`() {
        val jd = JdFields().apply { title = "测试岗"; company = "某公司" }
        val profile = UserProfile().copy(
            name = "小兔",
            directionFacts = mapOf("general" to listOf("甲", "乙")),
            directionClosing = mapOf("general" to "收尾。"),
        )
        val out = JdTemplateRender.greeting(JdTemplates.DEFAULT, jd, profile, "general", null)
        // 正文 + 分隔线 + 短版
        assertTrue(out, out.contains("---"))
        assertTrue(out, out.contains("时间原因可只发前两段"))
        assertTrue(out, out.contains("甲") && out.contains("乙") && out.contains("收尾。"))
        assertTrue(out, out.split("---")[0].contains("某公司的测试岗"))
    }

    /**
     * 提示词。
     */
    @Test
    fun `prompt template supports placeholders and plain text`() {
        val jd = JdFields().apply { title = "测试岗" }
        val profile = UserProfile().copy(name = "小兔")
        assertEquals(
            "你是写手，给 小兔 写 测试岗 的招呼语",
            JdTemplateRender.prompt("你是写手，给 {{name}} 写 {{position}} 的招呼语", jd, profile, "general", null),
        )
        // 没有占位符就是原样（trim 后）
        assertEquals(
            "完全自定义的提示词",
            JdTemplateRender.prompt("  完全自定义的提示词  ", jd, profile, "general", null),
        )
    }

    /**
     * unknown。
     */
    @Test
    fun `unknown placeholder is kept as is`() {
        val jd = JdFields()
        val out = JdTemplateRender.fill("保留 {{nope}} 原样", emptyMap())
        assertEquals("保留 {{nope}} 原样", out)
        assertNotNull(jd)
    }

    /**
     * broken。
     */
    @Test
    fun `broken templates json falls back to default`() {
        assertEquals(JdTemplates.DEFAULT, JdTemplates.fromJson("{bad"))
        assertEquals(JdTemplates.DEFAULT, JdTemplates.fromJson(null))
        assertEquals(JdTemplates.DEFAULT, JdTemplates.toJson(JdTemplates.DEFAULT).let(JdTemplates::fromJson))
    }

    /**
     * 占位符正则里**不允许**出现未转义的 `}`。
     *
     * 桌面 JVM 会放过 `\{\{x}}`，Android 的 ICU 正则直接抛 PatternSyntaxException；
     * 而这段代码在 object 的 <clinit> 里，一抛就把整个类废掉（表现为 NoClassDefFoundError）。
     * 单测跑在 JVM 上测不出 ICU 差异，所以这里退一步：只断言源码里没有裸 `}}`，
     * 并且占位符真的能匹配上。
     */
    @Test
    fun `placeholder regex never uses a bare closing brace`() {
        val src = java.io.File("src/main/java/com/rabbitc/subway/jd/parse/JdTemplateRender.kt")
            .takeIf { it.exists() }
            ?: java.io.File("app/src/main/java/com/rabbitc/subway/jd/parse/JdTemplateRender.kt")
        if (src.exists()) {
            val text = src.readText()
            val bad = Regex("""\\s\*}}""").findAll(text).count()
            assertEquals("JdTemplateRender 里出现了未转义的 }}，Android 上会崩", 0, bad)
        }
        // 行为层面：转义后的写法必须能匹配
        assertEquals("小兔", JdTemplateRender.fill("{{name}}", mapOf("name" to "小兔")))
    }
}
