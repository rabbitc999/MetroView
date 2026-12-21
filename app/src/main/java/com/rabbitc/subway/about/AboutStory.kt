package com.rabbitc.subway.about

/**
 * `assets/about/story.md` 的最小 Markdown 解析，只服务「关于页 → 作者的故事」这一篇。
 *
 * 支持的语法就是这一篇用到的那些：
 * - `# 标题` / `## 一`（这篇的小节只有编号，没有标题名）
 * - 段落（一行一段，段内不换行）
 * - `- 列表项`
 * - ```` ``` ```` 围起来的代码块（保留缩进）
 * - `---` 分隔线
 * - `> 引用`（结尾的署名）
 *
 * 刻意不引第三方 Markdown 库：这篇是固定的、随包发布的资产，语法稳定，
 * 自己解析比为一个文件拉一个依赖划算；同时是纯 Kotlin，JVM 上能直接单测。
 */
object AboutStory {

    /**
     * block。
     */
    sealed class Block {
        /** `# 十四年，从一行字开始` */
        data class Title(val text: String) : Block()

        /** `## 一` —— 这篇的小节只有编号。 */
        data class Heading(val num: String) : Block()

        /**
         * para。
         */
        data class Para(val text: String) : Block()

        /**
         * bullet。
         */
        data class Bullet(val text: String) : Block()

        /**
         * code。
         */
        data class Code(val lines: List<String>) : Block()

        /** `---` */
        data object Rule : Block()

        /** `> 署名` */
        data class Sign(val text: String) : Block()
    }

    private const val FENCE = "```"

    /**
     * 把原始数据解析为内部模型。
     *
     * @param md md 参数
     */
    fun parse(md: String): List<Block> {
        val lines = md.lines()
        val out = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val t = lines[i].trim()
            i++
            when {
                t.isEmpty() -> Unit
                t.startsWith(FENCE) -> {
                    val body = ArrayList<String>()
                    // 代码块内部只做行尾裁切，左侧缩进要留住，不然代码就对不齐了
                    while (i < lines.size && !lines[i].trim().startsWith(FENCE)) {
                        body.add(lines[i].trimEnd())
                        i++
                    }
                    if (i < lines.size) i++   // 吃掉收尾的 ```
                    // 收尾 ``` 前那行空行（以及围栏没闭合时文件末尾的空行）不是内容
                    while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.lastIndex)
                    out.add(Block.Code(body))
                }
                t == "---" || t == "***" -> out.add(Block.Rule)
                t.startsWith("# ") -> out.add(Block.Title(t.removePrefix("# ").trim()))
                t.startsWith("## ") -> out.add(Block.Heading(t.removePrefix("## ").trim()))
                t.startsWith("- ") -> out.add(Block.Bullet(t.removePrefix("- ").trim()))
                t.startsWith("> ") -> out.add(Block.Sign(t.removePrefix("> ").trim()))
                else -> out.add(Block.Para(t))
            }
        }
        return out
    }

    /** 正文字数（只数汉字），用于卡片上那句「约 4000 字」。 */
    fun hanziCount(blocks: List<Block>): Int = blocks.sumOf { b ->
        when (b) {
            is Block.Title -> count(b.text)
            is Block.Heading -> 0
            is Block.Para -> count(b.text)
            is Block.Bullet -> count(b.text)
            is Block.Code -> 0
            is Block.Sign -> 0
            Block.Rule -> 0
        }
    }

    /** 小节数（`## ` 的个数），卡片上用来给个心理预期。 */
    fun sectionCount(blocks: List<Block>): Int = blocks.count { it is Block.Heading }

    /**
     * 关于页卡片上的摘要：取开头两段，超长截断。
     *
     * 取「段」而不是硬截字符，是为了卡片上读起来还是一句完整的话。
     */
    fun lead(blocks: List<Block>, maxBlocks: Int = 2, maxChars: Int = 90): String {
        val paras = blocks.filterIsInstance<Block.Para>().take(maxBlocks)
        val text = paras.joinToString("") { it.text }
        return if (text.length <= maxChars) text else text.take(maxChars).trimEnd() + "……"
    }

    /**
     * 统计。
     *
     * @param s s 参数
     */
    private fun count(s: String): Int = s.count { it in '\u4e00'..'\u9fff' }
}
