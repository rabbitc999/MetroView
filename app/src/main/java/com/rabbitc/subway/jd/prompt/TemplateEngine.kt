package com.rabbitc.subway.jd.prompt

/**
 * 提示词模板引擎：语法与 JdAssistance（ai-companion）的 TemplateEngine 完全一致，
 * 两个项目里改提示词不用换脑子。
 *
 * ```
 * {{ path.to.value }}                       变量替换；缺失输出空串，不抛错
 * {% if cond %} … {% else %} … {% endif %}  真值判断（非空串 / true / 非空数组 / 非 0）
 * {% for item in list %} … {% endfor %}     遍历数组，循环内可用
 *                                           loop_index / loop_first / loop_last / loop_count
 * {% include "名字" %}                      插入 prompts/名字.tmpl
 * {# 注释 #}                                渲染时丢掉
 * ```
 *
 * 刻意不做表达式求值：模板都是自己写的，条件只有「这个块有没有」。
 * 变量不转义——输出是给模型的纯文本，不是 HTML。
 *
 * 与源项目的两点差异（都为了 Android 这边多线程调用安全）：
 * - 解析结果缓存用 [HashMap] + `@Synchronized`，聊天、招呼语、简历可能并发渲染同一份模板；
 * - 多一个 [renderText]，直接渲染内存里的字符串，供「用户在设置页自己写的模板」用，
 *   那条路的模板不在 classpath 上。
 */
class TemplateEngine(private val loader: (String) -> String) {

    /**
     * token。
     */
    private sealed interface Token {
        /**
         * 文本。
         */
        data class Text(val text: String) : Token
        /**
         * var。
         */
        data class Var(val path: String) : Token
        /**
         * 标签。
         */
        data class Tag(val raw: String) : Token
    }

    /**
     * node。
     */
    private sealed interface Node {
        /**
         * 文本。
         */
        data class Text(val text: String) : Node
        /**
         * var。
         */
        data class Var(val path: String) : Node
        /**
         * cond。
         */
        data class Cond(val path: String, val then: List<Node>, val other: List<Node>) : Node
        /**
         * each。
         */
        data class Each(val item: String, val listPath: String, val body: List<Node>) : Node
        /**
         * include。
         */
        data class Include(val name: String) : Node
    }

    private val parsed = HashMap<String, List<Node>>()

    /** 按模板名渲染（模板由构造时传入的 loader 提供）。 */
    fun render(name: String, model: Map<String, Any?> = emptyMap()): String =
        StringBuilder().also { renderNodes(nodes(name), model, it, 0) }.toString()

    /** 直接渲染一段模板文本（不经过 loader，因此不支持 include）。 */
    fun renderText(source: String, model: Map<String, Any?> = emptyMap()): String {
        val ast = Cursor(tokenize(source)).parseUntil(emptySet()).first
        return StringBuilder().also { renderNodes(ast, model, it, 0) }.toString()
    }

    /**
     * nodes。
     *
     * @param name 名称
     */
    @Synchronized
    private fun nodes(name: String): List<Node> =
        parsed.getOrPut(name) { Cursor(tokenize(loader(name))).parseUntil(emptySet()).first }

    // ---------- 词法 ----------

    /**
     * tokenize。
     *
     * @param source source 参数
     */
    private fun tokenize(source: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        while (i < source.length) {
            val next = listOf(source.indexOf("{{", i), source.indexOf("{%", i), source.indexOf("{#", i))
                .filter { it >= 0 }.minOrNull()
            if (next == null) {
                tokens += Token.Text(source.substring(i))
                break
            }
            if (next > i) tokens += Token.Text(source.substring(i, next))
            val close = when {
                source.startsWith("{{", next) -> "}}"
                source.startsWith("{%", next) -> "%}"
                else -> "#}"
            }
            val end = source.indexOf(close, next + 2)
            require(end >= 0) { "模板里有没闭合的 ${source.substring(next, next + 2)}" }
            val body = source.substring(next + 2, end).trim()
            when (close) {
                "}}" -> tokens += Token.Var(body)
                "%}" -> tokens += Token.Tag(body)
                else -> Unit // 注释直接丢弃
            }
            i = end + 2
        }
        return tokens
    }

