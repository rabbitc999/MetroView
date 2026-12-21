package com.rabbitc.subway.jd.parse

/**
 * BOSS 直聘「职位详情」页 OCR 行 → 结构化 JD 字段。
 *
 * 版式参照（2026-12 实测截图）：
 * ```
 * <职位标题>            <15-30K·16薪>
 * 深圳·宝安区·新安
 * 1-3年   本科            （经验 / 学历图标行）
 * 来女士
 * Anker · 招聘HR
 * 今日活跃·刚改
 * 职位详情
 * <正文：岗位职责：… 任职要求：…>
 * 安克创新科技股份有限公司        ← 公司卡
 * 已上市 · 1000-9999人 · 智能硬件/消费电子
 * BOSS安全提示 …（滤除）
 * 你的竞争力分析 …（滤除）
 * ```
 *
 * **所有规则都来自 [JdRules]**（可外置为 `jd_rules.json` 由设置页编辑）；
 * 不传规则时用 [JdRules.DEFAULT]，等价于改造前写死常量的行为。
 * 纯 JVM 可单测。
 */
object JdParser {

    /**
     * 纯文本 JD（粘贴 / 手填）转成「伪 OCR 行」：单列、按行序给递增比例坐标。
     *
     * 解析器只依赖上下顺序与行间距，伪造坐标即可复用同一套规则，
     * 不需要为文本另写一套解析器。
     */
    fun fromText(text: String): List<JdLine> {
        val rows = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val step = 1f / rows.size.coerceAtLeast(1)
        return rows.mapIndexed { i, raw ->
            JdLine(raw, 0f, i * step, 1f, (i + 1) * step)
        }
    }

    /** 文本入口。 */
    fun parseText(text: String, rules: JdRules = JdRules.DEFAULT): JdFields =
        Engine(rules).parse(fromText(text))

    /**
     * 把原始数据解析为内部模型。
     *
     * @param lines 线路 参数
     * @param rules 规则 参数
     */
    fun parse(lines: List<JdLine>, rules: JdRules = JdRules.DEFAULT): JdFields =
        Engine(rules).parse(lines)

    // ---- 下面几个保留给单测直接断言中间步骤 ----

    /**
     * 判断记录是否为噪声数据。
     *
     * @param line 线路
     * @param rules 规则 参数
     */
    internal fun isNoise(line: JdLine, rules: JdRules = JdRules.DEFAULT): Boolean =
        Engine(rules).isNoise(line)

    /**
     * 从文本中提取薪资与职位。
     *
     * @param lines 线路 参数
     * @param rules 规则 参数
     */
    internal fun findSalaryAndTitle(lines: List<JdLine>, rules: JdRules = JdRules.DEFAULT): Tuple5? =
        Engine(rules).findSalaryAndTitle(lines)

    /**
     * 拆分sections。
     *
     * @param body body 参数
     * @param rules 规则 参数
     */
    internal fun splitSections(body: List<JdLine>, rules: JdRules = JdRules.DEFAULT): Map<String, List<String>> =
        Engine(rules).splitSections(body)

    /** 编译坏正则时返回出错的字段名（给设置页提示用）。 */
    fun ruleWarnings(rules: JdRules): List<String> = JdRulesCompiler(rules).warnings

    // ======================= 规则驱动的实现 =======================

    /**
     * engine。
     */
    private class Engine(private val rules: JdRules) {

        private val c = JdRulesCompiler(rules)

