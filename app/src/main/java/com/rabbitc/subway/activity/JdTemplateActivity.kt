package com.rabbitc.subway.activity

import android.content.Intent
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi
import com.rabbitc.subway.jd.parse.JdTemplateRender
import com.rabbitc.subway.jd.parse.JdTemplates
import com.rabbitc.subway.jd.parse.JdRules
import com.rabbitc.subway.jd.parse.ScoringConfig
import com.rabbitc.subway.jd.parse.UserProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模板与规则：把原来写死在代码里的东西搬到界面里改。
 *
 * 五项：
 * 1. JD 解析规则（[JdRules]）——**表单**，不是 JSON：词表一行一个词，正则可选、写坏会被拦下
 * 2. 招呼语正文（[JdTemplates.greetingFull]，支持 `{{name}}` 等占位符）
 * 3. 招呼语短版（正文里的 `{{short}}`）
 * 4. 招呼语 AI 提示词（system）
 * 5. 简历定制 AI 提示词（system）
 *
 * 规则用表单是因为 JSON 对普通用户不友好：引号、逗号、转义错一个就整份作废。
 * 表单只暴露「词表」和「正则」两类，前者是纯文本行，后者给逐条校验 + 单条恢复默认。
 *
 * 未保存就切换项时，草稿留在内存里（[drafts]），切回来还在；「保存」一次写两个文件
 * （`jd_rules.json` / `templates.json`），「恢复默认」只重置当前项。
 */
class JdTemplateActivity : AppCompatActivity() {

    /**
     * 条目。
     */
    private enum class Item(val label: String) {
        RULES("解析规则"),
        GREETING("招呼语正文"),
        GREETING_SHORT("招呼语短版"),
        GREETING_PROMPT("招呼语提示词"),
        RESUME_PROMPT("简历提示词"),
    }

    /** 词表字段：一行一个词。 */
    private class ListDef(
        val key: String,
        val label: String,
        val hint: String,
        val get: (JdRules) -> List<String>,
        val set: (JdRules, List<String>) -> JdRules,
    )

    /** 正则字段：写的是表达式源码字符串。 */
    private class RxDef(
        val key: String,
        val label: String,
        val hint: String,
        val get: (JdRules) -> String,
        val set: (JdRules, String) -> JdRules,
    )

    private lateinit var editor: EditText
    private lateinit var hintView: TextView
    private lateinit var chipRow: LinearLayout
    private lateinit var formScroll: ScrollView
    private lateinit var formBox: LinearLayout

    private var rules = JdRules.DEFAULT
    private var templates = JdTemplates.DEFAULT

    /** 四项文本草稿：切换项不丢未保存内容。规则走表单，不进这里。 */
    private val drafts = HashMap<Item, String>()

    /** 表单控件：key → EditText，收集/回填都靠它。 */
    private val edits = HashMap<String, EditText>()

