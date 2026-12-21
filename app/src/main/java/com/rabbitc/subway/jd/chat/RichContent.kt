package com.rabbitc.subway.jd.chat

/**
 * 把一条 AI 消息拆成「普通文字」和「SVG / HTML 代码块」。
 *
 * 参考 ai-companion 的做法：模型可以用 ```svg / ```html 输出卡片或图，
 * 气泡只显示文字，围栏内容交给 [HtmlPreview] 渲染成 WebView，避免源码摊在聊天里。
 */
object RichContent {

    /**
     * block。
     */
    data class Block(val lang: String, val code: String)

    /**
     * parsed。
     */
    data class Parsed(val text: String, val blocks: List<Block>)

    /** 能渲染成图的语言标记；`xml` 也算（很多模型写 SVG 时标 xml）。 */
    private val RENDERABLE = setOf("svg", "html", "htm", "xml")

    /**
     * 把原始数据解析为内部模型。
     *
     * @param raw raw 参数
     */
    fun parse(raw: String): Parsed {
        val blocks = mutableListOf<Block>()
        val text = StringBuilder()
        var cursor = 0
        while (cursor < raw.length) {
            val start = raw.indexOf(FENCE, cursor)
            if (start < 0) {
                text.append(raw, cursor, raw.length)
                break
            }
            text.append(raw, cursor, start)

            val lineEnd = raw.indexOf('\n', start)
            if (lineEnd < 0) {
                // 只有开头没有换行，说明还在流式输出中途，原样当文字
                text.append(raw, start, raw.length)
                break
            }
            val lang = raw.substring(start + FENCE.length, lineEnd).trim().lowercase()
            val end = raw.indexOf(FENCE, lineEnd + 1)
            if (end < 0) {
                // 围栏没闭合：可能还在生成，先当普通文字，闭合后下一帧再渲染
                text.append(raw, start, raw.length)
                break
            }
            val code = raw.substring(lineEnd + 1, end).trim()
            val looksLikeMarkup = code.startsWith("<svg", true) || code.startsWith("<!doctype", true) ||
                code.startsWith("<html", true)
            if (lang in RENDERABLE || looksLikeMarkup) {
                blocks += Block(if (lang.isBlank()) "svg" else lang, code)
            } else {
                // 其它语言（kotlin / json 之类）原样留在文字里
                text.append(raw, start, end + FENCE.length)
            }
            cursor = end + FENCE.length
        }
        return Parsed(text.toString().trim(), blocks)
    }

    /**
     * 判断blocks是否成立。
     *
     * @param raw raw 参数
     */
    fun hasBlocks(raw: String): Boolean = parse(raw).blocks.isNotEmpty()

    private const val FENCE = "```"
}