        /**
         * 把原始数据解析为内部模型。
         *
         * @param lines 线路 参数
         */
        fun parse(lines: List<JdLine>): JdFields {
            val all = lines.map { it.copy(text = it.text.trim()) }.filter { !it.isEmpty }
            val f = JdFields()
            val cleaned = all.filter { !isNoise(it) }

            findSalaryAndTitle(cleaned)?.let { (title, sal, minK, maxK, months) ->
                f.title = title
                f.salary = sal
                f.salaryMinK = minK
                f.salaryMaxK = maxK
                f.salaryMonths = months
            }
            findCityLine(cleaned)?.let { (city, district, area) ->
                f.city = city; f.district = district; f.area = area
            }
            // 详细地址是选填：显式标签 > 街道级整行打分；都没有就留给通勤解析兜底
            val allText = all.joinToString("\n") { it.text }
            f.address = JdAddress.extract(allText)
            // 城市行没抓到时，从地址/原文补城市·区·商圈
            val place = JdPlace.complete(f.city, f.district, f.area, f.address, allText)
            f.city = place.city
            f.district = place.district
            f.area = place.area
            findExpEdu(cleaned).let { (exp, edu) ->
                f.experience = exp; f.education = edu
            }
            findHr(cleaned)?.let { (name, company, title) ->
                f.hrName = name; f.hrCompany = company; f.hrTitle = title
            }
            findCompanyCard(cleaned)?.let { (company, stage, scale, industry) ->
                f.company = company; f.companyStage = stage
                f.companyScale = scale; f.companyIndustry = industry
            }
            val body = extractBody(all)
            if (body.isNotEmpty()) {
                f.jdText = body.joinToString("\n") { it.text }
                f.skills = findSkills(body)
                val sections = splitSections(body)
                f.responsibilities = rules.responsibilityKeys.firstNotNullOfOrNull { sections[it] } ?: emptyList()
                f.requirements = rules.requirementKeys.firstNotNullOfOrNull { sections[it] } ?: emptyList()
                f.welfare = extractWelfare(body)
            }
            return f
        }

        // ---------------- 噪声过滤 ----------------
        /**
         * 判断记录是否为噪声数据。
         *
         * @param line 线路
         */
        fun isNoise(line: JdLine): Boolean {
            val t = line.text.replace("\u00A0", " ").trim()
            if (t in rules.noiseExact) return true
            if (t.length <= 3 && t in rules.noiseShortExact) return true
            return rules.noiseContain.any { t.contains(it) }
        }

        // ---------------- 薪资 + 标题 ----------------
        /**
         * 从文本中提取薪资与职位。
         *
         * @param lines 线路 参数
         */
        fun findSalaryAndTitle(lines: List<JdLine>): Tuple5? {
            for (i in lines.indices) {
                val m = c.salaryFull.find(lines[i].text) ?: continue
                val salText = normalizeSalary(m.value)
                val mm = c.salary.find(m.value) ?: continue
                val leftover = lines[i].text.replace(m.value, "").trim(' ', '\t')
                // 标题：同行剩余文本（括号附注如「(MCU)」拼在上一行标题后）；
                // 否则取上方紧邻行（标题可能折两行）
                var title: String? = null
                if (leftover.isNotEmpty() && leftover != "()" && leftover != "（）") {
                    title = if (leftover.startsWith("(") || leftover.startsWith("（")) {
                        val prev = lines.getOrNull(i - 1)?.text?.trim().orEmpty()
                        if (prev.isNotEmpty() && !looksLikeMeta(prev)) prev + leftover else leftover
                    } else leftover
                }
                if (title == null) {
                    val avgGap = avgLineGap(lines)
                    val collected = ArrayList<String>()
                    var j = i - 1
                    var lastTop = lines[i].top
                    while (j >= 0 && collected.size < 2) {
                        val prev = lines[j]
                        val gap = lastTop - prev.bottom
                        if (gap > avgGap * 2.2f) break
                        if (looksLikeMeta(prev.text)) break
                        collected.add(0, prev.text)
                        lastTop = prev.top
                        j--
                    }
                    title = collected.joinToString("").trim().takeIf { it.isNotEmpty() }
                }
                // 清理标题中的空格（BOSS 标题空格均为 OCR/排版产物）
                title = title?.replace(" ", "")
                return Tuple5(
                    title?.takeIf { it.isNotBlank() }, salText,
                    mm.groupValues[1].toIntOrNull(),
                    mm.groupValues[2].toIntOrNull(),
                    mm.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull(),
                )
            }
            return null
        }

