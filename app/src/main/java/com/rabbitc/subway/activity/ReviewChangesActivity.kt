package com.rabbitc.subway.activity

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import com.rabbitc.subway.R
import java.util.Locale

/** 审核地图修订：独立页面勾选要启用的实测变更，并可指定采用值，界面由 XML 定义。 */
class ReviewChangesActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ROWS = "rows"
        const val EXTRA_RESULTS = "results"
        /** 每页展示的变更条数（见 AGENTS.md 分页规范） */
        const val PAGE_SIZE = 20
    }

    private val gson = Gson()
    private var rows: MutableList<ReviewRow> = mutableListOf()
    private val inputs = mutableMapOf<Int, EditText>()
    private lateinit var searchInput: EditText
    private lateinit var listContainer: LinearLayout
    private var currentPage = 0

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "审核地图修订"
        val json = intent.getStringExtra(EXTRA_ROWS).orEmpty()
        rows = runCatching {
            gson.fromJson(json, Array<ReviewRow>::class.java).toMutableList()
        }.getOrDefault(mutableListOf())

        setContentView(R.layout.activity_review_changes)
        findViewById<TextView>(R.id.editorTitle).text = title
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }

        searchInput = findViewById(R.id.reviewSearchInput)
        listContainer = findViewById(R.id.reviewListContainer)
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
        findViewById<View>(R.id.reviewApplyBtn).setOnClickListener { save() }
        findViewById<View>(R.id.reviewCancelBtn).setOnClickListener { finish() }
        render()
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
                text = "没有匹配的变更项"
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
            val card = inflater.inflate(R.layout.item_review_change, listContainer, false)
            val check = card.findViewById<CheckBox>(R.id.reviewRowCheck).apply {
                isChecked = row.selected
                contentDescription = "启用 ${row.title}"
                setOnCheckedChangeListener { _, checked -> row.selected = checked }
            }
            card.findViewById<TextView>(R.id.reviewRowTitle).text = row.title
            card.findViewById<TextView>(R.id.reviewRowDetail).text = row.detail

            val values = listOf(row.value) + row.samples
            val labels = listOf("中位数") + row.samples.mapIndexed { i, _ -> "样本 ${i + 1}" }
            val spinner = card.findViewById<Spinner>(R.id.reviewRowSpinner)
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            val input = card.findViewById<EditText>(R.id.reviewRowValueInput).apply {
                setText(String.format(Locale.ROOT, "%.3f", row.value))
                contentDescription = "采用值 ${row.title}"
            }
            inputs[row.index] = input
            spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                /**
                 * 响应nothing选中。
                 *
                 * @param parent 父容器
                 */
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                /**
                 * 列表项选中回调。
                 *
                 * @param parent 父容器
                 * @param view 视图
                 * @param position 列表位置
                 * @param id 标识符
                 */
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    values.getOrNull(position)?.let {
                        input.setText(String.format(Locale.ROOT, "%.3f", it))
                    }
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
            val value = input.text.toString().toDoubleOrNull() ?: continue
            rows.find { it.index == index }?.value = value
        }
    }

    /**
     * 把数据持久化到本地存储。
     */
    private fun save() {
        collectVisible()
        val selected = rows.filter { it.selected }
        if (selected.isEmpty()) {
            Toast.makeText(this, "请至少选择一项变更", Toast.LENGTH_SHORT).show()
            return
        }
        val invalid = selected.firstOrNull { !it.value.isFinite() || it.value <= 0 }
        if (invalid != null) {
            Toast.makeText(this, "采用值必须大于零", Toast.LENGTH_SHORT).show()
            return
        }
        val results = selected.map { ReviewResult(it.index, it.value) }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULTS, gson.toJson(results)))
        finish()
    }
}
