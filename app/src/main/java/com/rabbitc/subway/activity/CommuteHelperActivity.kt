package com.rabbitc.subway.activity

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.utils.AmapGeo

/**
 * 通勤助手：住处一行摘要 + 通勤工具入口（版式参照「通勤距离」页）。
 *
 * 详细地址/经纬度在设置页维护，这里只展示通勤真正用到的两项（最近站 + 步行距离），
 * 避免整页信息重复。
 */
class CommuteHelperActivity : AppCompatActivity() {

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_commute_helper)

        findViewById<View>(R.id.commuteHelperBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.commuteHelperSettingBtn).setOnClickListener {
            startActivity(Intent(this, SettingActivity::class.java))
        }
        findViewById<View>(R.id.btnEditHome).setOnClickListener {
            startActivity(Intent(this, SettingActivity::class.java))
        }
        findViewById<View>(R.id.btnSingleCommute).setOnClickListener {
            startActivity(Intent(this, CommuteDistanceActivity::class.java))
        }
        findViewById<View>(R.id.btnBatchCommute).setOnClickListener {
            startActivity(Intent(this, CommuteActivity::class.java))
        }
        findViewById<View>(R.id.btnCommuteHistory).setOnClickListener {
            startActivity(Intent(this, TripHistoryActivity::class.java))
        }
    }

    /**
     * 生命周期回调：界面回到前台时恢复状态或刷新数据。
     */
    override fun onResume() {
        super.onResume()
        bindHome()
    }

    /**
     * 绑定住处相关视图。
     */
    private fun bindHome() {
        val p = getSharedPreferences("commute_settings", MODE_PRIVATE)
        val station = p.getString("home_station", "").orEmpty().trim()
        val meters = p.getString("home_distance", "").orEmpty().trim()
        val speed = AmapGeo.walkSpeed(p).toInt()

        findViewById<TextView>(R.id.tvHomeStation).text =
            if (station.isEmpty()) "未设置（点「修改住处位置」）" else station
        findViewById<TextView>(R.id.tvHomeWalk).text = when {
            station.isEmpty() -> "—"
            meters.isBlank() || meters == "0" -> "0 米"
            else -> "$meters 米 · 约 ${(meters.toDoubleOrNull() ?: 0.0).div(speed).toInt()} 分钟"
        }
    }
}
