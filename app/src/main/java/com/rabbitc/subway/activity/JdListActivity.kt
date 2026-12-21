package com.rabbitc.subway.activity

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdRecord
import com.rabbitc.subway.jd.JdRecordAdapter
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi

/**
 * 求职助手主页（抽屉入口）：导入 JD + 档案列表 + 通勤助手入口。
 *
 * 与 MetroAndroid 其他页面同一套 QqCard 版式；不依赖 [BaseActivity] 的地图缓存，
 * 因为「看档案 / 改配置」本身不需要路网数据，只有算通勤时才要。
 */
class JdListActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var adapter: JdRecordAdapter
    private lateinit var emptyHint: TextView
    private lateinit var listTitle: TextView
    private lateinit var homeHint: TextView

    private var records: List<JdRecord> = emptyList()

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_list)

        listView = findViewById(R.id.jdListView)
        emptyHint = findViewById(R.id.jdEmptyHint)
        listTitle = findViewById(R.id.jdListTitle)
        homeHint = findViewById(R.id.jdHomeHint)
        adapter = JdRecordAdapter(this)
        listView.adapter = adapter

        findViewById<View>(R.id.jdBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.jdSettingsBtn).setOnClickListener {
            startActivity(Intent(this, JdSettingsActivity::class.java))
        }
        findViewById<View>(R.id.jdPasteRow).setOnClickListener {
            startActivity(Intent(this, JdImportActivity::class.java))
        }
        findViewById<View>(R.id.jdCommuteHelperRow).setOnClickListener {
            startActivity(Intent(this, CommuteHelperActivity::class.java))
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val r = records.getOrNull(position) ?: return@setOnItemClickListener
            startActivity(
                Intent(this, JdDetailActivity::class.java).putExtra(JdDetailActivity.EXTRA_ID, r.id)
            )
        }
        // 长按改投递状态：列表页高频操作，不打断进详情
        listView.setOnItemLongClickListener { _, _, position, _ ->
            val r = records.getOrNull(position) ?: return@setOnItemLongClickListener false
            showStatusDialog(r)
            true
        }
    }

    /**
     * 生命周期回调：界面回到前台时恢复状态或刷新数据。
     */
    override fun onResume() {
        super.onResume()
        reload()
        refreshHomeHint()
    }

    /**
     * reload。
     */
    private fun reload() {
        JdUi.bg {
            val list = JdStores.records(this).all()
            JdUi.ui(this) {
                records = list
                adapter.submit(list)
                emptyHint.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                listTitle.text = if (list.isEmpty()) "投递档案" else "投递档案（${list.size}）"
            }
        }
    }

    /**
     * 刷新住处提示。
     */
    private fun refreshHomeHint() {
        val p = getSharedPreferences("commute_settings", MODE_PRIVATE)
        val station = p.getString("home_station", "").orEmpty().trim()
        val meters = p.getString("home_distance", "").orEmpty().trim()
        homeHint.text = if (station.isEmpty()) {
            "住处未配置：先到「通勤助手 → 住处位置」填最近地铁站，通勤分才有意义"
        } else {
            "住处：$station · 步行 ${meters.ifBlank { "0" }} 米"
        }
    }

    /**
     * 显示状态对话框。
     *
     * @param record 记录 参数
     */
    private fun showStatusDialog(record: JdRecord) {
        val items = JdRecord.ALL_STATUS.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(record.title.ifBlank { "这份 JD" })
            .setItems(items) { _, which ->
                val status = items[which]
                JdUi.bg {
                    JdStores.records(this).updateStatus(record.id, status)
                    reload()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
