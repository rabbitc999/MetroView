package com.rabbitc.subway.jd

import android.content.Context
import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.ai.GreetingGenerator
import com.rabbitc.subway.jd.ai.ResumeTailor
import com.rabbitc.subway.jd.commute.JdCommute
import com.rabbitc.subway.jd.commute.JdCommuteResolver
import com.rabbitc.subway.data.DataCache
import com.rabbitc.subway.data.DataLoader
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdParser
import com.rabbitc.subway.jd.parse.JdRules
import com.rabbitc.subway.jd.parse.JobScorer
import com.rabbitc.subway.jd.parse.ScoringConfig
import com.rabbitc.subway.jd.parse.UserProfile
import java.io.File

/**
 * 求职助手的主流程编排：文本 → 解析 → 通勤 → 评分 → 落库，以及 AI 两件套。
 *
 * 所有方法都可能做磁盘或网络 IO，**必须在后台线程调用**（UI 层统一用
 * `Thread` + `runOnUiThread`，与工程既有写法保持一致）。
 */
object JdPipeline {

    /**
     * 解析文本生成一条待评估档案（还没算分）。
     *
     * @param rules 解析规则；不传则用默认规则（设置页改过的话由调用方传入 `store.loadRules()`）
     */
    fun recordFromText(
        text: String,
        source: String = JdRecord.SOURCE_TEXT,
        rules: JdRules = JdRules.DEFAULT,
    ): JdRecord {
        val fields = JdParser.parseText(text, rules)
        return JdRecord(fields = fields, source = source, rawText = text)
    }

    /** 视觉模型已经给了结构化字段时直接建档，不再让正则覆盖公司/地址等侧栏信息。 */
    fun recordFromFields(
        fields: JdFields,
        rawText: String,
        source: String = JdRecord.SOURCE_SHOT,
    ): JdRecord = JdRecord(fields = fields, source = source, rawText = rawText)

    /**
     * 用改过的原文重新识别：字段整个按新文本重解析，其余决定（通勤口径、手填站点/分钟、
     * 投递状态、已生成的招呼语与简历）原样保留。
     *
     * 这条路径是给「原文有错漏」用的：用户在详情页改了原文，字段必须跟着重来，
     * 不能出现「文本改了、字段还是旧的」这种前后不一致——AI 拿到的 [JdFields.jdText]
     * 也是这一步重新填进去的，所以改完直接生成招呼语/简历就是用新文本。
     *
     * 只换字段与原文，不跑评分；评分由调用方接着调 [analyze]。
     */
    fun reparse(
        record: JdRecord,
        text: String,
        rules: JdRules = JdRules.DEFAULT,
    ): JdRecord = record.copy(
        fields = JdParser.parseText(text, rules),
        rawText = text,
        updatedAt = System.currentTimeMillis(),
    )

    /**
     * 重算通勤与分数，并把快照写进档案（不落库，由调用方决定是否 [JdStores.records] 保存）。
     *
     * @param manualStation 手填的公司最近地铁站；给了就跳过 POI 定位
     * @param manualMinutes 手填的门到门单程分钟；[mode] 为 MANUAL 时直接用，连地铁数据都不查
     */
    fun analyze(
        context: Context,
        record: JdRecord,
        mode: JobScorer.CommuteMode = JobScorer.CommuteMode.METRO,
        manualStation: String? = null,
        manualMinutes: Double? = null,
        profile: UserProfile? = null,
        cfg: ScoringConfig? = null,
    ): JdRecord {
        // 有城市时走求职助手自己的按城市图；没有才回落到主规划器的当前地图
        if (record.fields.city.isNullOrBlank()) ensureMetroData(context)
        val store = JdStores.profile(context)
        val p = profile ?: store.loadProfile()
        val c = cfg ?: store.loadScoringConfig()

        val minutes = (manualMinutes ?: record.manualMinutes).coerceAtLeast(0.0)
        val station = manualStation?.takeIf { it.isNotBlank() } ?: record.manualStation
        // 手填模式刻意不碰 resolver：所在城市没有地铁数据时，这是唯一还能算分的路径
        val commute = when {
            mode == JobScorer.CommuteMode.MANUAL -> if (minutes > 0) {
                JdCommute(totalMinutes = minutes, ok = true)
            } else {
                JdCommute(message = "还没填通勤分钟：点「手填分钟」填一个单程时间")
            }
            station.isNotBlank() -> JdCommuteResolver(context).resolveToStation(station, city = record.fields.city)
            else -> JdCommuteResolver(context).resolve(
                record.fields.city,
                record.fields.district,
                record.fields.area,
                record.fields.address,
            )
        }
        // 目标城市没有地铁时，自动降级为步行（有坐标）或手填模式
        val effectiveMode = when {
            commute.walkOnly && commute.ok -> JobScorer.CommuteMode.WALK
            commute.walkOnly -> JobScorer.CommuteMode.MANUAL
            else -> mode
        }
        val analysis = JdAnalyzer.evaluate(record.fields, commute, p, effectiveMode, c, minutes)
        val s = analysis.score

        return record.copy(
            mode = effectiveMode.name,
            scoreTotal = s.total,
            scoreMax = s.maxTotal,
            tier = s.tier,
            verdict = s.verdict,
            expNote = s.experienceNote,
            scoreParts = listOf(
                "通勤 ${JdUi.fmt(s.commute.score)} / ${JdUi.fmt(s.commute.max)}",
                "待遇 ${JdUi.fmt(s.benefit.score)} / ${JdUi.fmt(s.benefit.max)}",
                "薪资 ${JdUi.fmt(s.salary.score)} / ${JdUi.fmt(s.salary.max)}",
                "附加 ${JdUi.fmt(s.extra.score)} / ${JdUi.fmt(s.extra.max)}",
            ),
            commuteMinutes = analysis.commute.totalMinutes,
            commuteText = commuteSummary(commute, effectiveMode),
            matchScore = analysis.match.score,
            matchDetail = (analysis.match.reasons + analysis.match.mismatches.map { "✗ $it" })
                .joinToString(" · "),
            direction = analysis.direction,
            manualStation = station,
            manualMinutes = minutes,
        )
    }

