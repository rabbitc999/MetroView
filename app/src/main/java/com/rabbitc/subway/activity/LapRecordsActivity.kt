package com.rabbitc.subway.activity

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import com.rabbitc.subway.R
import java.util.Locale

/** 分段记录：独立页面查看、搜索、修改和删除实测分段，界面由 XML 定义。 */
class LapRecordsActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ROWS = "rows"
        const val EXTRA_RESULTS = "results"
        /** 每页展示的记录数（见 AGENTS.md 分页规范） */
        const val PAGE_SIZE = 20
    }

    private val gson = Gson()
    private var rows: MutableList<LapRow> = mutableListOf()
    private val inputs = mutableMapOf<Int, EditText>()
    private lateinit var searchInput: EditText
    private lateinit var listContainer: LinearLayout
    private var currentPage = 0

    /** 是否处于「批量删除」选择模式。 */
    private var selecting = false

    /** 已勾选的分段下标（LapRow.index 是稳定标识，不受过滤/分页影响）。 */
    private val selectedIndices = mutableSetOf<Int>()

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "分段记录"
        val json = intent.getStringExtra(EXTRA_ROWS).orEmpty()
        rows = runCatching {
            gson.fromJson(json, Array<LapRow>::class.java).toMutableList()
        }.getOrDefault(mutableListOf())

        setContentView(R.layout.activity_lap_records)
        findViewById<TextView>(R.id.editorTitle).text = title
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }

        searchInput = findViewById(R.id.lapSearchInput)
        listContainer = findViewById(R.id.lapListContainer)
        searchInput.addTextChangedListener(object : TextWatcher {
            /**
             * TextWatcher 回调：文本变化前触发。
             *
             * @param s s 参数
             * @param start 起点站
             * @param count 统计 参数
             * @param after 之后 参数
             */
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            /**
             * TextWatcher 回调：文本正在变化时触发。
             *
             * @param s s 参数
             * @param start 起点站
             * @param before 之前 参数
             * @param count 统计 参数
             */
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            /**
             * TextWatcher 回调：文本变化完成后触发。
             *
             * @param s s 参数
             */
            override fun afterTextChanged(s: Editable?) = render()
        })
        findViewById<View>(R.id.lapSaveBtn).setOnClickListener { save() }
        findViewById<View>(R.id.lapCancelBtn).setOnClickListener { finish() }

        val batchBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.lapBatchDeleteBtn)
        val batchCancelBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.lapBatchCancelBtn)
        batchBtn.setOnClickListener {
            if (!selecting) {
                setSelecting(true)
            } else {
                confirmBatchDelete()
            }
        }
        batchCancelBtn.setOnClickListener { setSelecting(false) }
        render()
    }

    /** 切换选择模式；退出时清空已勾选项。 */
    private fun setSelecting(on: Boolean) {
        selecting = on
        if (!on) selectedIndices.clear()
        findViewById<View>(R.id.lapBatchCancelBtn).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<com.google.android.material.button.MaterialButton>(R.id.lapBatchDeleteBtn)
            .text = if (on) "删除所选" else "批量删除"
        render()
    }

    /**
     * 弹出批量删除二次确认。
     */
    private fun confirmBatchDelete() {
        if (selectedIndices.isEmpty()) {
            Toast.makeText(this, "先点要删除的分段", Toast.LENGTH_SHORT).show()
            return
        }
        val n = selectedIndices.size
        AlertDialog.Builder(this)
            .setTitle("⚠ 批量删除实测分段")
            .setMessage(
                "确定删除选中的 $n 段实测记录吗？\n\n" +
                    "删除后这些分段的实测数据即失效，无法撤销；点「保存修改」才会真正写回。",
            )
            .setPositiveButton("删除") { _, _ ->
                rows.removeAll { it.index in selectedIndices }
                setSelecting(false)
                Toast.makeText(this, "已删除 $n 段，点「保存修改」生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 刷新页面展示。
     */
    private fun render() {
        collectVisible()
        inputs.clear()
        listContainer.removeAllViews()
        val query = searchInput.text.toString().trim()
        val visible = if (query.isEmpty()) rows
        else rows.filter { it.title.contains(query, ignoreCase = true) }
        if (visible.isEmpty()) {
            val empty = TextView(this).apply {
                text = "没有匹配的记录"
                gravity = android.view.Gravity.CENTER
                setPadding(0, 48, 0, 48)
            }
            listContainer.addView(empty)
            return
        }
        // 分页：每页 PAGE_SIZE 条，底部显示页码条
        val totalPages = (visible.size + PAGE_SIZE - 1) / PAGE_SIZE
        if (currentPage >= totalPages) currentPage = totalPages - 1
        val start = currentPage * PAGE_SIZE
        val pageRows = visible.subList(start, minOf(start + PAGE_SIZE, visible.size))
        val inflater = LayoutInflater.from(this)
        for (row in pageRows) {
            val card = inflater.inflate(R.layout.item_lap_record, listContainer, false)
            card.findViewById<TextView>(R.id.lapRowTitle).text = row.title
            card.findViewById<TextView>(R.id.lapRowMeta).text =
                "累计 ${String.format(Locale.ROOT, "%.3f", row.cumulativeMillis / 1000.0)} 秒 · 样本 ${row.index + 1}"
            val input = card.findViewById<EditText>(R.id.lapRowSecondsInput).apply {
                setText(String.format(Locale.ROOT, "%.3f", row.seconds))
                contentDescription = "修改 ${row.title} 的秒数"
            }
            inputs[row.index] = input

            val cb = card.findViewById<CheckBox>(R.id.lapRowSelect)
            val deleteBtn = card.findViewById<View>(R.id.lapRowDeleteBtn)
            if (selecting) {
                // 选择模式：整行点按＝勾选/取消；单条「删除」先藏起来，避免两种删除方式并存
                val checked = row.index in selectedIndices
                cb.visibility = View.VISIBLE
                cb.isChecked = checked
                card.alpha = if (checked) 1f else 0.75f
                deleteBtn.visibility = View.GONE
                input.isEnabled = false
                card.setOnClickListener {
                    if (row.index in selectedIndices) selectedIndices.remove(row.index)
                    else selectedIndices.add(row.index)
                    render()
                }
            } else {
                cb.visibility = View.GONE
                card.alpha = 1f
                deleteBtn.visibility = View.VISIBLE
                input.isEnabled = true
                card.setOnClickListener(null)
                deleteBtn.setOnClickListener {
                    // 删了就找不回来（实测分段是本页唯一的数据源），点一下就没了太危险，先确认
                    AlertDialog.Builder(this)
                        .setTitle("⚠ 删除实测分段")
                        .setMessage(
                            "确定删除「${row.title}」这一段约 " +
                                "${String.format(Locale.ROOT, "%.3f", row.seconds)} 秒的实测记录吗？\n\n" +
                                "删除后本段实测数据即失效，无法撤销；点「保存修改」才会真正写回。",
                        )
                        .setPositiveButton("删除") { _, _ ->
                            rows.removeAll { it.index == row.index }
                            render()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            listContainer.addView(card)
        }
        appendPageBar(inflater, currentPage, totalPages)
    }

    /** 在列表底部追加分页条（上一页 / 第 X / N 页 · 每页 20 条 / 下一页）。 */
    private fun appendPageBar(inflater: LayoutInflater, page: Int, totalPages: Int) {
        if (totalPages <= 1) return
        val bar = inflater.inflate(R.layout.item_page_bar, listContainer, false)
        bar.findViewById<TextView>(R.id.pageInfo).text =
            "第 ${page + 1} / $totalPages 页 · 每页 $PAGE_SIZE 条"
        bar.findViewById<View>(R.id.pagePrevBtn).setOnClickListener {
            if (currentPage > 0) {
                currentPage--
                render()
            }
        }
        bar.findViewById<View>(R.id.pageNextBtn).setOnClickListener {
            if (currentPage < totalPages - 1) {
                currentPage++
                render()
            }
        }
        listContainer.addView(bar)
    }

    /**
     * 收集当前可见条目。
     */
    private fun collectVisible() {
        for ((index, input) in inputs) {
            val seconds = input.text.toString().toDoubleOrNull() ?: continue
            rows.find { it.index == index }?.seconds = seconds
        }
    }

    /**
     * 把数据持久化到本地存储。
     */
    private fun save() {
        collectVisible()
        val invalid = rows.firstOrNull { !it.seconds.isFinite() || it.seconds <= 0 }
        if (invalid != null) {
            Toast.makeText(this, "秒数必须大于零", Toast.LENGTH_SHORT).show()
            return
        }
        val results = rows.map { LapResult(it.index, it.seconds) }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULTS, gson.toJson(results)))
        finish()
    }
}
