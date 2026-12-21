package com.rabbitc.subway.activity

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdAnalyzer
import com.rabbitc.subway.jd.JdPipeline
import com.rabbitc.subway.jd.JdRecord
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi
import com.rabbitc.subway.jd.parse.JobScorer

/**
 * JD 详情：看分、改通勤模式、手填公司站、生成招呼语/定制简历、改投递状态。
 *
 * 评分与匹配都是「解析时算好存快照」，进页面不做重活；只有点「重算」或切换模式
 * 才会重新跑一次通勤（可能要调高德定位，走后台线程）。
 */
class JdDetailActivity : AppCompatActivity() {

    private lateinit var id: String
    private var record: JdRecord? = null
    private var mode = JobScorer.CommuteMode.METRO

    private lateinit var headTitle: TextView
    private lateinit var statusBtn: TextView
    private lateinit var aiStatus: TextView
    private lateinit var greetingPreview: TextView
    private lateinit var modeMetroBtn: Button
    private lateinit var modeWalkBtn: Button
    private lateinit var modeManualBtn: Button

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_detail)

        id = intent.getStringExtra(EXTRA_ID).orEmpty()
        if (id.isBlank()) {
            finish()
            return
        }

        headTitle = findViewById(R.id.jdDetailHeadTitle)
        statusBtn = findViewById(R.id.jdStatusBtn)
        aiStatus = findViewById(R.id.dvAiStatus)
        greetingPreview = findViewById(R.id.dvGreetingPreview)
        modeMetroBtn = findViewById(R.id.btnModeMetro)
        modeWalkBtn = findViewById(R.id.btnModeWalk)
        modeManualBtn = findViewById(R.id.btnModeManual)

        findViewById<View>(R.id.jdDetailBackBtn).setOnClickListener { finish() }
        statusBtn.setOnClickListener { pickStatus() }
        modeMetroBtn.setOnClickListener { switchMode(JobScorer.CommuteMode.METRO) }
        modeWalkBtn.setOnClickListener { switchMode(JobScorer.CommuteMode.WALK) }
        modeManualBtn.setOnClickListener { switchMode(JobScorer.CommuteMode.MANUAL) }
        findViewById<View>(R.id.btnRecompute).setOnClickListener { recompute(null) }
        findViewById<View>(R.id.btnPickStation).setOnClickListener { askStation() }
        findViewById<View>(R.id.btnEditRaw).setOnClickListener { editRaw() }
        findViewById<View>(R.id.btnEditFields).setOnClickListener { editFields() }
        findViewById<View>(R.id.dvRawText).setOnClickListener { editRaw() }
        findViewById<View>(R.id.btnGreeting).setOnClickListener { generateGreeting() }
        findViewById<View>(R.id.btnResume).setOnClickListener { generateResume() }
        findViewById<View>(R.id.btnAiChat).setOnClickListener { JdChatActivity.open(this, id) }
        greetingPreview.setOnClickListener { openText(JdTextActivity.KIND_GREETING) }
        findViewById<View>(R.id.btnDelete).setOnClickListener { confirmDelete() }
    }

    /**
     * 生命周期回调：界面回到前台时恢复状态或刷新数据。
     */
    override fun onResume() {
        super.onResume()
        load()
    }

    // ==================== 数据 ====================

    /**
     * 从本地存储读取数据。
     */
    private fun load() {
        JdUi.bg {
            val r = JdStores.records(this).get(id)
            JdUi.ui(this) {
                if (r == null) {
                    finish()
                    return@ui
                }
                record = r
                mode = runCatching { JobScorer.CommuteMode.valueOf(r.mode) }
                    .getOrDefault(JobScorer.CommuteMode.METRO)
                bind(r)
            }
        }
    }

    /**
     * 绑定数据与视图。
     *
     * @param r r 参数
     */
    private fun bind(r: JdRecord) {
        val f = r.fields
        headTitle.text = f.title ?: "JD 详情"

        tv(R.id.dvJobTitle, f.title ?: "（未识别到职位名）")
        // 空字段直接隐藏整行，不留在界面上当「未识别」标签
        val salaryView = findViewById<TextView>(R.id.dvSalary)
        salaryView.text = f.salary.orEmpty()
        salaryView.visibility = if (f.salary.isNullOrBlank()) View.GONE else View.VISIBLE

        val companyText = buildString {
            f.company?.takeIf { it.isNotBlank() }?.let { append(it) }
            JdUi.stageLabel(f.companyStage).takeIf { it.isNotEmpty() }?.let {
                if (isNotEmpty()) append(" ")
                append(it)
            }
            f.companyScale?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append(" · ")
                append(it)
            }
            f.companyIndustry?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append(" · ")
                append(it)
            }
        }
        bindMeta(R.id.dvCompany, companyText)

        val locationText = buildString {
            val area = r.location
            val address = f.address?.trim().orEmpty()
            when {
                address.isBlank() -> append(area)
                area.isBlank() -> append(address)
                else -> append(area).append(" · ").append(address)
            }
        }
        bindMeta(R.id.dvLocation, locationText)
        bindMeta(
            R.id.dvExpEdu,
            listOfNotNull(
                f.experience?.takeIf { it.isNotBlank() },
                f.education?.takeIf { it.isNotBlank() },
            ).joinToString(" / "),
        )

        val extras = mutableListOf<String>()
        f.jobType?.takeIf { it.isNotBlank() }?.let { extras.add(it) }
        f.department?.takeIf { it.isNotBlank() }?.let { extras.add(it) }
        f.headcount?.takeIf { it.isNotBlank() }?.let { extras.add(it) }
        f.workSchedule?.takeIf { it.isNotBlank() }?.let { extras.add(it) }
        f.publishedAt?.takeIf { it.isNotBlank() }?.let { extras.add("${it}发布") }
        f.deadline?.takeIf { it.isNotBlank() }?.let { extras.add("截止 $it") }
        f.companyWebsite?.takeIf { it.isNotBlank() }?.let { extras.add(it) }
        findViewById<TextView>(R.id.dvExtra).apply {
            text = extras.joinToString(" · ")
            visibility = if (extras.isEmpty()) View.GONE else View.VISIBLE
        }

        bindMeta(
            R.id.dvHr,
            listOfNotNull(f.hrName, f.hrCompany, f.hrTitle)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" · "),
        )
        bindMeta(
            R.id.dvSkills,
            f.skills.map { it.trim() }.filter { it.isNotBlank() }.joinToString(" / "),
        )

        tv(R.id.dvTotal, JdUi.fmt(r.scoreTotal))
        tv(R.id.dvScoreMax, "/ ${JdUi.fmt(r.scoreMax)}")
        tv(R.id.dvTier, r.tier.ifBlank { "未评分" })
        tv(R.id.dvVerdict, r.verdict)
        tv(R.id.dvExpNote, "经验系数：${r.expNote.ifBlank { "—" }}")

        val parts = r.scoreParts
        tv(R.id.dvCommutePart, parts.getOrElse(0) { "通勤 —" })
        tv(R.id.dvBenefitPart, parts.getOrElse(1) { "待遇 —" })
        tv(R.id.dvSalaryPart, parts.getOrElse(2) { "薪资 —" })
        tv(R.id.dvExtraPart, parts.getOrElse(3) { "附加 —" })

        tv(R.id.dvCommuteText, r.commuteText.ifBlank { "通勤未计算" })
        tv(R.id.dvMatchScore, "${r.matchScore} / 100")
        tv(R.id.dvMatchDetail, r.matchDetail.ifBlank { "暂无可比字段" })
        bindRaw(r)
        statusBtn.text = r.status

        val dirLabel = JdAnalyzer.directionLabel(r.direction)
        aiStatus.text = buildString {
            append("方向：").append(dirLabel)
            append(" · 招呼语：").append(if (r.greeting.isNullOrBlank()) "未生成" else "已生成")
            append(" · 简历：").append(if (r.tailoredResumeMd.isNullOrBlank()) "未生成" else "已生成")
        }
        greetingPreview.text = r.greeting?.takeIf { it.isNotBlank() }
            ?: "招呼语会显示在这里，点卡片可全屏查看与微调"

        updateModeUi()
    }

    /**
     * 返回文本视图。
     *
     * @param viewId 视图id 参数
     * @param text 文本
     */
    private fun tv(viewId: Int, text: String) {
        findViewById<TextView>(viewId).text = text
    }

    /** 空字段整行隐藏，不显示「未识别」之类的空标签。 */
    private fun bindMeta(viewId: Int, text: String) {
        findViewById<TextView>(viewId).apply {
            this.text = text
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
    }

    /** JD 原文卡：显示粘贴进来的原始文本 + 来源，没有原文（手填档案）就没有可改的东西。 */
    private fun bindRaw(r: JdRecord) {
        val raw = r.rawText.orEmpty()
        tv(R.id.dvRawSource, when (r.source) {
            JdRecord.SOURCE_SHOT -> "截图识别（AI）"
            JdRecord.SOURCE_MANUAL -> "手动录入"
            else -> "粘贴文本"
        })
        findViewById<TextView>(R.id.dvRawText).apply {
            text = raw.ifBlank { "这份档案是手填的，没有识别原文" }
            setTextColor(getColor(if (raw.isBlank()) R.color.qq_muted else R.color.qq_text))
        }
        findViewById<Button>(R.id.btnEditRaw).isEnabled = raw.isNotBlank()
        findViewById<View>(R.id.dvRawHint).visibility =
            if (raw.isBlank()) View.GONE else View.VISIBLE
    }

    /**
     * 按当前模式更新界面。
     */
    private fun updateModeUi() {
        listOf(
            modeMetroBtn to JobScorer.CommuteMode.METRO,
            modeWalkBtn to JobScorer.CommuteMode.WALK,
            modeManualBtn to JobScorer.CommuteMode.MANUAL,
        ).forEach { (btn, m) ->
            val on = mode == m
            btn.setBackgroundTintList(getColorStateList(if (on) R.color.qq_blue else R.color.qq_blue_soft))
            btn.setTextColor(getColor(if (on) R.color.white else R.color.qq_blue_dark))
        }
        // 手填模式下「公司最近站」没有意义，先收起来，免得点了一头雾水
        findViewById<View>(R.id.btnPickStation).visibility =
            if (mode == JobScorer.CommuteMode.MANUAL) View.GONE else View.VISIBLE
    }

    // ==================== 交互 ====================

    /**
     * 切换查询模式。
     *
     * @param target 目标
     */
    private fun switchMode(target: JobScorer.CommuteMode) {
        // 手填模式要先问分钟数，问完再算，所以不先切 UI
        if (target == JobScorer.CommuteMode.MANUAL) {
            askMinutes()
            return
        }
        if (target == mode) return
        mode = target
        updateModeUi()
        recompute(null)
    }

    /**
     * 手填门到门单程分钟。
     *
     * 这是「所在城市没有地铁」的兜底：不查路网、不要求配住处站、也不要求公司能定位，
     * 填一个时间照样出通勤分。
     */
    private fun askMinutes() {
        val input = EditText(this).apply {
            hint = "单程分钟，如 45"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(record?.manualMinutes?.takeIf { it > 0 }?.let { JdUi.fmt(it) }.orEmpty())
            setPadding(40, 30, 40, 30)
        }
        AlertDialog.Builder(this)
            .setTitle("手填通勤分钟")
            .setMessage("所在城市没有地铁、或不想按路网算时用这个：填从家到公司的单程分钟（含步行与换乘）。")
            .setView(input)
            .setPositiveButton("按这个算") { _, _ ->
                val v = input.text.toString().trim().toDoubleOrNull() ?: 0.0
                if (v <= 0) {
                    JdUi.toast(this, "填一个大于 0 的分钟数")
                    return@setPositiveButton
                }
                mode = JobScorer.CommuteMode.MANUAL
                updateModeUi()
                recompute(null, v)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 重新计算结果。
     *
     * @param manualStation manual站点 参数
     * @param manualMinutes manualminutes 参数
     */
    private fun recompute(manualStation: String?, manualMinutes: Double? = null) {
        val r = record ?: return
        JdUi.toast(this, "重算中…")
        JdUi.bg {
            val updated = runCatching {
                JdPipeline.analyze(this, r, mode, manualStation, manualMinutes)
            }.getOrElse {
                JdUi.toast(this, "重算失败：${it.message}")
                r
            }
            JdStores.records(this).upsert(updated)
            JdUi.ui(this) {
                record = updated
                bind(updated)
                JdUi.toast(this, "已更新：${JdUi.fmt(updated.scoreTotal)} 分 · ${updated.tier}")
            }
        }
    }

    // ==================== 改识别结果 ====================

    /**
     * 编辑识别原文：跳到文本页，保存时按新文本重新识别 + 重算。
     *
     * 走独立页面而不是弹窗，是因为 JD 原文动辄上千字、还会折行，弹窗里改很难受。
     */
    private fun editRaw() {
        val r = record ?: return
        if (r.rawText.isBlank()) {
            JdUi.toast(this, "这份档案是手填的，没有识别原文可改")
            return
        }
        startActivity(
            Intent(this, JdTextActivity::class.java)
                .putExtra(JdTextActivity.EXTRA_ID, r.id)
                .putExtra(JdTextActivity.EXTRA_KIND, JdTextActivity.KIND_RAW)
        )
    }

    /**
     * 直接改字段：原文懒得动、或者压根没识别出这一项（如「位置未识别」）时用。
     *
     * 只覆盖这份档案的 [JdRecord.fields]，不动 rawText —— 所以不影响发给 AI 的 JD 正文；
     * 改完立刻重算，通勤、四项分、结论一起更新。
     */
    private fun editFields() {
        val r = record ?: return
        val f = r.fields
        val view = layoutInflater.inflate(R.layout.dialog_jd_fields, null)
        /**
         * 补全。
         *
         * @param id 标识符
         * @param value 值
         */
        fun fill(id: Int, value: String?) {
            view.findViewById<EditText>(id).setText(value.orEmpty())
        }
        fill(R.id.edFieldTitle, f.title)
        fill(R.id.edFieldCompany, f.company)
        fill(R.id.edFieldSalary, f.salary)
        fill(R.id.edFieldCity, f.city)
        fill(R.id.edFieldDistrict, f.district)
        fill(R.id.edFieldExp, f.experience)
        fill(R.id.edFieldEdu, f.education)
        fill(R.id.edFieldSkills, f.skills.joinToString(","))

        AlertDialog.Builder(this)
            .setTitle("直接改字段")
            .setView(view)
            .setPositiveButton("保存并重算") { _, _ ->
                /**
                 * 返回展示用的文本。
                 *
                 * @param id 标识符
                 */
                fun text(id: Int) = view.findViewById<EditText>(id).text.toString().trim()
                val title = text(R.id.edFieldTitle)
                if (title.isBlank()) {
                    JdUi.toast(this, "职位名不能为空（评分的档位是按职位名算的）")
                    return@setPositiveButton
                }
                val salary = text(R.id.edFieldSalary).ifBlank { null }
                // 薪资数值跟着文本走，别让 salaryMinK 停在旧值上（解析与评分同一套口径）
                val range = salary?.let { JobScorer().parseSalary(it) }
                val updatedFields = f.copy(
                    title = title,
                    company = text(R.id.edFieldCompany).ifBlank { null },
                    salary = salary,
                    salaryMinK = range?.first?.toInt(),
                    salaryMaxK = range?.second?.toInt(),
                    salaryMonths = SALARY_MONTHS.find(salary.orEmpty())?.groupValues
                        ?.getOrNull(1)?.toIntOrNull(),
                    city = text(R.id.edFieldCity).ifBlank { null },
                    district = text(R.id.edFieldDistrict).ifBlank { null },
                    experience = text(R.id.edFieldExp).ifBlank { null },
                    education = text(R.id.edFieldEdu).ifBlank { null },
                    skills = text(R.id.edFieldSkills).split(',', '，')
                        .map { it.trim() }.filter { it.isNotEmpty() },
                )
                record = r.copy(fields = updatedFields, updatedAt = System.currentTimeMillis())
                recompute(null)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 提示选择站点。
     */
    private fun askStation() {
        val input = EditText(this).apply {
            hint = "公司最近的地铁站名"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(record?.manualStation.orEmpty())
            setPadding(40, 30, 40, 30)
        }
        AlertDialog.Builder(this)
            .setTitle("手填公司最近站")
            .setMessage("POI 定位不准或没有高德 Key 时，直接指定一个站更靠谱；清空则恢复自动定位。")
            .setView(input)
            .setPositiveButton("重算") { _, _ ->
                recompute(input.text.toString().trim())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 选择站点状态。
     */
    private fun pickStatus() {
        val r = record ?: return
        val items = JdRecord.ALL_STATUS.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("投递状态")
            .setItems(items) { _, which ->
                val updated = r.copy(status = items[which])
                record = updated
                statusBtn.text = updated.status
                JdUi.bg { JdStores.records(this).updateStatus(r.id, updated.status) }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * generate问候语。
     */
    private fun generateGreeting() {
        val r = record ?: return
        aiStatus.text = "正在生成招呼语…"
        JdUi.bg {
            runCatching { JdPipeline.greeting(this, r) }
                .onSuccess { result ->
                    val updated = JdStores.records(this).upsert(r.copy(greeting = result.text))
                    JdUi.ui(this) {
                        record = updated
                        bind(updated)
                        JdUi.toast(this, if (result.source == "ai") "招呼语已生成" else "AI 不可用，已用模板生成")
                        openText(JdTextActivity.KIND_GREETING)
                    }
                }
                .onFailure { e ->
                    Log.e(TAG, "生成招呼语失败", e)
                    JdUi.ui(this) {
                        aiStatus.text = "生成失败：${e.message}"
                        JdUi.toast(this, "生成失败：${e.message}")
                    }
                }
        }
    }

    /**
     * generateresume。
     */
    private fun generateResume() {
        val r = record ?: return
        aiStatus.text = "正在定制简历（约 20~60 秒）…"
        JdUi.bg {
            runCatching { JdPipeline.tailoredResume(this, r) }
                .onSuccess { md ->
                    val updated = JdStores.records(this).upsert(r.copy(tailoredResumeMd = md))
                    JdUi.ui(this) {
                        record = updated
                        bind(updated)
                        JdUi.toast(this, "定制简历已生成")
                        openText(JdTextActivity.KIND_RESUME)
                    }
                }
                .onFailure { e ->
                    Log.e(TAG, "定制简历失败", e)
                    JdUi.ui(this) {
                        aiStatus.text = "定制失败：${e.message}"
                        JdUi.toast(this, "定制失败：${e.message}")
                    }
                }
        }
    }

    /**
     * 打开文本。
     *
     * @param kind kind 参数
     */
    private fun openText(kind: String) {
        val r = record ?: return
        val content = when (kind) {
            JdTextActivity.KIND_GREETING -> r.greeting.orEmpty()
            else -> r.tailoredResumeMd.orEmpty()
        }
        if (content.isBlank()) {
            JdUi.toast(this, "还没有内容，先点生成")
            return
        }
        startActivity(
            Intent(this, JdTextActivity::class.java)
                .putExtra(JdTextActivity.EXTRA_ID, r.id)
                .putExtra(JdTextActivity.EXTRA_KIND, kind)
        )
    }

    /**
     * 确认删除。
     */
    private fun confirmDelete() {
        val r = record ?: return
        AlertDialog.Builder(this)
            .setTitle("删除档案")
            .setMessage("删除后这份 JD 的评分、招呼语、定制简历都会一起删掉，无法撤销。")
            .setPositiveButton("删除") { _, _ ->
                JdUi.bg {
                    JdStores.records(this).delete(r.id)
                    JdUi.ui(this) { finish() }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    companion object {
        const val EXTRA_ID = "jd_id"

        /** 从「薪资」文本里抠出「·13薪」的月数。 */
        private val SALARY_MONTHS = Regex("""(\d{1,2})\s*薪""")

        /** AI 失败时连堆栈一起打出来，否则用户只看到半行 message，没法定位。 */
        private const val TAG = "JdDetail"
    }
}
