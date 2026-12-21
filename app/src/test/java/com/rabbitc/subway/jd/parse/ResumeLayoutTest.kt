package com.rabbitc.subway.jd.parse

import com.rabbitc.subway.jd.parse.ResumeLayout.Block
import com.rabbitc.subway.jd.parse.ResumeLayout.MetaField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ResumeLayout：md2resume 格式 md → 排版块（用 AI 定制产出的真实 md 断言）。 */
class ResumeLayoutTest {

    private val md = """
        # 小兔糖糖_OvO
        intention: 嵌入式软件工程师
        phone: 123-4567-8900
        email: test@outlook.com
        theme: ink
        version: 定制版（嵌入式软件工程师）

        ## 个人优势
        - **MCU控制与RTOS开发** 熟悉 STM32、ESP32-S3 等 Cortex-M 平台；用 C/C++ 与 FreeRTOS 做任务划分。
        - **技能标签** C, C++, FreeRTOS, STM32

        ## 个人项目
        ### STM32H7 多任务智能车主控 | 2025年04月 | 2026年08月
        - **项目概述** 双核异构主控（STM32H7 和 K230）：FreeRTOS 按实时性划分任务。
          - **高速串行通信** DMA 双缓冲加环形 FIFO 做到两路零丢包。
        ### 在职项目 | 2026年08月
        - **项目内容** 独立负责测试工具链与回归脚本两条线。
    """.trimIndent()

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `parse blocks`() {
        val blocks = ResumeLayout.parse(md)
        assertEquals(Block.Name("小兔糖糖_OvO"), blocks[0])
        assertEquals(Block.Meta("intention", "嵌入式软件工程师"), blocks[1])
        assertTrue(blocks[5] is Block.SectionTitle && (blocks[5] as Block.SectionTitle).text == "个人优势")
        // 条目时间：起止齐全 / 只有起始 → 至今
        val item = blocks.filterIsInstance<Block.ItemTitle>().first()
        assertEquals("STM32H7 多任务智能车主控", item.title)
        assertEquals("2025年04月", item.start)
        assertEquals("2026年08月", item.end)
        val item2 = blocks.filterIsInstance<Block.ItemTitle>().last()
        assertEquals("2026年08月", item2.start)
        assertEquals("至今", item2.end)
        // 粗体条目与子条目
        val bullets = blocks.filterIsInstance<Block.Bullet>()
        assertTrue(bullets.any { it.bold == "MCU控制与RTOS开发" })
        assertTrue(bullets.any { it.bold == "高速串行通信" })
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `theme not rendered as meta`() {
        val blocks = ResumeLayout.parse(md)
        assertTrue("theme 是内部字段，不应产出 Meta 块",
            blocks.none { it is Block.Meta && it.key == "theme" })
    }

    // ==================== 头部一行多字段 ====================

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `head row packs 2 to 3 fields in one line`() {
        val line = "phone: 123-4567-8900 | email: test@outlook.com | major: 计算机"
        val blocks = ResumeLayout.parse("# 小兔糖糖_OvO\n$line\n\n## 个人优势")
        assertEquals(Block.Name("小兔糖糖_OvO"), blocks[0])
        val row = blocks[1] as Block.MetaRow
        assertEquals(3, row.fields.size)
        assertEquals(MetaField("phone", "123-4567-8900"), row.fields[0])
        assertEquals(MetaField("email", "test@outlook.com"), row.fields[1])
        assertEquals(MetaField("major", "计算机"), row.fields[2])
        assertTrue(blocks[2] is Block.SectionTitle)
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `head row supports fullwidth bar and drops internal keys`() {
        // 全角竖线 + theme 混在同一行：theme 不应出现在结果里
        val blocks = ResumeLayout.parse("city: 深圳｜theme: ink｜workyears: 3-5年")
        val row = blocks.single() as Block.MetaRow
        assertEquals(listOf("city", "workyears"), row.fields.map { it.key })
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `single field head row stays Meta`() {
        val blocks = ResumeLayout.parse("phone: 123-4567-8900")
        assertEquals(Block.Meta("phone", "123-4567-8900"), blocks.single())
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `prose with colon is not a head row`() {
        val blocks = ResumeLayout.parse("负责主控：FreeRTOS 任务划分")
        assertTrue(blocks.single() is Block.Bullet)
    }

    // ==================== 空值字段 ====================

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `empty meta value is skipped`() {
        // 没填的项（电话/版本）不该在简历上留一个空的「版本：」
        // 一行多字段：空值那项从行里消失，剩下两个照样拼成一行
        val row = ResumeLayout.parse("phone: 123 | version:  | email: a@b.c")
            .filterIsInstance<Block.MetaRow>().single()
        assertEquals(listOf("phone", "email"), row.fields.map { it.key })
        // 一行一个字段：空值也不产出 Meta
        val metas = ResumeLayout.parse("phone: 123\nversion: \nemail: a@b.c")
        assertEquals(
            listOf(Block.Meta("phone", "123"), Block.Meta("email", "a@b.c")),
            metas,
        )
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `head row with only empty values produces nothing`() {
        val blocks = ResumeLayout.parse("# 名字\nphone:  | version: ")
        assertEquals(listOf(Block.Name("名字")), blocks)
    }

    // ==================== 图片 ====================

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `image block defaults to full width`() {
        val blocks = ResumeLayout.parse("![证件照](avatar.jpg)")
        assertEquals(Block.Image("avatar.jpg", "证件照", 100), blocks.single())
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `image block parses width percent`() {
        val blocks = ResumeLayout.parse("![作品截图](shot.png:40%)")
        assertEquals(Block.Image("shot.png", "作品截图", 40), blocks.single())
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `image without alt keeps null`() {
        val blocks = ResumeLayout.parse("![](D:/tmp/a.png)")
        assertEquals("D:/tmp/a.png", (blocks.single() as Block.Image).ref)
        assertEquals(null, (blocks.single() as Block.Image).alt)
    }

    /**
     * 为空。
     */
    @Test
    fun `empty md safe`() {
        assertTrue(ResumeLayout.parse("").isEmpty())
    }
}
