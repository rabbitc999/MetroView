package com.rabbitc.subway.activity

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import com.rabbitc.subway.R
import com.rabbitc.subway.adapter.FuzzyStationAdapter
import com.rabbitc.subway.data.DataCache
import com.rabbitc.subway.update.UpdateChecker
import com.rabbitc.subway.utils.AmapGeo
import com.rabbitc.subway.utils.ConfigStore
import com.rabbitc.subway.utils.CoordinateUtils
import com.rabbitc.subway.utils.AntiAddictionMode
import com.rabbitc.subway.utils.FutureMode
import com.rabbitc.subway.utils.VirtualTransferMode
import com.rabbitc.subway.utils.LocationHelper
import com.rabbitc.subway.utils.StationUtils

/** 设置页：高德 API Key、住处位置（详细地址/最近站/步行参数）+ 未来模式开关。 */
class SettingActivity : AppCompatActivity() {
    private lateinit var keyInput: EditText
    private lateinit var statusView: TextView
    private lateinit var futureSwitch: SwitchCompat
    private lateinit var futureStatus: TextView
    private lateinit var virtualSwitch: SwitchCompat
    private lateinit var virtualStatus: TextView
    private lateinit var antiSwitch: SwitchCompat
    private lateinit var antiStatus: TextView

    private lateinit var homeAddressInput: EditText
    private lateinit var homeStationInput: AutoCompleteTextView
    private lateinit var homeDistanceInput: EditText
    private lateinit var walkSpeedInput: EditText
    private lateinit var walkInflateInput: EditText
    private lateinit var homeStatus: TextView

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "设置"
        setContentView(R.layout.activity_setting)
        findViewById<TextView>(R.id.editorTitle).text = "设置"

        FutureMode.init(this)
        VirtualTransferMode.init(this)
        AntiAddictionMode.init(this)

        keyInput = findViewById(R.id.amapKeyInput)
        statusView = findViewById(R.id.amapKeyStatus)
        futureSwitch = findViewById(R.id.amapFutureModeSwitch)
        futureStatus = findViewById(R.id.amapFutureModeStatus)
        virtualSwitch = findViewById(R.id.virtualTransferSwitch)
        virtualStatus = findViewById(R.id.virtualTransferStatus)
        antiSwitch = findViewById(R.id.antiAddictionSwitch)
        antiStatus = findViewById(R.id.antiAddictionStatus)
        setupConfigCard()

