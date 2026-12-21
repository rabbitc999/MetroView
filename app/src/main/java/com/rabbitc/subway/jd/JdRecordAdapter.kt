package com.rabbitc.subway.jd

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import com.rabbitc.subway.R

/**
 * 档案列表适配器：一行一个 JD，右侧带评分与投递状态。
 *
 * 只读快照，数据变更由 [JdListActivity] 重新 [submit] 触发刷新。
 */
class JdRecordAdapter(private val context: Context) : BaseAdapter() {

    private val rows = ArrayList<JdRecord>()

    /**
     * submit。
     *
     * @param list 列表
     */
    fun submit(list: List<JdRecord>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    /**
     * 返回列表项总数。
     */
    override fun getCount(): Int = rows.size

    /**
     * 获取条目。
     *
     * @param position 列表位置
     */
    override fun getItem(position: Int): JdRecord = rows[position]

    /**
     * 返回列表项的稳定 ID。
     *
     * @param position 列表位置
     */
    override fun getItemId(position: Int): Long = position.toLong()

    /**
     * Adapter 回调：按位置复用/创建列表项视图。
     *
     * @param position 列表位置
     * @param convertView 可复用的旧视图
     * @param parent 父容器
     */
    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view = convertView
            ?: LayoutInflater.from(context).inflate(R.layout.item_jd_record, parent, false)
        val r = rows[position]

        view.findViewById<TextView>(R.id.itemJdTitle).text = r.title.ifBlank { "（未识别到职位名）" }
        // 空字段直接隐藏，不显示「未识别」占位标签
        view.findViewById<TextView>(R.id.itemJdSalary).apply {
            text = r.salary
            visibility = if (r.salary.isBlank()) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.itemJdCompany).apply {
            text = buildString {
                r.company.takeIf { it.isNotBlank() }?.let { append(it) }
                JdUi.stageLabel(r.fields.companyStage).takeIf { it.isNotEmpty() }?.let {
                    if (isNotEmpty()) append(" ")
                    append(it)
                }
                r.fields.companyScale?.takeIf { it.isNotBlank() }?.let {
                    if (isNotEmpty()) append(" · ")
                    append(it)
                }
            }
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.itemJdLocation).apply {
            text = r.location
            visibility = if (r.location.isBlank()) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.itemJdScore).text = if (r.scoreTotal <= 0.0) {
            "未评分"
        } else {
            "${fmt(r.scoreTotal)} 分 · ${r.tier}"
        }
        val status = view.findViewById<TextView>(R.id.itemJdStatus)
        status.text = r.status
        status.visibility = if (r.status.isBlank()) View.GONE else View.VISIBLE
        return view
    }

    /**
     * 格式化文本内容。
     *
     * @param v v 参数
     */
    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format("%.1f", v)
}
