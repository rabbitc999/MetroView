package com.rabbitc.subway.activity

import android.content.Intent
import android.os.Bundle
import android.util.AtomicFile
import android.os.SystemClock
import android.view.View
import android.widget.Chronometer
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import com.google.gson.Gson
import com.rabbitc.subway.R
import com.rabbitc.subway.data.DataLoader
import com.rabbitc.subway.activity.MetroV2ViewModel.Measurement
import java.io.File
import java.util.Locale

/**
 * 页面控制器：MetroV2Activity（地铁v2组件）。
 */
class MetroV2Activity : AppCompatActivity() {
    private val model by lazy { ViewModelProvider(this)[MetroV2ViewModel::class.java] }
    private lateinit var tools: MetroTools

    private var currentMap: String? = null
    private val sessionPrefs by lazy { getSharedPreferences("metro_measurement", MODE_PRIVATE) }
    private val gson = Gson()

    private val stationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(StationDetectorActivity.EXTRA_STATION)?.let(::chooseStationTargets)
        }
    }
    private val lapLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) applyLapResults(result.data?.getStringExtra(LapRecordsActivity.EXTRA_RESULTS))
    }
    private val reviewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) applyReviewResults(result.data?.getStringExtra(ReviewChangesActivity.EXTRA_RESULTS))
    }

    /**
     * persistsession。
     */
    private fun persistSession() {
        val name = currentMap ?: return
        sessionPrefs.edit().putString("session:$name", model.snapshot(name)).apply()
    }

    /**
     * 响应保存instance状态。
     *
     * @param outState 待保存状态
     */
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("editor_map", currentMap)
        super.onSaveInstanceState(outState)
    }

    /**
     * 生命周期回调：界面不可见时停止刷新。
     */
    override fun onStop() {
        persistSession()
        super.onStop()
    }

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tools = MetroTools(this, model, ::chooseStationTargets)
        if (model.mapName.value == null) {
            handleErrors { currentMap = MetroTools.loadActiveMap(this, model) }
        } else {
            currentMap = savedInstanceState?.getString("editor_map")
        }
        title = "地图编辑与实测"
        setContentView(R.layout.activity_metro_v2)

        findViewById<TextView>(R.id.editorTitle).text = title
        findViewById<View>(R.id.editorBackBtn).setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        val mapLabel = findViewById<TextView>(R.id.metroMapLabel)
        val selection = findViewById<TextView>(R.id.metroSelectionLabel)
        val runTarget = findViewById<MaterialButton>(R.id.metroRunTargetBtn)
        val transferTarget = findViewById<MaterialButton>(R.id.metroTransferTargetBtn)
        val clock = findViewById<Chronometer>(R.id.metroClock)
        val timer = findViewById<MaterialButton>(R.id.metroTimerBtn)
        val record = findViewById<MaterialButton>(R.id.metroRecordBtn)
        val clearTimer = findViewById<MaterialButton>(R.id.metroClearTimerBtn)
        val next = findViewById<MaterialButton>(R.id.metroNextBtn)
        val upcomingPreview = findViewById<TextView>(R.id.metroUpcomingPreview)
        val history = findViewById<MaterialButton>(R.id.metroHistoryBtn)
        val review = findViewById<MaterialButton>(R.id.metroReviewBtn)
        val coverage = findViewById<MaterialButton>(R.id.metroCoverageBtn)
        val detector = findViewById<MaterialButton>(R.id.metroDetectorBtn)

        runTarget.setOnClickListener { handleErrors { chooseTarget(Measurement.RUN) } }
        transferTarget.setOnClickListener { handleErrors { chooseTarget(Measurement.TRANSFER) } }
        timer.setOnClickListener { handleErrors { model.toggleTimer() } }
        record.setOnClickListener { handleErrors { model.markLap() } }
        clearTimer.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空计时")
                .setMessage("将重置当前计时，已记录的分段会保留，确定继续？")
                .setPositiveButton("清空") { _, _ -> handleErrors { model.clearTiming() } }
                .setNegativeButton("取消", null)
                .show()
        }
        next.setOnClickListener {
            handleErrors {
                val candidates = model.nextTargets()
                AlertDialog.Builder(this).setTitle("选择下一段")
                    .setItems(candidates.map { candidate ->
                        when (candidate.kind) {
                            Measurement.RUN -> "行车 · ${candidate.displayLabel}"
                            Measurement.TRANSFER -> "换乘 · ${candidate.displayLabel}"
                        }
                    }.toTypedArray()) { _, index ->
                        // 「下一段」：先自动保存本段（记过了就跳过），再切段、清空并自动开跑
                        val saved = model.selectNextAndStart(candidates[index])
                        Toast.makeText(
                            this,
                            if (saved) "已保存上一段，计时已开始" else "已切换到下一段，计时已开始",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .setNegativeButton("取消", null).show()
            }
        }
        history.setOnClickListener { showLaps() }
        review.setOnClickListener { handleErrors { reviewChanges() } }
        coverage.setOnClickListener { tools.showCoverage() }
        detector.setOnClickListener {
            stationLauncher.launch(Intent(this, StationDetectorActivity::class.java))
        }

        model.mapName.observe(this) { name ->
            mapLabel.text = "当前地图 · $name"
            val available = name != null
            runTarget.isEnabled = available
            transferTarget.isEnabled = available
        }
        model.target.observe(this) { target ->
            persistSession()
            // 设计稿 18：提示语常驻 XML，选中后只显示一行「线路 · 区间 · 地图原值」
            selection.text = if (target == null) ""
                else "${target.displayGroup} · ${target.displayLabel}" +
                    (target.seconds?.let { " · 地图原值 ${formatSeconds(it)} 秒" } ?: "")
            selection.visibility = if (target == null) View.GONE else View.VISIBLE
            timer.isEnabled = target != null
            val upcoming = model.nextTargets()
            next.text = if (upcoming.isEmpty()) "暂无下一段" else "下一段（${upcoming.size} 项）"
            next.isEnabled = upcoming.isNotEmpty()
            upcomingPreview.text = formatUpcomingPreview(upcoming)
            record.isEnabled = model.canMark()
        }
        model.laps.observe(this) {
            history.text = "分段记录（${it.size}）"
            history.isEnabled = it.isNotEmpty()
            persistSession()
            record.isEnabled = model.canMark()
        }
        model.timing.observe(this) {
            clock.base = SystemClock.elapsedRealtime() - model.currentLapMillis()
            // 记录本段后会停表并归零，这时当前分段是 0，按钮应该回到「开始计时」
            timer.text = when {
                it.started != null -> "停止计时"
                model.currentLapMillis() > 0 -> "继续计时"
                else -> "开始计时"
            }
            record.isEnabled = model.canMark()
            if (it.started == null) clock.stop() else clock.start()
            persistSession()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            /**
             * OnBackPressedDispatcher 回调：处理返回键的自定义逻辑。
             */
            override fun handleOnBackPressed() = finish()
        })
    }

    /**
     * activatecopy。
     *
     * @param json  JSON 文本
     */
    private fun activateCopy(json: String) {
        val previous = DataLoader.getActiveMapName(this)
        val directory = DataLoader.getMapsDir(this)
        check(directory.isDirectory || directory.mkdirs()) { "无法创建地图目录" }
        val file = AtomicFile(File(directory, "实测-${System.currentTimeMillis()}.json"))
        val output = file.startWrite()
        try {
            output.write(json.toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        if (!DataLoader.loadMapByName(this, file.baseFile.name)) {
            file.delete()
            error("地图无法用于路线计算")
        }
        val snackbar = Snackbar.make(findViewById(android.R.id.content), "已保存并启用地图副本", Snackbar.LENGTH_LONG)
        if (previous != null) snackbar.setAction("撤销启用") {
            handleErrors {
                check(DataLoader.loadMapByName(this, previous)) { "无法恢复原地图" }
                Toast.makeText(this, "已恢复原地图", Toast.LENGTH_SHORT).show()
            }
        }
        snackbar.show()
    }

    /**
     * choose目标。
     *
     * @param kind kind 参数
     */
    private fun chooseTarget(kind: Measurement) {
        val groups = model.targets(kind).groupBy { it.displayGroup }
        check(groups.isNotEmpty()) { "该地图没有可测量的条目" }
        val names = groups.keys.toList()
        AlertDialog.Builder(this@MetroV2Activity)
            .setTitle(if (kind == Measurement.TRANSFER) "选择换乘站" else "选择线路和方向")
            .setItems(names.toTypedArray()) { _, index ->
                val targets = groups.getValue(names[index])
                AlertDialog.Builder(this@MetroV2Activity).setTitle(names[index])
                    .setItems(targets.map { it.displayLabel }.toTypedArray()) { _, position ->
                        handleErrors { model.selectAndStart(targets[position]) }
                    }.setNegativeButton("取消", null).show()
            }.setNegativeButton("取消", null).show()
    }

    /**
     * 显示laps。
     */
    private fun showLaps() {
        val rows = model.laps.value.orEmpty().mapIndexed { index, lap ->
            LapRow(index, lap.seconds, lap.cumulativeMillis,
                "${index + 1}. ${lap.target.displayLabel}")
        }
        lapLauncher.launch(Intent(this, LapRecordsActivity::class.java)
            .putExtra(LapRecordsActivity.EXTRA_ROWS, gson.toJson(rows)))
    }

    /**
     * 应用圈/段results。
     *
     * @param json  JSON 文本
     */
    private fun applyLapResults(json: String?) {
        if (json.isNullOrBlank()) return
        handleErrors {
            val results = gson.fromJson(json, Array<LapResult>::class.java)
            val kept = results.map { it.index }.toSet()
            val removed = model.laps.value.orEmpty().indices.toSet() - kept
            model.updateLaps(results.associate { it.index to it.seconds }, removed)
        }
    }

    /**
     * choose站点targets。
     *
     * @param station 站点名
     */
    private fun chooseStationTargets(station: String) {
        val choices = Measurement.entries.flatMap { kind ->
            model.targets(kind).filter { it.station == station || it.arrival == station }
        }
        val dialog = AlertDialog.Builder(this).setTitle(station).setNegativeButton("关闭", null)
            .setNeutralButton("站点打卡") { _, _ ->
                startActivity(Intent(this, CheckInFormActivity::class.java)
                    .putExtra(CheckInFormActivity.EXTRA_STATION_NAME, station)
                    .putExtra(CheckInFormActivity.EXTRA_CITY, model.mapCity()))
            }
        if (choices.isEmpty()) dialog.setMessage("该站没有可测量项目")
        else dialog.setItems(choices.map { "${it.displayGroup} · ${it.displayLabel}" }.toTypedArray()) { _, index ->
            model.selectAndStart(choices[index])
        }
        dialog.show()
    }

    /**
     * review变更。
     */
    private fun reviewChanges() {
        check(model.timing.value?.started == null) { "请先停止当前计时" }
        val changes = model.changes()
        check(changes.isNotEmpty()) { "还没有待审核的实测记录" }
        val rows = changes.mapIndexed { index, change ->
            val original = change.target.seconds?.let(::formatSeconds) ?: "默认"
            ReviewRow(
                index = index,
                title = "${change.target.displayGroup} · ${change.target.displayLabel}",
                detail = "$original → ${formatSeconds(change.median)} 秒（中位数） · " +
                    "${formatSeconds(change.samples.min())}–${formatSeconds(change.samples.max())} 秒 · " +
                    "${change.samples.size} 次",
                samples = change.samples,
                value = change.median,
            )
        }
        reviewLauncher.launch(Intent(this, ReviewChangesActivity::class.java)
            .putExtra(ReviewChangesActivity.EXTRA_ROWS, gson.toJson(rows)))
    }

    /**
     * 应用reviewresults。
     *
     * @param json  JSON 文本
     */
    private fun applyReviewResults(json: String?) {
        if (json.isNullOrBlank()) return
        handleErrors {
            val results = gson.fromJson(json, Array<ReviewResult>::class.java)
            val changes = model.changes()
            val accepted = results.mapNotNull { result ->
                changes.getOrNull(result.index)?.let { it to result.value }
            }
            check(accepted.isNotEmpty()) { "请至少选择一项变更" }
            activateCopy(model.export(accepted))
        }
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
            AlertDialog.Builder(this@MetroV2Activity).setTitle("无法处理地图")
                .setMessage(error.message).setPositiveButton("关闭", null).show()
        }
    }
    /**
     * 格式化seconds。
     *
     * @param value 值
     */
    private fun formatSeconds(value: Double) = String.format(Locale.ROOT, "%.3f", value)

    /**
     * 格式化upcoming预览。
     *
     * @param targets targets 参数
     */
    private fun formatUpcomingPreview(targets: List<MetroV2ViewModel.Target>): String {
        if (targets.isEmpty()) return "预计下一计时段：暂无"
        val labels = targets.take(3).joinToString("；") { candidate ->
            val kind = when (candidate.kind) {
                Measurement.RUN -> "行车"
                Measurement.TRANSFER -> "换乘"
            }
            val estimate = candidate.seconds?.let { " · 约 ${formatSeconds(it)} 秒" } ?: " · 暂无地图原值"
            "$kind · ${candidate.displayLabel}$estimate"
        }
        val suffix = if (targets.size > 3) " 等 ${targets.size} 项" else ""
        return "预计下一计时段：$labels$suffix"
    }
}
