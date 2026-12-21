package com.rabbitc.subway.about

import com.rabbitc.subway.about.AboutStory.Block
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** AboutStory：关于页故事 md → 渲染块（内容读的是随包发布的真实资产）。 */
class AboutStoryTest {

    /**
     * asset。
     */
    private fun asset(): String {
        // 单测跑在 JVM 上，直接按相对路径读同一份资产，避免复制一份进测试目录后两边漂移
        val f = java.io.File("src/main/assets/about/story.md")
        assertTrue("资产文件不在预期位置：${f.absolutePath}", f.exists())
        return f.readText()
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `parse real asset`() {
        val blocks = AboutStory.parse(asset())
        assertEquals(Block.Title("十四年，从一行字开始"), blocks.first())
        // 十一个小节，编号从一到十一
        val nums = blocks.filterIsInstance<Block.Heading>().map { it.num }
        assertEquals(listOf("一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一"), nums)
        assertTrue(blocks.any { it is Block.Code })
        assertTrue(blocks.any { it is Block.Bullet })
        assertTrue(blocks.any { it is Block.Sign })
        assertEquals(Block.Rule, blocks[blocks.lastIndex - 1])
    }

    /**
     * code。
     */
    @Test
    fun `code block keeps inner indentation`() {
        val md = "# T\n\n```c\nint main() {\n    return 0;\n}\n```\n"
        val code = AboutStory.parse(md).filterIsInstance<Block.Code>().single()
        assertEquals(listOf("int main() {", "    return 0;", "}"), code.lines)
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `unclosed fence does not eat the rest`() {
        // 写坏的资产不应该让整篇渲染不出来，至少把内容留住
        val md = "# T\n\n```c\nint a;\n\n正文\n"
        val blocks = AboutStory.parse(md)
        val code = blocks.filterIsInstance<Block.Code>().single()
        assertEquals(listOf("int a;", "", "正文"), code.lines)
    }

    /**
     * lead。
     */
    @Test
    fun `lead takes first paragraphs and truncates`() {
        val md = "# T\n\n第一段。\n\n第二段。\n\n第三段不该出现。\n"
        assertEquals("第一段。第二段。", AboutStory.lead(AboutStory.parse(md)))
        val long = "# T\n\n" + "啊".repeat(200) + "\n"
        val lead = AboutStory.lead(AboutStory.parse(long), maxChars = 20)
        assertEquals(20 + 2, lead.length)   // 20 个汉字 + 「……」
        assertTrue(lead.endsWith("……"))
    }

    /**
     * hanzi。
     */
    @Test
    fun `hanzi count ignores code and headings`() {
        val md = "# 标题\n\n## 一\n\n正文四个字\n\n```c\nint a;\n```\n"
        // 标题 2 + 正文 5（正文四个字 是 5 个汉字）
        assertEquals(7, AboutStory.hanziCount(AboutStory.parse(md)))
        assertEquals(1, AboutStory.sectionCount(AboutStory.parse(md)))
    }

    /**
     * 为空。
     */
    @Test
    fun `empty md is safe`() {
        assertTrue(AboutStory.parse("").isEmpty())
        assertEquals("", AboutStory.lead(AboutStory.parse("")))
    }
}
