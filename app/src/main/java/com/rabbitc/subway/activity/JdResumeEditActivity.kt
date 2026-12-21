package com.rabbitc.subway.activity

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdImages
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi
import com.rabbitc.subway.jd.ResumeRender
import com.rabbitc.subway.jd.parse.ProfileStore
import com.rabbitc.subway.jd.parse.UserProfile

/**
 * 简历结构编辑：工作经历 / 教育经历 / 项目都可增删改，并能一键渲染成简历主稿。
 *
 * 只改 `profile.json`（事实库），不动主稿；点「生成并替换主稿」才会按配置重排一份 md，
 * 替换前有确认框——避免误删手写的段落。
 */
class JdResumeEditActivity : AppCompatActivity() {

    private lateinit var store: ProfileStore
    private var profile: UserProfile = UserProfile()

    private val work = ArrayList<UserProfile.WorkEntry>()
    private val edu = ArrayList<UserProfile.WorkEntry>()
    private val projects = ArrayList<UserProfile.ProjectFact>()

    private lateinit var workList: LinearLayout
    private lateinit var eduList: LinearLayout
    private lateinit var projList: LinearLayout

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_resume_edit)
        store = JdStores.profile(this)

        workList = findViewById(R.id.workList)
        eduList = findViewById(R.id.eduList)
        projList = findViewById(R.id.projList)

        findViewById<View>(R.id.resumeEditBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.resumeEditSaveBtn).setOnClickListener { save() }
        findViewById<View>(R.id.btnAddWork).setOnClickListener { editWork(-1) }
        findViewById<View>(R.id.btnAddEdu).setOnClickListener { editEdu(-1) }
        findViewById<View>(R.id.btnAddProj).setOnClickListener { editProject(-1) }
        findViewById<View>(R.id.btnGenMain).setOnClickListener { generateMain() }

        load()
    }

    /**
     * 从本地存储读取数据。
     */
    private fun load() {
        JdUi.bg {
            val p = store.loadProfile()
            JdUi.ui(this) {
                profile = p
                work.clear(); work.addAll(p.workExperience)
                edu.clear(); edu.addAll(p.educationEntries)
                projects.clear(); projects.addAll(p.projects)
                renderAll()
            }
        }
    }

    // ==================== 列表渲染 ====================

    /**
     * 渲染all。
     */
    private fun renderAll() {
        renderWork()
        renderEdu()
        renderProjects()
    }

    /**
     * 渲染work。
     */
    private fun renderWork() {
        workList.removeAllViews()
        work.forEachIndexed { i, w ->
            addRow(workList, w.company.ifBlank { "（未填公司）" }, "${w.role} · ${w.period}",
                onEdit = { editWork(i) }, onDelete = { work.removeAt(i); renderWork() })
        }
        if (work.isEmpty()) addEmpty(workList, "还没有工作经历")
    }

    /**
     * 渲染edu。
     */
    private fun renderEdu() {
        eduList.removeAllViews()
        edu.forEachIndexed { i, e ->
            addRow(eduList, e.company.ifBlank { "（未填学校）" }, "${e.role} · ${e.period}",
                onEdit = { editEdu(i) }, onDelete = { edu.removeAt(i); renderEdu() })
        }
        if (edu.isEmpty()) addEmpty(eduList, "还没有教育经历")
    }

    /**
     * 渲染projects。
     */
    private fun renderProjects() {
        projList.removeAllViews()
        projects.forEachIndexed { i, p ->
            addRow(projList, p.name, "${p.points.size} 条要点 · ${p.tags.take(3).joinToString("/")}",
                onEdit = { editProject(i) }, onDelete = { projects.removeAt(i); renderProjects() })
        }
        if (projects.isEmpty()) addEmpty(projList, "还没有项目")
    }

    /**
     * 添加为空。
     *
     * @param parent 父容器
     * @param text 文本
     */
    private fun addEmpty(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(getColor(R.color.qq_muted))
            setPadding(0, dp(12), 0, dp(4))
        })
    }

    /** 一行条目：标题 + 副标题，点击编辑、长按删除。 */
    private fun addRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { onEdit() }
            setOnLongClickListener {
                AlertDialog.Builder(this@JdResumeEditActivity)
                    .setTitle("删除这一条？")
                    .setMessage(title)
                    .setPositiveButton("删除") { _, _ -> onDelete() }
                    .setNegativeButton("取消", null)
                    .show()
                true
            }
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(getColor(R.color.qq_text))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        row.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(getColor(R.color.qq_muted))
            setPadding(0, dp(2), 0, 0)
        })
        parent.addView(row)
    }

    // ==================== 编辑对话框 ====================

    /** 通用多字段弹窗：[fields] 为 (标签, 初值, 是否多行)。 */
    private fun multiInput(
        title: String,
        fields: List<Triple<String, String, Boolean>>,
        onOk: (List<String>) -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val inputs = ArrayList<EditText>()
        fields.forEach { (label, initial, multiline) ->
            box.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(getColor(R.color.qq_muted))
                setPadding(0, dp(8), 0, dp(2))
            })
            val input = EditText(this).apply {
                setText(initial)
                textSize = 13f
                inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else InputType.TYPE_CLASS_TEXT
                gravity = if (multiline) Gravity.TOP or Gravity.START else Gravity.START
                minLines = if (multiline) 3 else 1
                setBackgroundResource(R.drawable.bg_block_text)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            box.addView(input)
            inputs.add(input)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("确定") { _, _ -> onOk(inputs.map { it.text.toString().trim() }) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 编辑work。
     *
     * @param index 索引
     */
    private fun editWork(index: Int) {
        val cur = work.getOrNull(index)
        multiInput(
            if (cur == null) "添加工作经历" else "编辑工作经历",
            listOf(
                Triple("公司", cur?.company.orEmpty(), false),
                Triple("职位 / 方向", cur?.role.orEmpty(), false),
                Triple("起止时间（如 2026年08月 - 2026年11月）", cur?.period.orEmpty(), false),
                Triple("职责与成绩", cur?.summary.orEmpty(), true),
            ),
        ) { v ->
            val entry = UserProfile.WorkEntry(v[0], v[1], v[2], v[3])
            if (index >= 0) work[index] = entry else work.add(entry)
            renderWork()
        }
    }

    /**
     * 编辑edu。
     *
     * @param index 索引
     */
    private fun editEdu(index: Int) {
        val cur = edu.getOrNull(index)
        multiInput(
            if (cur == null) "添加教育经历" else "编辑教育经历",
            listOf(
                Triple("学校", cur?.company.orEmpty(), false),
                Triple("专业 / 学历", cur?.role.orEmpty(), false),
                Triple("起止时间", cur?.period.orEmpty(), false),
                Triple("主修课程与奖项", cur?.summary.orEmpty(), true),
            ),
        ) { v ->
            val entry = UserProfile.WorkEntry(v[0], v[1], v[2], v[3])
            if (index >= 0) edu[index] = entry else edu.add(entry)
            renderEdu()
        }
    }

    /**
     * 编辑project。
     *
     * @param index 索引
     */
    private fun editProject(index: Int) {
        val cur = projects.getOrNull(index)
        multiInput(
            if (cur == null) "添加项目" else "编辑项目",
            listOf(
                Triple("项目名称", cur?.name.orEmpty(), false),
                Triple("一句话概要", cur?.summary.orEmpty(), true),
                Triple("要点（一行一条）", cur?.points?.joinToString("\n").orEmpty(), true),
                Triple("技术标签（逗号分隔）", cur?.tags?.joinToString(",").orEmpty(), false),
                Triple("仓库 / 链接（选填）", cur?.repo.orEmpty(), false),
            ),
        ) { v ->
            val entry = UserProfile.ProjectFact(
                name = v[0],
                summary = v[1],
                points = v[2].lines().map { it.trim() }.filter { it.isNotEmpty() },
                tags = v[3].split(',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() },
                repo = v[4].ifBlank { null },
            )
            if (index >= 0) projects[index] = entry else projects.add(entry)
            renderProjects()
        }
    }

    // ==================== 保存 / 生成主稿 ====================

    /**
     * 把数据持久化到本地存储。
     */
    private fun save() {
        JdUi.bg {
            val updated = profile.copy(
                workExperience = work.toList(),
                educationEntries = edu.toList(),
                projects = projects.toList(),
            )
            store.saveProfile(updated)
            profile = updated
            JdUi.ui(this) { JdUi.toast(this, "已保存") }
        }
    }

    /**
     * generatemain。
     */
    private fun generateMain() {
        JdUi.bg {
            val updated = profile.copy(
                workExperience = work.toList(),
                educationEntries = edu.toList(),
                projects = projects.toList(),
            )
            store.saveProfile(updated)
            profile = updated
            val avatar = JdImages(this).list().firstOrNull {
                it.name.startsWith("avatar", ignoreCase = true) ||
                    it.name.startsWith("photo", ignoreCase = true)
            }?.name
            val md = ResumeRender.fromProfile(updated, avatar)
            JdUi.ui(this) {
                AlertDialog.Builder(this)
                    .setTitle("替换简历主稿？")
                    .setMessage(
                        "会按当前配置重新生成 ${md.lines().size} 行 md 并覆盖主稿" +
                            (if (avatar != null) "，并带上证件照 $avatar" else "") +
                            "。手写过的段落会丢失，建议先备份。"
                    )
                    .setPositiveButton("替换") { _, _ ->
                        JdUi.bg {
                            store.saveResumeMd(md)
                            JdUi.ui(this) {
                                JdUi.toast(this, "主稿已更新")
                                startActivity(
                                    Intent(this, JdTextActivity::class.java)
                                        .putExtra(JdTextActivity.EXTRA_KIND, JdTextActivity.KIND_MAIN_RESUME)
                                )
                            }
                        }
                    }
                    .setNeutralButton("先看预览") { _, _ -> showPreview(md) }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    /** 只读预览：不落盘，关掉就没了。 */
    private fun showPreview(md: String) {
        val tv = TextView(this).apply {
            text = md
            textSize = 11f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("主稿预览（未保存）")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param v v 参数
     */
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
