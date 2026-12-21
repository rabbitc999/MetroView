package com.rabbitc.subway.activity

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import com.rabbitc.subway.R
import com.rabbitc.subway.utils.LocationHelper

/** 站点探测器：以独立页面输入半径、定位并列出附近站点，界面由 XML 定义。 */
class StationDetectorActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_STATION = "station"
    }

    private val model by lazy { ViewModelProvider(this)[MetroV2ViewModel::class.java] }
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (LocationHelper.hasLocationPermission(this)) detect() else toast("需要定位权限才能探测站点")
        }

    private lateinit var radiusInput: EditText
    private lateinit var status: TextView
    private lateinit var listContainer: LinearLayout
    private var stations: List<LocationHelper.NearbyStation> = emptyList()

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "站点探测器"
        setContentView(R.layout.activity_station_detector)

        findViewById<TextView>(R.id.editorTitle).text = title
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }

        radiusInput = findViewById(R.id.detectorRadiusInput)
        radiusInput.setSelection(radiusInput.text.length)
        status = findViewById(R.id.detectorStatus)
        listContainer = findViewById(R.id.detectorListContainer)

        findViewById<View>(R.id.detectorStartBtn).setOnClickListener { handleErrors { detect() } }
        handleErrors { MetroTools.loadActiveMap(this, model) }
    }

    /**
     * 检测目标条件是否成立。
     */
    private fun detect() {
        val radius = radiusInput.text.toString().toDoubleOrNull()
        if (radius == null || radius !in 1.0..50000.0) {
            radiusInput.error = "请输入 1–50000 米"
            return
        }
        if (!LocationHelper.hasLocationPermission(this)) {
            permissionLauncher.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION))
            return
        }
        status.text = "正在获取当前位置…"
        LocationHelper.getCurrentLocation(this, LocationHelper.LOCATION_TIMEOUT_MS,
            object : LocationHelper.OnLocationResult {
                /**
                 * 定位成功回调：经纬度为 WGS-84 坐标。
                 *
                 * @param longitude 经度（WGS-84）
                 * @param latitude 纬度（WGS-84）
                 */
                override fun onLocation(longitude: Double, latitude: Double) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        try {
                            stations = model.nearby(longitude, latitude, radius)
                            render()
                        } catch (error: Exception) {
                            status.text = error.message ?: "无法读取站点数据"
                        }
                    }
                }

                /**
                 * 错误回调：记录原因并向用户提示。
                 *
                 * @param reason 原因
                 */
                override fun onError(reason: String) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            status.text = reason
                            toast(reason)
                        }
                    }
                }
            })
    }

    /**
     * 刷新页面展示。
     */
    private fun render() {
        listContainer.removeAllViews()
        if (stations.isEmpty()) {
            status.text = "该范围内没有站点"
            return
        }
        status.text = "共 ${stations.size} 个站点"
        val inflater = LayoutInflater.from(this)
        for (station in stations) {
            val row = inflater.inflate(R.layout.item_station_detector, listContainer, false)
            row.findViewById<TextView>(R.id.stationRowTitle).text = "${station.name} · ${station.distanceText}"
            row.findViewById<View>(R.id.stationSelectBtn).setOnClickListener {
                setResult(RESULT_OK, intent.putExtra(EXTRA_STATION, station.name))
                finish()
            }
            row.findViewById<View>(R.id.stationCheckInBtn).setOnClickListener {
                startActivity(Intent(this@StationDetectorActivity, CheckInFormActivity::class.java)
                    .putExtra(CheckInFormActivity.EXTRA_STATION_NAME, station.name)
                    .putExtra(CheckInFormActivity.EXTRA_CITY, model.mapCity()))
            }
            listContainer.addView(row)
        }
    }

    /**
     * 显示轻量提示。
     *
     * @param message 消息
     */
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    /**
     * 汇总并提示错误。
     *
     * @param action action 参数
     */
    private fun handleErrors(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            toast(error.message ?: "无法处理地图")
        }
    }
}
