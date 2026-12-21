package com.rabbitc.subway.activity

import android.Manifest
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import com.rabbitc.subway.data.DataCache
import com.rabbitc.subway.data.DataLoader
import com.rabbitc.subway.utils.LocationHelper

/**
 * 地铁tools。
 */
class MetroTools @JvmOverloads constructor(
    private val activity: AppCompatActivity,
    private val editorModel: MetroV2ViewModel? = null,
    private val selectStation: ((String) -> Unit)? = null,
) {
    private var pendingRadius: Double? = null
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val radius = pendingRadius
        pendingRadius = null
        if (radius != null && LocationHelper.hasLocationPermission(activity)) {
            handleErrors { findStations(currentModel(), radius) }
        } else if (radius != null) {
            Toast.makeText(activity, "站点探测需要定位权限", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 当前model。
     */
    private fun currentModel() = editorModel ?: MetroV2ViewModel().also { loadActiveMap(activity, it) }

    /**
     * 打开站点。
     *
     * @param model model 参数
     * @param station 站点名
     */
    private fun openStation(model: MetroV2ViewModel, station: String) {
        if (selectStation != null) {
            selectStation.invoke(station)
            return
        }
        AlertDialog.Builder(activity).setTitle(station)
            .setPositiveButton("站点打卡") { _, _ ->
                activity.startActivity(Intent(activity, CheckInFormActivity::class.java)
                    .putExtra(CheckInFormActivity.EXTRA_STATION_NAME, station)
                    .putExtra(CheckInFormActivity.EXTRA_CITY, model.mapCity()))
            }.setNegativeButton("关闭", null).show()
    }

    /**
     * chooseradius。
     */
    fun chooseRadius() = handleErrors {
        val model = currentModel()
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "搜索半径（米）"
            setText("1000")
            selectAll()
        }
        val dialog = AlertDialog.Builder(activity).setTitle("站点探测器 · 搜索半径（米）")
            .setView(input).setPositiveButton("开始探测", null)
            .setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val radius = input.text.toString().toDoubleOrNull()
                if (radius == null || radius !in 1.0..50000.0) {
                    input.error = "请输入 1–50000 米"
                } else {
                    dialog.dismiss()
                    if (LocationHelper.hasLocationPermission(activity)) findStations(model, radius)
                    else {
                        pendingRadius = radius
                        permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * 获取站点。
     *
     * @param model model 参数
     * @param radius 半径
     */
    private fun findStations(model: MetroV2ViewModel, radius: Double) {
        val map = DataLoader.getActiveMapName(activity)
        Toast.makeText(activity, "正在获取当前位置…", Toast.LENGTH_SHORT).show()
        LocationHelper.getCurrentLocation(activity, LocationHelper.LOCATION_TIMEOUT_MS,
            object : LocationHelper.OnLocationResult {
                /**
                 * 定位成功回调：经纬度为 WGS-84 坐标。
                 *
                 * @param longitude 经度（WGS-84）
                 * @param latitude 纬度（WGS-84）
                 */
                override fun onLocation(longitude: Double, latitude: Double) = activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || DataLoader.getActiveMapName(activity) != map) return@runOnUiThread
                    handleErrors {
                        val stations = model.nearby(longitude, latitude, radius)
                        val dialog = AlertDialog.Builder(activity)
                            .setTitle("${radius.toInt()} 米内 · ${stations.size} 个站点")
                            .setPositiveButton("关闭", null)
                        if (stations.isEmpty()) dialog.setMessage("选定地图在此范围内没有站点。")
                        else dialog.setItems(stations.map { "${it.name} · ${it.distanceText}" }.toTypedArray()) { _, index ->
                            handleErrors { openStation(model, stations[index].name) }
                        }
                        dialog.show()
                    }
                }

                /**
                 * 错误回调：记录原因并向用户提示。
                 *
                 * @param reason 原因
                 */
                override fun onError(reason: String) = activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed)
                        Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                }
            })
    }

    /** 设计稿 17：覆盖与打卡预览已改为独立全屏 Activity，布局与数据绑定见 CoverageActivity。 */
    fun showCoverage() {
        activity.startActivity(Intent(activity, CoverageActivity::class.java))
    }

    /**
     * 汇总并提示错误。
     *
     * @param action action 参数
     */
    private fun handleErrors(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            AlertDialog.Builder(activity).setTitle("无法处理地图")
                .setMessage(error.message).setPositiveButton("关闭", null).show()
        }
    }

    companion object {
        /**
         * 加载激活地图。
         *
         * @param context 上下文
         * @param model model 参数
         */
        internal fun loadActiveMap(context: Context, model: MetroV2ViewModel): String {
            check(DataLoader.loadData(context)) { "当前没有可用的地铁地图" }
            val name = requireNotNull(DataLoader.getActiveMapName(context)) { "无法识别当前地图" }
            val json = requireNotNull(DataCache.getInstance().jsonData) { "无法读取当前地图" }
            model.open(name.substringBeforeLast('.'), json)
            context.getSharedPreferences("metro_measurement", Context.MODE_PRIVATE)
                .getString("session:$name", null)
                ?.let { model.restore(Gson().fromJson(it, MetroV2ViewModel.Session::class.java)) }
            return name
        }
    }
}