        keyInput.setText(currentKey())
        keyInput.setSelection(keyInput.text?.length ?: 0)

        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.amapKeySaveBtn).setOnClickListener { saveKey() }
        findViewById<View>(R.id.amapKeyClearBtn).setOnClickListener { clearKey() }
        // 求职助手自己那套配置（Key/口径/个人信息）在独立页面维护
        findViewById<View>(R.id.settingJdBtn).setOnClickListener {
            startActivity(android.content.Intent(this, JdSettingsActivity::class.java))
        }

        setupFutureMode()
        setupVirtualTransfer()
        setupAntiAddiction()
        setupHomeSettings()
        setupUpdateCheck()
        refreshStatus()
    }

    // ==================== 更新检查 ====================

    /**
     * 配置更新检查。
     */
    private fun setupUpdateCheck() {
        val switch = findViewById<SwitchCompat>(R.id.settingUpdateSwitch)
        val status = findViewById<TextView>(R.id.settingUpdateStatus)
        switch.isChecked = UpdateChecker.isEnabled(this)
        /**
         * 刷新页面展示。
         */
        fun render() {
            status.text = if (switch.isChecked) {
                "开启 · 启动时一天最多查一次，只读版本号"
            } else {
                "已关闭 · 不会发起任何网络请求"
            }
        }
        render()
        switch.setOnCheckedChangeListener { _, checked ->
            UpdateChecker.setEnabled(this, checked)
            render()
        }
    }

    // ==================== 住处设置 ====================

    /**
     * 配置住处设置。
     */
    private fun setupHomeSettings() {
        homeAddressInput = findViewById(R.id.settingHomeAddress)
        homeStationInput = findViewById(R.id.settingHomeStation)
        homeDistanceInput = findViewById(R.id.settingHomeDistance)
        walkSpeedInput = findViewById(R.id.settingWalkSpeed)
        walkInflateInput = findViewById(R.id.settingWalkInflate)
        homeStatus = findViewById(R.id.settingHomeStatus)

        homeStationInput.setAdapter(FuzzyStationAdapter(this, StationUtils.getActiveStationList()))
        homeStationInput.threshold = 1

        homeAddressInput.setText(homePrefs().getString("home_address", ""))
        homeStationInput.setText(homePrefs().getString("home_station", ""), false)
        homeDistanceInput.setText(homePrefs().getString("home_distance", ""))
        walkSpeedInput.setText(homePrefs().getString("walk_speed", ""))
        walkInflateInput.setText(homePrefs().getString("walk_inflate", ""))
        refreshHomeStatus()

        findViewById<View>(R.id.settingHomeGpsBtn).setOnClickListener { requestHomeGps() }
        findViewById<View>(R.id.settingHomeAddressBtn).setOnClickListener { resolveHomeByAddress() }
    }

    /**
     * 请求住处定位。
     */
    private fun requestHomeGps() {
        if (!LocationHelper.hasLocationPermission(this)) {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION),
                REQUEST_HOME_LOCATION)
            return
        }
        homeStatus.text = "正在获取 GPS..."
        LocationHelper.getCurrentLocation(this, LocationHelper.LOCATION_TIMEOUT_MS,
            object : LocationHelper.OnLocationResult {
                /**
                 * 定位成功回调：经纬度为 WGS-84 坐标。
                 *
                 * @param longitude 经度（WGS-84）
                 * @param latitude 纬度（WGS-84）
                 */
                override fun onLocation(longitude: Double, latitude: Double) {
                    // 统一 GCJ-02：和地址解析 / 站点坐标同口径
                    val gcj = CoordinateUtils.toGcj02IfInChina(longitude, latitude)
                    val nearest = LocationHelper.findNearestStationGcj(gcj[0], gcj[1])
                    val key = currentKey()
                    val address = if (key.isNotEmpty()) AmapGeo.regeo(gcj[0], gcj[1], key) else null
                    runOnUiThread {
                        if (nearest == null) {
                            homeStatus.text = "GPS 已获取，但未找到附近站点"
                            return@runOnUiThread
                        }
                        val inflate = AmapGeo.walkInflate(homePrefs())
                        val walk = AmapGeo.inflateWalkMeters(nearest.distanceMeters.toDouble(), inflate)
                        homeStationInput.setText(nearest.name, false)
                        homeDistanceInput.setText(walk.toString())
                        if (!address.isNullOrEmpty() && homeAddressInput.text.isNullOrBlank()) {
                            homeAddressInput.setText(address)
                        }
                        homeStatus.text = "GPS 已保存：最近站 ${nearest.name}（步行约 $walk 米）"
                        saveHome()
                    }
                }

                /**
                 * 错误回调：记录原因并向用户提示。
                 *
                 * @param reason 原因
                 */
                override fun onError(reason: String) {
                    runOnUiThread { homeStatus.text = "定位失败：$reason" }
                }
            })
    }

    /** 用高德把详细地址解析成最近地铁站 + 估测步行距离（无 Key 时降级为手填）。 */
    private fun resolveHomeByAddress() {
        val address = homeAddressInput.text.toString().trim()
        if (TextUtils.isEmpty(address)) {
            Toast.makeText(this, "请先填写家的详细地址", Toast.LENGTH_SHORT).show()
            return
        }
        val key = currentKey()
        if (key.isEmpty()) {
            homeStatus.text = "未设置高德 Key：请直接填写最近的地铁站和步行距离"
            Toast.makeText(this, "未设置高德 API Key，请直接填写最近的地铁站和步行距离",
                Toast.LENGTH_LONG).show()
            return
        }
        homeStatus.text = "正在解析家的地址..."
        Thread {
            val coord = AmapGeo.resolveAddress(address, DataCache.getInstance().keyCity, key)
            if (coord == null) {
                runOnUiThread { homeStatus.text = "家的地址解析失败（检查地址或 Key）" }
                return@Thread
            }
            val nearest = LocationHelper.findNearestStationGcj(coord[0], coord[1])
            runOnUiThread {
                if (nearest == null) {
                    homeStatus.text = "地址已解析，但附近没有地铁站"
                    return@runOnUiThread
                }
                val inflate = AmapGeo.walkInflate(homePrefs())
                val speed = AmapGeo.walkSpeed(homePrefs())
                val walk = AmapGeo.inflateWalkMeters(nearest.distanceMeters.toDouble(), inflate)
                homeStationInput.setText(nearest.name, false)
                homeDistanceInput.setText(walk.toString())
                homeStatus.text = "地址定位成功：最近站 ${nearest.name}（步行约 $walk 米 / " +
                    "${AmapGeo.walkMinutes(walk.toDouble(), speed)} 分钟，估测）"
                saveHome()
            }
        }.start()
    }

    /**
     * 保存住处。
     */
    private fun saveHome() {
        homePrefs().edit()
            .putString("home_address", homeAddressInput.text.toString().trim())
            .putString("home_station", homeStationInput.text.toString().trim())
            .putString("home_distance", homeDistanceInput.text.toString().trim())
            .putString("walk_speed", walkSpeedInput.text.toString().trim())
            .putString("walk_inflate", walkInflateInput.text.toString().trim())
            .apply()
        refreshHomeStatus()
    }

    /**
     * 刷新住处状态。
     */
    private fun refreshHomeStatus() {
        val station = homePrefs().getString("home_station", "").orEmpty()
        homeStatus.text = if (station.isBlank()) {
            "未设置（通勤距离页会用到）"
        } else {
            "已保存：$station"
        }
    }

    /**
     * 返回住处配置的 SharedPreferences。
     */
    private fun homePrefs() = getSharedPreferences("commute_settings", MODE_PRIVATE)

    /**
     * 权限申请结果回调：授权后继续对应操作，拒绝时给出提示。
     */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_HOME_LOCATION &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            requestHomeGps()
        }
    }

    // ==================== Key / 未来模式 ====================

    /**
     * 配置未来模式。
     */
    private fun setupFutureMode() {
        futureSwitch.isChecked = FutureMode.isEnabled()
        refreshFutureStatus()
        futureSwitch.setOnCheckedChangeListener { _, checked ->
            FutureMode.setEnabled(this, checked)
            refreshFutureStatus()
            Toast.makeText(
                this,
                if (checked) "未来模式已开启，返回查询页重新规划即可生效" else "未来模式已关闭",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * 配置配置card。
     */
    private fun setupConfigCard() {
        val pathView = findViewById<TextView>(R.id.configFilePath)
        val file = ConfigStore.file(this)
        pathView.text = "保存位置：" + file.absolutePath
        findViewById<View>(R.id.configSaveBtn).setOnClickListener {
            ConfigStore.saveAll(this)
            Toast.makeText(this, "配置已保存到 " + file.absolutePath, Toast.LENGTH_LONG).show()
            pathView.text = "保存位置：" + file.absolutePath
        }
    }

    /**
     * 配置antiaddiction。
     */
    private fun setupAntiAddiction() {
        antiSwitch.isChecked = AntiAddictionMode.isEnabled()
        refreshAntiStatus()
        antiSwitch.setOnCheckedChangeListener { _, checked ->
            AntiAddictionMode.setEnabled(this, checked)
            refreshAntiStatus()
            Toast.makeText(
                this,
                if (checked) "防沉迷已开启，随机/最长路线最长 4 小时" else "防沉迷已关闭，路线时长不再限制",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * 刷新anti状态。
     */
    private fun refreshAntiStatus() {
        antiStatus.text = if (AntiAddictionMode.isEnabled()) {
            "已开启 · 随机 / 最长路线最长 4 小时"
        } else {
            "已关闭 · 不再限制路线时长"
        }
    }

    /**
     * 配置虚拟换乘。
     */
    private fun setupVirtualTransfer() {
        virtualSwitch.isChecked = VirtualTransferMode.isEnabled()
        refreshVirtualTransferStatus()
        virtualSwitch.setOnCheckedChangeListener { _, checked ->
            VirtualTransferMode.setEnabled(this, checked)
            refreshVirtualTransferStatus()
            Toast.makeText(
                this,
                if (checked) "虚拟换乘已开启，返回查询页重新规划即可生效" else "虚拟换乘已关闭，规划将不再使用站外步行换乘",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * 刷新虚拟换乘状态。
     */
    private fun refreshVirtualTransferStatus() {
        virtualStatus.text = if (VirtualTransferMode.isEnabled()) {
            "已开启 · 规划时允许异名站之间的站外步行换乘"
        } else {
            "已关闭 · 规划不使用虚拟换乘"
        }
    }

    /**
     * 刷新未来状态。
     */
    private fun refreshFutureStatus() {
        futureStatus.text = if (FutureMode.isEnabled()) {
            "已开启 · 规划时包含未开通线路与远期站点"
        } else {
            "已关闭 · 仅规划已开通线路"
        }
    }

    /**
     * preferences。
     */
    private fun preferences() = getSharedPreferences("amap_settings", MODE_PRIVATE)

    /**
     * 当前键。
     */
    private fun currentKey(): String = preferences().getString("amap_api_key", "").orEmpty()

    /**
     * 保存键。
     */
    private fun saveKey() {
        val key = keyInput.text.toString().trim()
        preferences().edit().putString("amap_api_key", key).apply()
        keyInput.setText(key)
        keyInput.setSelection(key.length)
        refreshStatus()
        Toast.makeText(this, if (key.isEmpty()) "已清空 API Key" else "API Key 已保存", Toast.LENGTH_SHORT).show()
    }

    /**
     * 清空键。
     */
    private fun clearKey() {
        preferences().edit().remove("amap_api_key").apply()
        keyInput.setText("")
        refreshStatus()
        Toast.makeText(this, "已清空 API Key", Toast.LENGTH_SHORT).show()
    }

    /**
     * 刷新状态。
     */
    private fun refreshStatus() {
        val key = currentKey()
        statusView.text = if (key.isBlank()) {
            "未设置"
        } else {
            "已保存（${maskKey(key)}）"
        }
    }

    /**
     * mask键。
     *
     * @param key 键
     */
    private fun maskKey(key: String): String {
        return if (key.length <= 10) "${key.length} 位" else "${key.take(6)}***${key.takeLast(4)}"
    }

    companion object {
        private const val REQUEST_HOME_LOCATION = 6002
    }
}
