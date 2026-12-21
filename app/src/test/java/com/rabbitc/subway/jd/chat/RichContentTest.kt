package com.rabbitc.subway.jd.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SVG/HTML 围栏解析的离线回归：气泡只显示文字，围栏内容交给 WebView 渲染。 */
class RichContentTest {

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `plain text stays in the bubble`() {
        val parsed = RichContent.parse("你好，这是普通回答。")
        assertEquals("你好，这是普通回答。", parsed.text)
        assertTrue(parsed.blocks.isEmpty())
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `svg fence becomes a renderable block`() {
        val parsed = RichContent.parse(
            """
            给你画了一张卡片：
            ```svg
            <svg viewBox="0 0 100 50"><rect width="100" height="50"/></svg>
            ```
            需要改颜色告诉我。
            """.trimIndent(),
        )
        assertEquals("给你画了一张卡片：\n\n需要改颜色告诉我。", parsed.text)
        assertEquals(1, parsed.blocks.size)
        assertEquals("svg", parsed.blocks[0].lang)
        assertTrue(parsed.blocks[0].code.startsWith("<svg"))
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `html and xml fences are renderable`() {
        val html = RichContent.parse("```html\n<!doctype html><html><body>hi</body></html>\n```")
        val xml = RichContent.parse("```xml\n<svg viewBox=\"0 0 10 10\"></svg>\n```")
        assertEquals("html", html.blocks.single().lang)
        assertEquals("xml", xml.blocks.single().lang)
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `non renderable fence stays as text`() {
        val parsed = RichContent.parse("```kotlin\nval x = 1\n```")
        assertEquals("```kotlin\nval x = 1\n```", parsed.text)
        assertTrue(parsed.blocks.isEmpty())
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `unclosed fence stays as text while streaming`() {
        val parsed = RichContent.parse("正在生成\n```svg\n<svg viewBox=\"0 0 10 10\">")
        assertEquals("正在生成\n```svg\n<svg viewBox=\"0 0 10 10\">", parsed.text)
        assertFalse(RichContent.hasBlocks("正在生成\n```svg\n<svg"))
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `blank language with markup is inferred as svg`() {
        val parsed = RichContent.parse("```\n<svg viewBox=\"0 0 10 10\"></svg>\n```")
        assertEquals("svg", parsed.blocks.single().lang)
    }
}