        /**
         * lookslike元信息。
         *
         * @param t t 参数
         */
        private fun looksLikeMeta(t: String): Boolean {
            return c.salaryFull.containsMatchIn(t) ||
                c.cityLine.containsMatchIn(t) ||
                t.endsWith("薪") && c.scale.containsMatchIn(t).let { false }
        }

        /**
         * avg线路gap。
         *
         * @param lines 线路 参数
         */
        private fun avgLineGap(lines: List<JdLine>): Float {
            val sorted = lines.sortedBy { it.top }
            val gaps = ArrayList<Float>()
            for (i in 1 until sorted.size) {
                val g = sorted[i].top - sorted[i - 1].top
                if (g > 0.001f) gaps.add(g)
            }
            return if (gaps.isEmpty()) 0.05f else gaps.sorted().let { it[it.size / 2] }
        }

        /**
         * normalize薪资。
         *
         * @param s s 参数
         */
        private fun normalizeSalary(s: String): String =
            s.replace("千", "K").replace(Regex("\\s+"), "").replace("-", "-")

        // ---------------- 城市·区·商圈 ----------------
        /**
         * 获取城市线路。
         *
         * @param lines 线路 参数
         */
        fun findCityLine(lines: List<JdLine>): Triple<String, String, String?>? {
            for (i in lines.indices) {
                val m = c.cityLine.find(lines[i].text)
                if (m != null) {
                    return Triple(
                        m.groupValues[1], m.groupValues[2],
                        m.groupValues[3].trim().takeIf { it.isNotEmpty() },
                    )
                }
            }
            return null
        }

        // ---------------- 经验 / 学历 ----------------
        /**
         * 获取expedu。
         *
         * @param lines 线路 参数
         */
        fun findExpEdu(lines: List<JdLine>): Pair<String?, String?> {
            // 优先页面顶部（城市行附近）的图标行；正文里的「3年以上」不能抢先
            val head = lines.take(10)
            var exp: String? = head.firstNotNullOfOrNull { c.experience.find(it.text)?.value }
            var edu: String? = head.firstNotNullOfOrNull { c.education.find(it.text)?.value }
            if (exp == null || edu == null) {
                for (l in lines) {
                    if (exp == null) c.experience.find(l.text)?.let { exp = it.value }
                    if (edu == null) c.education.find(l.text)?.let { edu = it.value }
                    if (exp != null && edu != null) break
                }
            }
            return exp to edu
        }

        // ---------------- HR 行 ----------------
        /**
         * 获取hr。
         *
         * @param lines 线路 参数
         */
        fun findHr(lines: List<JdLine>): Triple<String, String, String>? {
            for (i in lines.indices) {
                val t = lines[i].text
                // 版式 A：来女士 / Anker · 招聘HR（同行）
                val m = c.hr.find(t)
                if (m != null) {
                    return Triple(m.groupValues[1], m.groupValues[2].trim(), m.groupValues[3])
                }
                // 版式 B：HR 名单独一行，下一行「公司 · 头衔」
                if (c.hrName.matches(t)) {
                    val next = lines.getOrNull(i + 1)?.text ?: ""
                    val parts = next.split('·', '•').map { it.trim() }.filter { it.isNotEmpty() }
                    if (parts.size >= 2) {
                        val title = parts.last()
                        if (title.contains("招聘") || title.contains("HR") ||
                            title.contains("人事") || title == "老板"
                        ) {
                            return Triple(t, parts.dropLast(1).joinToString("·"), title)
                        }
                    }
                }
            }
            return null
        }

