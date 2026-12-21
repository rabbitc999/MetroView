package com.rabbitc.subway.jd.parse

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * JD 解析规则（可外置为 `filesDir/jd/jd_rules.json`，设置页「模板与规则」可编辑）。
 *
 * 分两类字段：
 * - **词表**（`noiseExact` / `noiseContain` / `sectionHeads` / `companySuffixes` / `welfareWords` …）：
 *   直接改列表即可，增删一个词就能适配别的招聘平台版式；
 * - **正则**（`rxSalary` 等）：写的是正则**源码字符串**（不是 Regex 对象），
 *   这样既能 JSON 序列化，也方便在 UI 里直接改。
 *
 * 所有默认值等于改造前 [JdParser] 里的常量，因此不配置时行为完全不变。
 * 正则写坏不会崩：编译失败会退回该字段的默认表达式（见 `JdRulesCompiler`）。
 */
@Serializable
data class JdRules(
    // ---------- 过滤：UI 噪声 ----------
    val noiseExact: List<String> = listOf(
        "职位详情", "立即沟通", "更多相似职位",
        "添加住址", "设置家庭住址，通勤距离一目了然", "你的竞争力分析", "查看详细分析",
        "BOSS安全提示", "和你竞争该职位的候选人有", "继续",
    ),
    val noiseContain: List<String> = listOf(
        "立即沟通", "更多相似职位", "竞争力", "PK ", "与TA竞争",
        "安全提示", "举报或消除", "设置家庭住址", "添加住址", "今日活跃", "刚刚活跃",
        "本机已拦截", "BOSS直聘承诺", "雇主可能要求您提供", "向招聘者索取", "面试",
        "安全保障", "点击了解安全须知",
    ),
    /** 底部导航等极短噪声行（长度 ≤ 3 且完全匹配时过滤）。 */
    val noiseShortExact: List<String> = listOf("首页", "消息", "我的"),

    // ---------- 分区标题 ----------
    val sectionHeads: List<String> = listOf(
        "岗位职责", "任职要求", "工作职责", "职位职责", "任职资格", "职位要求", "岗位要求",
        "任职条件", "工作内容", "加分项", "工作地点", "工作时间", "薪资福利", "其他优势",
        "公司信息", "公司福利", "公司亮点", "职位亮点", "行业要求", "培养方向",
    ),
    /** 「职责」段落的候选标题（按顺序取第一个命中的）。 */
    val responsibilityKeys: List<String> = listOf("岗位职责", "工作职责", "职位职责"),
    /** 「要求」段落的候选标题。 */
    val requirementKeys: List<String> = listOf("任职要求", "任职资格", "职位要求", "岗位要求"),
    /** 正文起点标记（详情页里的「职位详情」大标题）。 */
    val bodyMarkers: List<String> = listOf("职位详情"),

    // ---------- 公司 ----------
    val companySuffixes: List<String> = listOf(
        "有限公司", "股份有限公司", "有限责任公司", "集团有限公司", "公司",
    ),
    val companyTraits: List<String> = listOf(
        "已上市", "已退市", "不需要融资", "天使轮", "战略投资", "IPO上市", "融资未公开",
    ),

    // ---------- 福利 ----------
    val welfareWords: List<String> = listOf(
        "五险一金", "五险", "公积金", "双休", "周末双休", "大小周", "带薪年假",
        "年假", "绩效奖金", "年终奖", "十三薪", "14薪", "全勤奖", "餐补", "饭补",
        "交通补助", "住房补贴", "通讯补贴", "定期体检", "节日福利", "生日福利",
        "员工旅游", "旅游", "团建", "股票期权", "弹性工作", "免费班车", "零食下午茶",
        "加班补助", "法定节假日", "节日礼品", "加班费", "商业保险", "免费体检",
    ),

    // ---------- 正则源码 ----------
    /** 1. 第 1 组下限 K，第 2 组上限 K，第 3 组薪数。 */
    val rxSalary: String = """(\d{1,3})\s*[-~–]\s*(\d{1,3})\s*[Kk千]\s*[·•·]?\s*(\d{1,2})?薪?""",
    /** 整段薪资文本（用于定位行与还原原样）。 */
    val rxSalaryFull: String = """(\d{1,3}\s*[-~––]\s*\d{1,3}\s*[Kk千](\s*[·•·]\s*\d{1,2}薪)?)""",
    /** 城市行：城市 · 区 · 商圈。 */
    val rxCityLine: String = """^([\u4e00-\u9fa5]{2,7})[·•]\s*([^·•]{1,10}?[区县])(?:[·•]\s*(.+))?$""",
    val rxExperience: String =
        """(\d{1,2}\s*[-~]\s*\d{1,2}\s*年|\d{1,2}\s*年以上|\d{1,2}\s*年以下|经验不限|应届生|在校生|1年以内|无经验)""",
    val rxEducation: String = """(博士|硕士|本科|大专|中专/中技|高中|初中及以下)""",
    /** HR 同行版式：姓名 · 公司 · 头衔。 */
    val rxHr: String =
        """([\u4e00-\u9fa5]{1,2}(?:女士|先生))\s*[·•]\s*(.+?)\s*[·•]\s*(招聘HR|招聘者|人事专员|人事|HR|老板|猎头).*$""",
    /** HR 单独一行时的姓名行。 */
    val rxHrName: String = """^[\u4e00-\u9fa5]{1,2}(?:女士|先生)$""",
    val rxScale: String = """(\d+\s*[-~]\s*\d+\s*人|少于\s*\d+\s*人|10000人以上|\d+\s*人以上)""",
) {
    /** 用于「恢复默认」与坏配置兜底。 */
    companion object {
        val DEFAULT: JdRules = JdRules()

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
        }

        /**
         * 从 JSON 字符串反序列化。
         *
         * @param text 文本
         */
        fun fromJson(text: String?): JdRules {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching { json.decodeFromString(serializer(), text) }.getOrDefault(DEFAULT)
        }

        /** 严格解析：坏 JSON 返回 null（给设置页校验用，不静默回默认值）。 */
        fun parseOrNull(text: String?): JdRules? {
            if (text.isNullOrBlank()) return null
            return runCatching { json.decodeFromString(serializer(), text) }.getOrNull()
        }

        /**
         * 序列化为 JSON 字符串。
         *
         * @param rules 规则 参数
         */
        fun toJson(rules: JdRules): String = json.encodeToString(serializer(), rules)
    }
}

