package com.rabbitc.subway.activity

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.activity.MetroV2ViewModel.Measurement
import com.rabbitc.subway.utils.CheckInManager

/**
 * 设计稿 17「覆盖与打卡预览」：独立全屏页。
 * 此前是 MetroTools.showCoverage() 里的 AlertDialog，现改为 Activity，
 * 页面结构全部由 activity_coverage.xml 定义，这里只做数据绑定。
 */
class CoverageActivity : AppCompatActivity() {

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_coverage)

        findViewById<TextView>(R.id.editorTitle).text = "覆盖与打卡预览"
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }

        try {
            val model = MetroV2ViewModel()
            MetroTools.loadActiveMap(this, model)
            val coverage = model.coverage()
            val checked = CheckInManager(this).loadRecords()
                .filter { it.city == model.mapCity() }
                .map { it.station }
                .toSet()

            findViewById<TextView>(R.id.coverageMeasured).text =
                "${coverage.edges.count { it.samples > 0 }} / ${coverage.edges.size}"
            findViewById<TextView>(R.id.coverageRepeated).text =
                "${coverage.edges.count { it.samples > 1 }}"

            val mapHost = findViewById<FrameLayout>(R.id.coverageMapContainer)
            mapHost.addView(
                CoverageMapView(this, coverage, checked),
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            val progress = findViewById<LinearLayout>(R.id.coverageProgressContainer)
            val inflater = LayoutInflater.from(this)
            val measured = model.changes().associate { it.target to it.samples.size }
            for ((line, targets) in model.targets(Measurement.RUN).groupBy { it.displayGroup }) {
                val covered = targets.count { it in measured }
                val again = targets.count { (measured[it] ?: 0) > 1 }
                val item = inflater.inflate(R.layout.item_coverage_progress, progress, false)
                item.findViewById<TextView>(R.id.coverageLineName).text = line
                item.findViewById<TextView>(R.id.coverageLineProgress).text =
                    "已测 $covered / ${targets.size} · 复测 $again"
                progress.addView(item)
            }
        } catch (error: Exception) {
            AlertDialog.Builder(this)
                .setTitle("无法处理地图")
                .setMessage(error.message)
                .setPositiveButton("关闭") { _, _ -> finish() }
                .show()
        }
    }
}