        // ---------------- 公司卡 ----------------
        /**
         * 获取companycard。
         *
         * @param lines 线路 参数
         */
        fun findCompanyCard(lines: List<JdLine>): Quadruple? {
            for (i in lines.indices) {
                val l = lines[i]
                // 特征行：「已上市 · 1000-9999人 · 行业」或「20-99人 · 行业」（无融资信息）
                val hasScale = c.scale.containsMatchIn(l.text)
                val hasStage = c.companyTrait.containsMatchIn(l.text)
                val isTraitLine = (hasStage && hasScale) ||
                    (hasScale && (l.text.contains('·') || l.text.contains('•')))
                if (!isTraitLine) continue

                val parts = l.text.split('·', '•').map { it.trim() }.filter { it.isNotEmpty() }
                var stage: String? = null; var scale: String? = null; var industry: String? = null
                for (p in parts) {
                    when {
                        c.companyTrait.containsMatchIn(p) -> stage = p
                        c.scale.containsMatchIn(p) -> scale = p
                        else -> industry = p
                    }
                }
                // 公司名 = 上方最近一行（非噪声、非薪资/城市行）
                var company: String? = null
                for (j in i - 1 downTo maxOf(0, i - 3)) {
                    val prev = lines[j].text
                    if (rules.bodyMarkers.any { prev.contains(it) }) continue
                    if (c.sectionHead.containsMatchIn(prev)) continue
                    if (prev.length in 4..30 && !c.salaryFull.containsMatchIn(prev) &&
                        !c.hr.containsMatchIn(prev) && rules.companySuffixes.any { prev.contains(it) }
                    ) {
                        company = prev
                        break
                    }
                }
                if (company != null) return Quadruple(company, stage, scale, industry)
            }
            return null
        }

        // ---------------- 正文提取 ----------------
        /** 从「职位详情」标题行之后取正文，到公司卡特征行/公司名行处截断。 */
        fun extractBody(lines: List<JdLine>): List<JdLine> {
            // 定位「职位详情」标题行（即使是噪声列表里也保留用于定位）
            var start = -1
            for (i in lines.indices) {
                val t = lines[i].text.replace(" ", "")
                if (rules.bodyMarkers.any { t == it }) { start = i; break }
            }
            if (start < 0) {
                // 兜底：从「岗位职责」类标题行开始
                for (i in lines.indices) {
                    if (c.sectionHead.containsMatchIn(lines[i].text) &&
                        lines[i].text.contains("职责")
                    ) { start = i; break }
                }
            }
            if (start < 0) return emptyList()

            val out = ArrayList<JdLine>()
            for (i in start + 1 until lines.size) {
                val l = lines[i]
                val t = l.text
                // 公司卡：公司名行 + 特征行 → 剔除已收进正文的公司名行后停止
                if (c.companyTrait.containsMatchIn(t) && c.scale.containsMatchIn(t)) {
                    if (out.isNotEmpty()) {
                        val last = out.last().text
                        if (last.length in 4..30 && rules.companySuffixes.any { last.contains(it) }) {
                            out.removeAt(out.size - 1)
                        }
                    }
                    break
                }
                if (isNoise(l)) continue
                if (c.scale.containsMatchIn(t) && (t.contains("·") || t.contains("•")) &&
                    !t.contains("岗位") && !t.contains("职责")
                ) {
                    // 100-499人 · 计算机软件 之类的行也视为公司卡特征（无融资信息时）
                    if (rules.companySuffixes.any { lines.getOrNull(i - 1)?.text?.contains(it) == true }) break
                }
                out.add(l)
            }
            // 统一清理「查看更多/展开/收起」截断尾巴与残留空行
            val cleanedOut = ArrayList<JdLine>()
            for (l in out) {
                val t = l.text.replace(Regex("""[.…·]{1,8}\s*查看更多$"""), "").trim()
                if (t.isEmpty() || t in setOf("查看更多", "展开", "收起", "展开更多")) continue
                cleanedOut.add(l.copy(text = t))
            }
            return cleanedOut
        }