    // ---------- 语法 ----------

    /**
     * cursor。
     */
    private inner class Cursor(private val tokens: List<Token>) {
        private var i = 0

        /**
         * 解析until。
         *
         * @param stops stops 参数
         */
        fun parseUntil(stops: Set<String>): Pair<List<Node>, String?> {
            val out = mutableListOf<Node>()
            while (i < tokens.size) {
                when (val token = tokens[i]) {
                    is Token.Text -> {
                        out += Node.Text(token.text)
                        i++
                    }
                    is Token.Var -> {
                        out += Node.Var(token.path)
                        i++
                    }
                    is Token.Tag -> {
                        val tag = token.raw.substringBefore(' ')
                        val arg = token.raw.substringAfter(' ', "").trim()
                        if (tag in stops) return out to tag
                        when (tag) {
                            "if" -> {
                                i++
                                val (then, stop) = parseUntil(setOf("else", "endif"))
                                val other = mutableListOf<Node>()
                                var end: String? = stop
                                if (stop == "else") {
                                    i++
                                    val (elseNodes, stop2) = parseUntil(setOf("endif"))
                                    other += elseNodes
                                    end = stop2
                                }
                                require(end == "endif") { "if 没有对应的 endif" }
                                i++
                                out += Node.Cond(arg, then, other)
                            }
                            "for" -> {
                                i++
                                val match = Regex("""^(\w+)\s+in\s+(.+)$""").find(arg)
                                    ?: error("for 语法应为：for item in list（当前：$arg）")
                                val (body, stop) = parseUntil(setOf("endfor"))
                                require(stop == "endfor") { "for 没有对应的 endfor" }
                                i++
                                out += Node.Each(match.groupValues[1], match.groupValues[2].trim(), body)
                            }
                            "include" -> {
                                i++
                                out += Node.Include(arg.trim('"', '\''))
                            }
                            else -> error("未知模板标签：$tag")
                        }
                    }
                }
            }
            return out to null
        }
    }

    // ---------- 渲染 ----------

    /**
     * 渲染nodes。
     */
    private fun renderNodes(
        nodes: List<Node>, scope: Map<String, Any?>, out: StringBuilder, depth: Int,
    ) {
        require(depth <= MAX_INCLUDE_DEPTH) { "模板 include 层数过深" }
        nodes.forEach { node ->
            when (node) {
                is Node.Text -> out.append(node.text)
                is Node.Var -> out.append(asText(valueOf(scope, node.path)))
                is Node.Cond -> renderNodes(
                    if (truthy(valueOf(scope, node.path))) node.then else node.other, scope, out, depth,
                )
                is Node.Each -> {
                    val list = valueOf(scope, node.listPath) as? List<*> ?: emptyList<Any?>()
                    list.forEachIndexed { index, item ->
                        val inner = HashMap<String, Any?>(scope)
                        inner[node.item] = item
                        inner["loop_index"] = index
                        inner["loop_first"] = index == 0
                        inner["loop_last"] = index == list.lastIndex
                        inner["loop_count"] = list.size
                        renderNodes(node.body, inner, out, depth)
                    }
                }
                is Node.Include -> renderNodes(nodes(node.name), scope, out, depth + 1)
            }
        }
    }

    /**
     * value的。
     *
     * @param scope scope 参数
     * @param path 路径
     */
    private fun valueOf(scope: Map<String, Any?>, path: String): Any? {
        val parts = path.split('.')
        var current: Any? = scope[parts.first()]
        for (part in parts.drop(1)) {
            current = (current as? Map<*, *>)?.get(part) ?: return null
        }
        return current
    }

    /**
     * truthy。
     *
     * @param value 值
     */
    private fun truthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is String -> value.isNotBlank()
        is Number -> value.toDouble() != 0.0
        is Collection<*> -> value.isNotEmpty()
        is Map<*, *> -> value.isNotEmpty()
        else -> true
    }

    /**
     * 作为文本。
     *
     * @param value 值
     */
    private fun asText(value: Any?): String = when (value) {
        null -> ""
        is Boolean -> if (value) "true" else "false"
        else -> value.toString()
    }

    private companion object {
        const val MAX_INCLUDE_DEPTH = 8
    }
}
