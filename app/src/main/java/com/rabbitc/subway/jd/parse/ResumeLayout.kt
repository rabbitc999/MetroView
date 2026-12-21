package com.rabbitc.subway.jd.parse

/**
 * md2resume 格式 md → 排版块序列（纯 Kotlin，JVM 可单测）。
 *
 * 约定（同 boss-agent-cli md2resume.py）：
 * - `# 姓名`；头部 `key: value`（intention/phone/email/major/education/github/version/theme…）
 * - **头部支持一行多个字段**：`phone: 199… | email: xx@yy | major: 计算机`，
 *   按 `|`（或全角 `｜`）切分，一行 2~3 个信息，避免个人信息占掉半页
 * - `## 分区`；`### 条目 | 起始 | 结束`（结束为空显示「至今」）
 * - `- **小标题** 正文`；缩进一层的 `-` 是子条目
 * - `技能标签: A, B` 展开为标签列表
 * - `![说明](图片文件名 | 绝对路径)` 插入图片（头像、作品截图）；也可写 `![说明](logo:30%)` 指定宽度
 */
object ResumeLayout {

    /**
     * block。
     */
    sealed class Block {
        /**
         * 名称。
         */
        data class Name(val text: String) : Block()

        /** 单字段头部（旧写法）。 */
        data class Meta(val key: String, val value: String) : Block()

        /** 多字段头部：一行放 2~3 个信息。 */
        data class MetaRow(val fields: List<MetaField>) : Block()

        /**
         * sectiontitle。
         */
        data class SectionTitle(val text: String) : Block()
        /**
         * 条目title。
         */
        data class ItemTitle(val title: String, val start: String?, val end: String?) : Block()
        /**
         * bullet。
         */
        data class Bullet(val bold: String?, val text: String) : Block()
        /**
         * 标签行。
         */
        data class TagRow(val tags: List<String>) : Block()

        /** 图片块：[ref] 为文件名或路径，[widthPercent] 为占正文宽度的百分比（默认 100）。 */
        data class Image(val ref: String, val alt: String?, val widthPercent: Int = 100) : Block()
    }

    /**
     * 元信息field。
     */
    data class MetaField(val key: String, val value: String)

    /** 允许出现在头部的键（`theme` 等内部字段直接丢弃，不渲染）。 */
    private val HEAD_KEYS = setOf(
        "intention", "phone", "email", "major", "education", "github", "version",
        "city", "age", "wechat", "blog", "website", "school", "workyears", "status",
    )

    private val BOLD_RE = Regex("""^\*\*(.+?)\*\*\s*(.*)$""")
    private val IMG_RE = Regex("""^!\[([^\]]*)]\(([^)]+)\)\s*$""")
    private val TAG_KEYS = setOf("技能标签")

    /** 行内字段分隔符：`|` / `｜` / 两个以上空格。 */
    private val SEGMENT_SPLIT = Regex("""\s*[|｜]\s*""")

    /**
     * 把原始数据解析为内部模型。
     *
     * @param md md 参数
     */
    fun parse(md: String): List<Block> {
        val out = ArrayList<Block>()
        val lines = md.lines().map { it.trimEnd() }
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val t = raw.trim()
            i++
            if (t.isEmpty() || t.startsWith("<!--")) continue
            when {
                t.startsWith("### ") -> {
                    val parts = t.removePrefix("### ").split('|').map { it.trim() }
                    val title = parts.getOrNull(0).orEmpty()
                    val start = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
                    val end = parts.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: if (start != null) "至今" else null
                    out.add(Block.ItemTitle(title, start, end))
                }
                t.startsWith("## ") -> out.add(Block.SectionTitle(t.removePrefix("## ").trim()))
                t.startsWith("# ") -> out.add(Block.Name(t.removePrefix("# ").trim()))
                IMG_RE.matches(t) -> {
                    val m = IMG_RE.find(t)!!
                    val ref = m.groupValues[2].trim()
                    val alt = m.groupValues[1].trim().ifBlank { null }
                    out.add(Block.Image(stripWidth(ref).first, alt, stripWidth(ref).second))
                }
                t.startsWith("- ") || t.startsWith("  - ") || (raw.startsWith(" ") && t.startsWith("- ")) -> {
                    val body = t.removePrefix("- ").trim()
                    val m = BOLD_RE.find(body)
                    if (m != null) out.add(Block.Bullet(m.groupValues[1], m.groupValues[2]))
                    else out.add(Block.Bullet(null, body))
                }
                else -> {
                    val row = parseHeadRow(t)
                    if (row != null) {
                        // 全是内部字段（theme 等）→ 整行丢弃，不产出空块
                        if (row.isEmpty()) continue
                        if (row.size == 1) out.add(Block.Meta(row[0].key, row[0].value))
                        else out.add(Block.MetaRow(row))
                        continue
                    }
                    // 非结构正文行按无粗体条目处理
                    out.add(Block.Bullet(null, t))
                }
            }
        }
        return out
    }

    /**
     * 解析头部行：`k1: v1 | k2: v2 | k3: v3`。
     *
     * 返回 null 表示这不是头部行（没有合法 ascii 短键），交给调用方按正文处理。
     * 只保留白名单键（如 `theme` 丢弃）；整行都是未知键时返回空列表 → 视为丢弃。
     */
    private fun parseHeadRow(line: String): List<MetaField>? {
        val segments = line.split(SEGMENT_SPLIT)
        val fields = ArrayList<MetaField>()
        var sawHeadKey = false
        for (seg in segments) {
            val colon = seg.indexOf(':').let { if (it < 0) seg.indexOf('：') else it }
            if (colon <= 0) {
                // 有一段不是 k: v，说明整行不是头部（例如正文里带冒号的长句）
                if (fields.isEmpty()) return null
                return fields
            }
            val key = seg.substring(0, colon).trim()
            val value = seg.substring(colon + 1).trim()
            if (!isHeadKey(key)) {
                if (fields.isEmpty()) return null
                return fields
            }
            sawHeadKey = true
            if (key.lowercase() in HEAD_KEYS) {
                if (key.lowercase() in TAG_KEYS) continue
                // 值为空直接跳过：个人信息没填的项（电话/邮箱/版本…）不要留一个空的「标签：」在简历上
                if (value.isEmpty()) continue
                fields.add(MetaField(key.lowercase(), value))
            }
        }
        return if (sawHeadKey) fields else null
    }

    /** ascii 短键：<=12 字符，仅小写字母/数字/下划线。 */
    private fun isHeadKey(key: String): Boolean =
        key.isNotEmpty() && key.length <= 12 &&
            key.all { (it in 'a'..'z') || (it in '0'..'9') || it == '_' }

    /** `logo:30%` → ("logo", 30)；`photo.png` → ("photo.png", 100)。 */
    private fun stripWidth(ref: String): Pair<String, Int> {
        val idx = ref.lastIndexOf(':')
        if (idx <= 0) return ref to 100
        val tail = ref.substring(idx + 1).trim()
        if (!tail.endsWith("%")) return ref to 100
        val pct = tail.dropLast(1).toIntOrNull() ?: return ref to 100
        return ref.substring(0, idx).trim() to pct.coerceIn(10, 100)
    }
}