        // ---------------- 技能标签 ----------------
        /**
         * 技能标签块出现在正文最前（「岗位职责」之前）：一行多个短词。
         * 如「RTOS C 通信相关专业 机械设计制造相关专业 嵌入式软件开发经验 ARM开发 计算机相关专业」
         */
        fun findSkills(body: List<JdLine>): List<String> {
            val out = ArrayList<String>()
            for (l in body) {
                val t = l.text.trim()
                if (c.sectionHead.containsMatchIn(t)) break
                if (t.contains("职责") || t.contains("任职")) break
                // 标签行：多个短词、无句读；支持 OCR 的「STM32,|,计算机相关专业」
                if (t.contains("。") || t.contains("；") || t.contains("：")) continue
                val words = JdTags.split(t)
                if (words.size >= 2 && words.all { it.length <= 15 && !it.endsWith("。") }) {
                    out.addAll(words)
                    continue
                }
                // 单词行不收（避免误吞正文），遇到即停
                break
            }
            return out.distinct()
        }

        // ---------------- 分段 ----------------
        /** 按小节标题切分正文；小节内每行（去掉 (1) 等序号）作为条目。 */
        fun splitSections(body: List<JdLine>): Map<String, List<String>> {
            val out = LinkedHashMap<String, MutableList<String>>()
            var current: String? = null
            for (l in body) {
                val t = l.text.trim()
                val m = c.sectionHead.find(t)
                if (m != null) {
                    current = m.groupValues[1]
                    out.getOrPut(current) { ArrayList() }
                    continue
                }
                // 【公司信息】【公司福利】等带内容的段标题也是小节边界
                if (t.startsWith("【")) {
                    val end = t.indexOf('】')
                    if (end > 0) {
                        current = t.substring(1, end)
                        out.getOrPut(current) { ArrayList() }
                        val rest = t.substring(end + 1).trim()
                        if (rest.isNotEmpty()) out.getValue(current).add(stripBullet(rest))
                        continue
                    }
                }
                val cur = current ?: continue
                if (t.isEmpty()) continue
                out.getOrPut(cur) { ArrayList() }.add(stripBullet(t))
            }
            return out
        }

        /**
         * stripbullet。
         *
         * @param t t 参数
         */
        private fun stripBullet(t: String): String =
            t.replace(Regex("""^[(（]?\d{1,2}[)）、.．]\s*"""), "")
                .replace(Regex("""^[•·\-–—*]\s*"""), "")
                .replace(Regex("""^\d{1,2}[.、]\s*"""), "")
                .trim()

        // ---------------- 福利 ----------------
        /** 从正文提取福利关键词：「福利：」「【公司福利】」段 + 常见福利词命中。 */
        fun extractWelfare(body: List<JdLine>): List<String> {
            val text = body.joinToString("\n") { it.text }
            val out = LinkedHashSet<String>()
            // 「福利：xxx+xxx」或「【公司福利】xxx+xxx」整行提取
            val lineR = Regex("""(?:【[^】]*福利】|(?:福利|待遇)[:：])\s*(.+)$""")
            for (l in body) {
                lineR.find(l.text)?.let { m ->
                    m.groupValues[1].split('+', '，', ',', '、', ';', '；')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it.length <= 20 }
                        .forEach { out.add(it) }
                }
            }
            // 关键词表命中时只在表内去重：「五险一金」已命中就不再补「五险」，
            // 「带薪年假」已命中就不再补「年假」；整行解析出来的条目原样保留。
            val hits = rules.welfareWords.filter { text.contains(it) }
            val pruned = hits.filter { a -> hits.none { b -> b.length > a.length && b.contains(a) } }
            out.addAll(pruned)
            return out.toList()
        }
    }
}

/**
 * tuple5。
 */
data class Tuple5(
    val title: String?,
    val salary: String,
    val minK: Int?,
    val maxK: Int?,
    val months: Int?,
)

/**
 * quadruple。
 */
data class Quadruple(
    val company: String,
    val stage: String?,
    val scale: String?,
    val industry: String?,
)