    /**
     * 求职助手不继承 BaseActivity（看档案不需要路网），所以算通勤前自己补一次数据加载。
     * 进程被回收后从通知/最近任务直接进 JD 页时，这一步能救回通勤分。
     */
    private fun ensureMetroData(context: Context) {
        if (DataCache.getInstance().isCacheValid) return
        val active = DataLoader.getActiveMapName(context).orEmpty()
        if (active.isNotEmpty()) runCatching { DataLoader.loadMapByName(context, active) }
    }

    /** 详情页一行通勤摘要。 */
    fun commuteSummary(commute: JdCommute, mode: JobScorer.CommuteMode): String {
        if (!commute.ok) {
            return if (commute.message.isNotBlank()) commute.message
            else "通勤未计算"
        }
        if (mode == JobScorer.CommuteMode.MANUAL) {
            return "手填：单程约 ${commute.totalMinutes.toInt()} 分钟（按你填的时间算，不查地铁数据）"
        }
        val walkMinutes = ((commute.walkToStationMeters + commute.walkFromStationMeters) / 80.0).toInt()
        if (commute.homeStation == commute.companyStation) {
            return "同站：${commute.companyStation}（步行 $walkMinutes 分钟，无需坐地铁）"
        }
        val head = "${commute.homeStation} → ${commute.companyStation}"
        return if (mode == JobScorer.CommuteMode.WALK) {
            "$head（纯步行 ${fmtKm(commute.homeToCompanyKm)}，约 ${commute.totalMinutes.toInt()} 分钟）"
        } else {
            "$head（地铁 ${commute.metroMinutes.toInt()} 分 + 步行 $walkMinutes 分，" +
                "换乘 ${commute.transfers} 次，${commute.fare.toInt()} 元）"
        }
    }

    /**
     * 格式化km。
     *
     * @param km km 参数
     */
    private fun fmtKm(km: Double): String =
        if (km <= 0) "距离未知" else String.format("%.1fkm", km)

    // ==================== AI 两件套 ====================

    /**
     * 保证给 AI 的字段里一定有 JD 正文。
     *
     * [JdFields.jdText] 是解析器从正文段里抽出来的（已经滤掉薪资行、公司卡这类噪声），
     * 抽不到时会为空——那时候 AI 只剩职位名和公司名可用，生成的东西自然空泛。
     * 这里退回**原文**（用户改过的话就是改过的版本），至少让 AI 看见完整描述。
     */
    private fun JdFields.withRawFallback(raw: String): JdFields =
        if (!jdText.isNullOrBlank() || raw.isBlank()) this else copy(jdText = raw)

    /** 生成招呼语；AI 不可用时自动降级模板（来源见 [GreetingGenerator.Result.source]）。 */
    fun greeting(
        context: Context,
        record: JdRecord,
        profile: UserProfile? = null,
    ): GreetingGenerator.Result {
        val store = JdStores.profile(context)
        val p = profile ?: store.loadProfile()
        val cfg = store.loadAiConfig()
        val client = AiClient()
        val gen = GreetingGenerator(
            client,
            cfg.copy(apiKey = resolveKey(context, cfg.apiKey)),
            store.loadTemplates(),
        )
        return gen.generate(record.fields.withRawFallback(record.rawText), p, record.location.ifBlank { null })
    }

    /** 生成定制简历 md 底稿。 */
    fun tailoredResume(
        context: Context,
        record: JdRecord,
        profile: UserProfile? = null,
        intent: String? = null,
    ): String {
        val store = JdStores.profile(context)
        val p = profile ?: store.loadProfile()
        val cfg = store.loadAiConfig()
        val tailor = ResumeTailor(
            AiClient(),
            cfg.copy(apiKey = resolveKey(context, cfg.apiKey)),
            store.loadTemplates(),
        )
        // 原文整段发给 AI（并注明是粘贴/识别文本、可能有错漏），结构化字段只是解析结果，不能替代原文
        val fields = record.fields.withRawFallback(record.rawText)
        return tailor.tailor(
            jd = fields,
            profile = p,
            resumeMainMd = store.loadResumeMd(),
            intent = intent,
            rawJdText = record.rawText.ifBlank { fields.jdText },
        )
    }

    /**
     * API Key 取值顺序：设置页填的 → 环境变量 / 本地 `deepseek.key` 文件（调试用）。
     *
     * 打包版只有设置页一条路径；后两者只为桌面跑测试方便，不会写进 APK 资产。
     */
    fun resolveKey(context: Context, fromConfig: String): String {
        if (fromConfig.isNotBlank()) return fromConfig
        System.getenv("DEEPSEEK_API_KEY")?.takeIf { it.isNotBlank() }?.let { return it }
        return runCatching {
            val f = File(context.filesDir, "jd/deepseek.key")
            if (f.exists()) f.readText().trim() else ""
        }.getOrDefault("")
    }
}