    private var current = Item.RULES

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_template)

        editor = findViewById(R.id.jdTplEditor)
        hintView = findViewById(R.id.jdTplHint)
        chipRow = findViewById(R.id.jdTplChips)
        formScroll = findViewById(R.id.jdTplFormScroll)
        formBox = findViewById(R.id.jdTplForm)

        findViewById<View>(R.id.jdTplBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.jdTplSaveBtn).setOnClickListener { save() }
        findViewById<View>(R.id.jdTplResetBtn).setOnClickListener { resetCurrent() }
        findViewById<View>(R.id.jdTplCheckBtn).setOnClickListener { check() }
        findViewById<View>(R.id.jdTplExportBtn).setOnClickListener { exportJson() }

        JdUi.bg {
            val store = JdStores.profile(this)
            val r = store.loadRules()
            val t = store.loadTemplates()
            JdUi.ui(this) {
                rules = r
                templates = t
                drafts[Item.GREETING] = t.greetingFull
                drafts[Item.GREETING_SHORT] = t.greetingShort
                drafts[Item.GREETING_PROMPT] = t.greetingAiSystem
                drafts[Item.RESUME_PROMPT] = t.resumeAiSystem
                buildChips()
                buildRuleForm()
                switchTo(current, keepDraft = false)
            }
        }
    }

    // ==================== 规则表单 ====================

    private val wordDefs = listOf(
        ListDef(
            "noiseExact", "噪声词（整行相同才丢）",
            "招聘 App 的导航和按钮文案，整行等于这个词就整行扔掉。",
            { it.noiseExact }, { r, v -> r.copy(noiseExact = v) },
        ),
        ListDef(
            "noiseContain", "噪声词（含该词就丢）",
            "行里出现就算废话，适合页脚、安全提示这类整段文案。",
            { it.noiseContain }, { r, v -> r.copy(noiseContain = v) },
        ),
        ListDef(
            "noiseShortExact", "短行噪声",
            "长度 6 个字以内、且整行等于才丢，用来清掉「首页 / 我的」这类残留。",
            { it.noiseShortExact }, { r, v -> r.copy(noiseShortExact = v) },
        ),
        ListDef(
            "welfareWords", "福利词",
            "职位里出现这些词会记成标签，也能参与评分。想让它认「年终奖」就加一行。",
            { it.welfareWords }, { r, v -> r.copy(welfareWords = v) },
        ),
        ListDef(
            "companySuffixes", "公司后缀",
            "从标题里切公司名用，例如「深圳市 xx 科技有限公司」。",
            { it.companySuffixes }, { r, v -> r.copy(companySuffixes = v) },
        ),
        ListDef(
            "companyTraits", "公司标签",
            "融资阶段、规模等描述词，从公司信息里剔掉。A-D 轮是规则自动认的，不用写。",
            { it.companyTraits }, { r, v -> r.copy(companyTraits = v) },
        ),
    )

    private val sectionDefs = listOf(
        ListDef(
            "sectionHeads", "分区标题",
            "JD 里出现这些标题，下面的内容才会被当成正文。",
            { it.sectionHeads }, { r, v -> r.copy(sectionHeads = v) },
        ),
        ListDef(
            "responsibilityKeys", "岗位职责的标题写法",
            "命中哪一个，就把那一段当成岗位职责。",
            { it.responsibilityKeys }, { r, v -> r.copy(responsibilityKeys = v) },
        ),
        ListDef(
            "requirementKeys", "任职要求的标题写法",
            "命中哪一个，就把那一段当成任职要求。",
            { it.requirementKeys }, { r, v -> r.copy(requirementKeys = v) },
        ),
        ListDef(
            "bodyMarkers", "正文起点标记",
            "从这一行之后才开始收正文，前面都当页面壳子。",
            { it.bodyMarkers }, { r, v -> r.copy(bodyMarkers = v) },
        ),
    )

    private val rxDefs = listOf(
        RxDef(
            "rxSalary", "薪资（简版）",
            "匹配「15-25K」「20-40元/时」这类。改不动就别动。",
            { it.rxSalary }, { r, v -> r.copy(rxSalary = v) },
        ),
        RxDef(
            "rxSalaryFull", "薪资（完整）",
            "带「·13薪」等后缀的完整薪资行。",
            { it.rxSalaryFull }, { r, v -> r.copy(rxSalaryFull = v) },
        ),
        RxDef(
            "rxCityLine", "城市行",
            "「深圳·南山区·科技园」这类一行城市 + 区域。",
            { it.rxCityLine }, { r, v -> r.copy(rxCityLine = v) },
        ),
        RxDef(
            "rxExperience", "经验要求",
            "「3-5年」「1年以内」「应届」都靠它。",
            { it.rxExperience }, { r, v -> r.copy(rxExperience = v) },
        ),
        RxDef(
            "rxEducation", "学历要求",
            "本科 / 硕士 / 大专这类。",
            { it.rxEducation }, { r, v -> r.copy(rxEducation = v) },
        ),
        RxDef(
            "rxHr", "招聘者称谓",
            "「张先生」「李女士·HR」这类，用来切出招聘者。",
            { it.rxHr }, { r, v -> r.copy(rxHr = v) },
        ),
        RxDef(
            "rxHrName", "招聘者姓名",
            "只有姓名的短行。",
            { it.rxHrName }, { r, v -> r.copy(rxHrName = v) },
        ),
        RxDef(
            "rxScale", "公司规模",
            "「500-999人」「10000人以上」这类。",
            { it.rxScale }, { r, v -> r.copy(rxScale = v) },
        ),
    )

    /** 表单只搭一次，之后靠 [fillForm] 回填。 */
    private fun buildRuleForm() {
        formBox.removeAllViews()
        edits.clear()

        addGroup("词表", "一行一个词。想多认一个就加一行，想不认就删掉那行。")
        wordDefs.forEach { formBox.addView(listBlock(it)) }

        addGroup("分区", "解析器靠这些标题把 JD 切成职责 / 要求。招聘 App 换说法时改这里。")
        sectionDefs.forEach { formBox.addView(listBlock(it)) }

        addGroup("正则（一般不用动）", "每条都会当场校验：写坏了会提示是哪一条，不会让整份配置作废。")
        rxDefs.forEach { formBox.addView(rxBlock(it)) }

        fillForm(rules)
    }

    /** 把一份规则回填到表单控件。 */
    private fun fillForm(r: JdRules) {
        wordDefs.forEach { d -> edits[d.key]?.setText(d.get(r).joinToString("\n")) }
        sectionDefs.forEach { d -> edits[d.key]?.setText(d.get(r).joinToString("\n")) }
        rxDefs.forEach { d -> edits[d.key]?.setText(d.get(r)) }
    }

    /**
     * 从表单收集规则。正则编译不过就返回 null（已 toast + 定位到那条），避免存进去之后
     * 悄悄退回默认值——用户会以为自己改成功了。
     */
    private fun collectRules(): JdRules? {
        var out = rules
        (wordDefs + sectionDefs).forEach { d ->
            val words = edits[d.key]?.text?.toString().orEmpty()
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            out = d.set(out, words)
        }
        for (d in rxDefs) {
            val edit = edits[d.key] ?: continue
            // 正则里不该有换行，粘贴时带进来的换行直接去掉，省得白白报错
            val src = edit.text.toString().replace("\n", "").trim()
                .ifBlank { d.get(JdRules.DEFAULT) }
            if (src != edit.text.toString()) edit.setText(src)
            val err = runCatching { Regex(src) }.exceptionOrNull()
            if (err != null) {
                JdUi.toast(this, "「${d.label}」写坏了，先改回来再保存")
                edit.requestFocus()
                val r = Rect(0, 0, edit.width.coerceAtLeast(1), edit.height.coerceAtLeast(1))
                edit.requestRectangleOnScreen(r, true)
                return null
            }
            out = d.set(out, src)
        }
        return out
    }

    /**
     * 添加group。
     *
     * @param title 标题
     * @param desc desc 参数
     */
    private fun addGroup(title: String, desc: String) {
        formBox.addView(
            TextView(this).apply {
                text = title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.qq_text))
                setPadding(0, if (formBox.childCount == 0) 0 else dp(16), 0, dp(2))
            }
        )
        formBox.addView(
            TextView(this).apply {
                text = desc
                textSize = 11f
                setTextColor(getColor(R.color.qq_muted))
                setPadding(0, 0, 0, dp(10))
            }
        )
    }

    /**
     * 列表block。
     *
     * @param d d 参数
     */
    private fun listBlock(d: ListDef): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        box.addView(
            titleRow(d.label) {
                edits[d.key]?.setText(d.get(JdRules.DEFAULT).joinToString("\n"))
            }
        )
        box.addView(descText(d.hint))
        val value = d.get(rules)
        val edit = newEdit(mono = false).apply {
            setText(value.joinToString("\n"))
            minLines = value.size.coerceIn(2, 6)
        }
        edits[d.key] = edit
        box.addView(edit, blockLp())
        return box
    }

    /**
     * rxblock。
     *
     * @param d d 参数
     */
    private fun rxBlock(d: RxDef): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        box.addView(
            titleRow(d.label) {
                edits[d.key]?.setText(d.get(JdRules.DEFAULT))
            }
        )
        box.addView(descText(d.hint))
        val edit = newEdit(mono = true).apply {
            setText(d.get(rules))
            minLines = 2
        }
        edits[d.key] = edit
        box.addView(edit, blockLp())
        return box
    }

    /** 字段标题行：左边名字，右边「默认」单条还原。 */
    private fun titleRow(label: String, onReset: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.qq_text))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            TextView(this).apply {
                text = "默认"
                textSize = 11f
                setTextColor(getColor(R.color.qq_blue_dark))
                setPadding(dp(10), dp(4), dp(2), dp(4))
                setOnClickListener { onReset() }
            }
        )
        return row
    }

    /**
     * desc文本。
     *
     * @param text 文本
     */
    private fun descText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(getColor(R.color.qq_muted))
        setPadding(0, dp(2), 0, 0)
    }

    /**
     * new编辑。
     *
     * @param mono mono 参数
     */
    private fun newEdit(mono: Boolean): EditText = EditText(this).apply {
        background = getDrawable(R.drawable.bg_block_text)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        textSize = if (mono) 11f else 13f
        typeface = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        setTextColor(getColor(R.color.qq_text))
        setHintTextColor(getColor(R.color.qq_muted))
        gravity = Gravity.TOP or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }

    /**
     * blocklp。
     */
    private fun blockLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(6) }

    // ==================== 选择器 ====================

    /**
     * 构建chips。
     */
    private fun buildChips() {
        chipRow.removeAllViews()
        Item.entries.forEach { item ->
            val chip = TextView(this).apply {
                text = item.label
                textSize = 13f
                setTextColor(getColor(R.color.qq_muted))
                setBackgroundResource(R.drawable.bg_direction_chip)
                val padH = dp(14)
                val padV = dp(8)
                setPadding(padH, padV, padH, padV)
                isSelected = item == current
                setOnClickListener { switchTo(item) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
            chipRow.addView(chip, lp)
        }
    }

    /**
     * 切换编辑项。
     *
     * @param keepDraft 是否把当前编辑框内容存回草稿；首次进入（编辑框还空）要传 false，
     *                  否则会把刚载入的默认内容覆盖成空串
     */
    private fun switchTo(item: Item, keepDraft: Boolean = true) {
        // 先把当前编辑框内容存回草稿，切回来不丢；规则是表单，没有草稿可存
        if (keepDraft && current != Item.RULES) drafts[current] = editor.text.toString()
        current = item
        for (i in 0 until chipRow.childCount) {
            val chip = chipRow.getChildAt(i) as TextView
            val sel = Item.entries[i] == item
            chip.isSelected = sel
            chip.setTextColor(getColor(if (sel) R.color.qq_blue_dark else R.color.qq_muted))
        }
        val isRules = item == Item.RULES
        formScroll.visibility = if (isRules) View.VISIBLE else View.GONE
        editor.visibility = if (isRules) View.GONE else View.VISIBLE
        if (!isRules) {
            editor.setText(drafts[item].orEmpty())
            // 光标归零并滚回顶部：否则 setText 后停在文末，一进来看到的是文件尾巴
            editor.setSelection(0)
            editor.scrollTo(0, 0)
            editor.gravity = Gravity.TOP or Gravity.START
        } else {
            formScroll.post { formScroll.scrollTo(0, 0) }
        }
        hintView.text = hintOf(item)
    }

    /**
     * 提示的。
     *
     * @param item 列表项
     */
    private fun hintOf(item: Item): String = when (item) {
        Item.RULES -> "改词表就够了。每行一个词，改完点右上角保存；正则写坏会当场提示是哪一条。"
        Item.GREETING -> "招呼语正文。可用：" + placeholders() + "；{{short}} 会被短版替换。" +
            "想「有这条素材才出这一段」可写 {% if fact2 %}…{% endif %}。"
        Item.GREETING_SHORT -> "短版招呼语（时间原因只发前两段时用）。可用：" + placeholders()
        Item.GREETING_PROMPT -> "AI 写招呼语的 system 提示词，同样支持占位符；不写占位符就原样使用。"
        Item.RESUME_PROMPT -> "AI 定制简历的 system 提示词。改这里等于改「怎么裁剪简历」的规则。"
    }

    /**
     * placeholders。
     */
    private fun placeholders(): String =
        JdTemplates.PLACEHOLDERS.joinToString("、") { "{{${it.first}}}" }

    // ==================== 动作 ====================

    /**
     * 把数据持久化到本地存储。
     */
    private fun save() {
        if (current != Item.RULES) drafts[current] = editor.text.toString()
        val parsed = collectRules() ?: return

        val tpl = templates.copy(
            greetingFull = drafts[Item.GREETING].orEmpty().ifBlank { JdTemplates.DEFAULT.greetingFull },
            greetingShort = drafts[Item.GREETING_SHORT].orEmpty().ifBlank { JdTemplates.DEFAULT.greetingShort },
            greetingAiSystem = drafts[Item.GREETING_PROMPT].orEmpty().ifBlank { JdTemplates.DEFAULT.greetingAiSystem },
            resumeAiSystem = drafts[Item.RESUME_PROMPT].orEmpty().ifBlank { JdTemplates.DEFAULT.resumeAiSystem },
        )

        JdUi.bg {
            val store = JdStores.profile(this)
            store.saveRules(parsed)
            store.saveTemplates(tpl)
            JdUi.ui(this) {
                rules = parsed
                templates = tpl
                JdUi.toast(this, "已保存，下次解析/生成生效")
            }
        }
    }

    /**
     * 重置当前。
     */
    private fun resetCurrent() {
        if (current == Item.RULES) {
            fillForm(JdRules.DEFAULT)
            formScroll.post { formScroll.scrollTo(0, 0) }
            JdUi.toast(this, "已恢复默认规则（记得保存）")
            return
        }
        val text = when (current) {
            Item.GREETING -> JdTemplates.DEFAULT.greetingFull
            Item.GREETING_SHORT -> JdTemplates.DEFAULT.greetingShort
            Item.GREETING_PROMPT -> JdTemplates.DEFAULT.greetingAiSystem
            Item.RESUME_PROMPT -> JdTemplates.DEFAULT.resumeAiSystem
            Item.RULES -> ""
        }
        drafts[current] = text
        editor.setText(text)
        editor.setSelection(0)
        editor.scrollTo(0, 0)
        JdUi.toast(this, "已恢复本项默认（记得保存）")
    }

    /** 校验：规则表单查空表 + 正则编译；文本项查占位符。 */
    private fun check() {
        when (current) {
            Item.RULES -> {
                val parsed = collectRules() ?: return
                val empty = (wordDefs + sectionDefs).filter { it.get(parsed).isEmpty() }.map { it.label }
                JdUi.toast(
                    this,
                    if (empty.isNotEmpty()) "这些表是空的，解析会缺东西：${empty.joinToString("、")}"
                    else "规则可用：${parsed.sectionHeads.size} 个分区标题、" +
                        "${parsed.welfareWords.size} 个福利词、${parsed.companySuffixes.size} 个公司后缀",
                )
            }
            else -> {
                val text = editor.text.toString()
                val known = JdTemplates.PLACEHOLDERS.map { it.first }.toSet() + "short"
                val bad = Regex("""\{\{\s*([a-zA-Z_0-9]+)\s*\}\}""").findAll(text)
                    .map { it.groupValues[1] }
                    .filter { it !in known }
                    .distinct()
                    .toList()
                // 控制块写坏（少 endif / for 语法错）在渲染时才炸，这里先试渲染一遍，别等到生成才报错
                val broken = runCatching { JdTemplateRender.fill(text, emptyMap()) }.exceptionOrNull()?.message
                JdUi.toast(
                    this,
                    when {
                        broken != null -> "模板语法有问题：$broken"
                        bad.isEmpty() -> "占位符都能对上"
                        else -> "未知占位符：${bad.joinToString("、")}（会原样保留）"
                    },
                )
            }
        }
    }

    /**
     * 导出完整配置为 JSON（`filesDir/jd/exports/jd-config-<时间>.json`），并弹分享。
     *
     * 导出的是一个备份包：解析规则、招呼语模板、评分口径、个人信息（含简历结构）、简历主稿 md。
     * 换机或改坏配置后可以照它恢复，也方便把「自己的口径」发给别人。
     */
    private fun exportJson() {
        if (current != Item.RULES) drafts[current] = editor.text.toString()
        val parsed = collectRules() ?: return
        val tpl = templates.copy(
            greetingFull = drafts[Item.GREETING].orEmpty().ifBlank { templates.greetingFull },
            greetingShort = drafts[Item.GREETING_SHORT].orEmpty().ifBlank { templates.greetingShort },
            greetingAiSystem = drafts[Item.GREETING_PROMPT].orEmpty().ifBlank { templates.greetingAiSystem },
            resumeAiSystem = drafts[Item.RESUME_PROMPT].orEmpty().ifBlank { templates.resumeAiSystem },
        )

        JdUi.bg {
            val store = JdStores.profile(this)
            val payload = buildJsonObject {
                put("format", "metro-jd-config")
                put("version", 1)
                put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
                put("rules", Json.parseToJsonElement(JdRules.toJson(parsed)))
                put("templates", Json.parseToJsonElement(JdTemplates.toJson(tpl)))
                put(
                    "scoring",
                    Json.parseToJsonElement(Json.encodeToString(ScoringConfig.serializer(), store.loadScoringConfig())),
                )
                put(
                    "profile",
                    Json.parseToJsonElement(Json.encodeToString(UserProfile.serializer(), store.loadProfile())),
                )
                put("resumeMainMd", store.loadResumeMd())
            }
            val text = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), payload)
            val dir = File(filesDir, "jd/exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
            val out = File(dir, "jd-config-$stamp.json")
            val ok = runCatching { out.writeText(text) }.isSuccess

            JdUi.ui(this) {
                if (!ok) {
                    JdUi.toast(this, "写入失败")
                } else {
                    JdUi.toast(this, "已导出 ${out.name}（${text.length / 1024} KB）")
                    share(out)
                }
            }
        }
    }

    /**
     * share。
     *
     * @param file 文件
     */
    private fun share(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    "导出配置",
                )
            )
        }.onFailure {
            JdUi.toast(this, "没有能分享的应用，文件在 ${file.absolutePath}")
        }
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param v v 参数
     */
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