/**
 * 把 [JdRules] 里的正则源码编译成 [Regex]。
 *
 * 单个表达式写坏不影响其他规则：编译失败退回该字段默认值，
 * 并通过 [warnings] 把出错的字段名报给 UI。
 */
internal class JdRulesCompiler(val rules: JdRules) {

    val warnings = ArrayList<String>()

    /**
     * rx。
     *
     * @param src src 参数
     * @param fallback fallback 参数
     * @param name 名称
     */
    private fun rx(src: String, fallback: String, name: String): Regex =
        runCatching { Regex(src) }.getOrElse {
            warnings.add(name)
            runCatching { Regex(fallback) }.getOrDefault(Regex("(?!)"))
        }

    private val defaults = JdRules.DEFAULT

    val salary = rx(rules.rxSalary, defaults.rxSalary, "rxSalary")
    val salaryFull = rx(rules.rxSalaryFull, defaults.rxSalaryFull, "rxSalaryFull")
    val cityLine = rx(rules.rxCityLine, defaults.rxCityLine, "rxCityLine")
    val experience = rx(rules.rxExperience, defaults.rxExperience, "rxExperience")
    val education = rx(rules.rxEducation, defaults.rxEducation, "rxEducation")
    val hr = rx(rules.rxHr, defaults.rxHr, "rxHr")
    val hrName = rx(rules.rxHrName, defaults.rxHrName, "rxHrName")
    val scale = rx(rules.rxScale, defaults.rxScale, "rxScale")

    /** 分区标题由词表拼正则，词表本身不需要转义风险（逐项 escape）。 */
    val sectionHead: Regex = runCatching {
        Regex("^(" + rules.sectionHeads.joinToString("|") { Regex.escape(it) } + ")[:：]?\\s*$")
    }.getOrElse {
        warnings.add("sectionHeads")
        Regex("^(" + defaults.sectionHeads.joinToString("|") + ")[:：]?\\s*$")
    }

    /** 融资阶段：词表拼成「或」关系，允许 `A轮`~`D轮` 这种带变量的老写法靠默认正则兜底。 */
    val companyTrait: Regex = runCatching {
        Regex("(" + rules.companyTraits.joinToString("|") { Regex.escape(it) } + "|[A-D]轮)")
    }.getOrElse { Regex("""(已上市|已退市|不需要融资|天使轮|[A-D]轮|战略投资|IPO上市|融资未公开)""") }
}
