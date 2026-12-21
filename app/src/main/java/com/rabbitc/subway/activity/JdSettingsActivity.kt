package com.rabbitc.subway.activity

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi
import com.rabbitc.subway.jd.parse.AiConfig
import com.rabbitc.subway.jd.parse.ExperienceRules
import com.rabbitc.subway.jd.parse.ProfileStore
import com.rabbitc.subway.jd.parse.ScoringConfig
import com.rabbitc.subway.jd.parse.UserProfile

/**
 * 求职设置：DeepSeek Key / 评分比例 / 个人信息与求职期望 / 简历结构与主稿入口。
 *
 * 三份配置分别落 `filesDir/jd/` 下的 ai.json、scoring.json、profile.json；
 * 比例与阈值全暴露成输入框，别人用这套代码时不用改代码就能改观感。
 */
class JdSettingsActivity : AppCompatActivity() {

    private lateinit var store: ProfileStore

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_settings)
        store = JdStores.profile(this)

        findViewById<View>(R.id.jdSetBackBtn).setOnClickListener { finish() }
        findViewById<View>(R.id.jdSetSaveBtn).setOnClickListener { save() }
        findViewById<View>(R.id.btnResetScoring).setOnClickListener { fillScoring(ScoringConfig.DEFAULT) }
        findViewById<View>(R.id.jdResumeStructRow).setOnClickListener {
            startActivity(Intent(this, JdResumeEditActivity::class.java))
        }
        findViewById<View>(R.id.jdResumeMainRow).setOnClickListener {
            startActivity(
                Intent(this, JdTextActivity::class.java)
                    .putExtra(JdTextActivity.EXTRA_KIND, JdTextActivity.KIND_MAIN_RESUME)
            )
        }
        findViewById<View>(R.id.jdTemplateRow).setOnClickListener {
            startActivity(Intent(this, JdTemplateActivity::class.java))
        }

        JdUi.bg {
            val profile = store.loadProfile()
            val ai = store.loadAiConfig()
            val cfg = store.loadScoringConfig()
            val resumeLen = store.loadResumeMd().lines().size
            JdUi.ui(this) {
                fillProfile(profile)
                fillAi(ai)
                fillScoring(cfg)
                findViewById<TextView>(R.id.tvResumeMainHint).text =
                    "AI 定制的基线，当前 $resumeLen 行；点开可编辑、插图并导出 PDF"
            }
        }
    }

    // ==================== 回填 ====================

    /**
     * 补全ai。
     *
     * @param c c 参数
     */
    private fun fillAi(c: AiConfig) {
        ed(R.id.edKey, c.apiKey)
        ed(R.id.edBaseUrl, c.baseUrl)
        ed(R.id.edModel, c.model)
    }

    /**
     * 补全scoring。
     *
     * @param c c 参数
     */
    private fun fillScoring(c: ScoringConfig) {
        ed(R.id.edCommuteFull, num(c.commuteFull))
        ed(R.id.edBenefitFull, num(c.benefitFull()))
        ed(R.id.edSalaryMax, num(c.salaryMax))
        ed(R.id.edExtraFull, num(c.extraFull()))
        ed(R.id.edCommuteZero, num(c.commuteZeroMinutes))
        ed(R.id.edSalaryFullK, num(c.salaryFullK))
        ed(R.id.edTierDirect, num(c.tierDirect))
        ed(R.id.edTierKey, num(c.tierKey))
        ed(R.id.edTierMaybe, num(c.tierMaybe))
        ed(R.id.edTierWatch, num(c.tierWatch))
        ed(R.id.edExpPenaltyMax, num(c.expPenaltyMax))
        ed(R.id.edExpGapZero, num(c.expGapZero))
        ed(R.id.edExpAlpha, num(c.expAlpha))
        ed(R.id.edExpUnknown, num(c.expUnknownFactor))
        updateScoreSummary(c)
        updateExpSummary()
        // 改任一参数即时刷新曲线示例，不用先保存
        listOf(R.id.edExpPenaltyMax, R.id.edExpGapZero, R.id.edExpAlpha, R.id.edExpUnknown)
            .forEach { id -> watch(id) { updateExpSummary() } }
    }

    /** 轻量 TextWatcher：只关心「改完刷新一下」这种场景。 */
    private fun watch(id: Int, onChange: () -> Unit) {
        findViewById<EditText>(id).addTextChangedListener(object : TextWatcher {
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
            override fun afterTextChanged(s: Editable?) = onChange()
        })
    }

    /** 曲线示例：差 1 / 3 / 5 年各折多少，随输入框实时变。 */
    private fun updateExpSummary() {
        val cfg = ScoringConfig.DEFAULT.copy(
            expPenaltyMax = numOr(R.id.edExpPenaltyMax, ScoringConfig.DEFAULT.expPenaltyMax),
            expGapZero = numOr(R.id.edExpGapZero, ScoringConfig.DEFAULT.expGapZero),
            expAlpha = numOr(R.id.edExpAlpha, ScoringConfig.DEFAULT.expAlpha),
            expUnknownFactor = numOr(R.id.edExpUnknown, ScoringConfig.DEFAULT.expUnknownFactor),
        )
        val gaps = listOf(0.0, 1.0, 3.0, 5.0, 8.0)
        val text = gaps.joinToString(" · ") { gap ->
            val f = ExperienceRules.factor(gap, 0.0, cfg)
            if (gap <= 0.0) "满足 ×$f" else "差 ${num(gap)} 年 ×$f"
        }
        findViewById<TextView>(R.id.tvExpSummary).text = text
    }

    /** 显示「合计 90 分 · 通勤 22.2% / 待遇 44.4% / 薪资 22.2% / 附加 11.1%」。 */
    private fun updateScoreSummary(c: ScoringConfig) {
        val w = c.weights()
        findViewById<TextView>(R.id.tvScoreSummary).text = buildString {
            append("合计 ").append(num(c.totalMax())).append(" 分")
            append(" · 通勤 ").append(w[0]).append("%")
            append(" / 待遇 ").append(w[1]).append("%")
            append(" / 薪资 ").append(w[2]).append("%")
            append(" / 附加 ").append(w[3]).append("%")
        }
    }

    /**
     * 补全个人资料。
     *
     * @param p p 参数
     */
    private fun fillProfile(p: UserProfile) {
        ed(R.id.edName, p.name)
        ed(R.id.edDegree, p.degree)
        ed(R.id.edPhone, p.phone)
        ed(R.id.edEmail, p.email)
        ed(R.id.edMajor, p.major)
        ed(R.id.edGradYear, p.graduationYear.toString())
        ed(R.id.edWorkYears, p.workYears)
        ed(R.id.edExpectCity, p.expectCity.orEmpty())
        ed(R.id.edExpectSalary, p.expectSalary.orEmpty())
        ed(R.id.edExpectExperience, p.expectExperience.orEmpty())
        ed(R.id.edExpectEducation, p.expectEducation.orEmpty())
        ed(R.id.edExpectKeywords, p.expectKeywords.orEmpty())
        ed(R.id.edIndustries, p.preferredIndustries.joinToString(","))
        ed(R.id.edTags, p.preferredTags.joinToString(","))
    }

    // ==================== 保存 ====================

    /**
     * 把数据持久化到本地存储。
     */
    private fun save() {
        JdUi.bg {
            val oldProfile = store.loadProfile()
            val profile = oldProfile.copy(
                name = txt(R.id.edName),
                degree = txt(R.id.edDegree),
                phone = txt(R.id.edPhone),
                email = txt(R.id.edEmail),
                major = txt(R.id.edMajor),
                graduationYear = txt(R.id.edGradYear).toIntOrNull() ?: oldProfile.graduationYear,
                workYears = txt(R.id.edWorkYears),
                expectCity = txt(R.id.edExpectCity).ifBlank { null },
                expectSalary = txt(R.id.edExpectSalary).ifBlank { null },
                expectExperience = txt(R.id.edExpectExperience).ifBlank { null },
                expectEducation = txt(R.id.edExpectEducation).ifBlank { null },
                expectKeywords = txt(R.id.edExpectKeywords).ifBlank { null },
                preferredIndustries = splitCsv(txt(R.id.edIndustries)),
                preferredTags = splitCsv(txt(R.id.edTags)),
            )
            store.saveProfile(profile)

            store.saveAiConfig(
                AiConfig(
                    baseUrl = txt(R.id.edBaseUrl).ifBlank { "https://api.deepseek.com" },
                    model = txt(R.id.edModel).ifBlank { "deepseek-flash" },
                    apiKey = txt(R.id.edKey),
                )
            )

            val old = store.loadScoringConfig()
            // 四项满分 → 比例（待遇内部按原比例缩放，附加由满分反推单项分值）
            val scaled = old.withScale(
                commuteFull = numOr(R.id.edCommuteFull, old.commuteFull),
                benefitFull = numOr(R.id.edBenefitFull, old.benefitFull()),
                salaryMax = numOr(R.id.edSalaryMax, old.salaryMax),
                extraFull = numOr(R.id.edExtraFull, old.extraFull()),
            )
            store.saveScoringConfig(
                scaled.copy(
                    commuteZeroMinutes = numOr(R.id.edCommuteZero, old.commuteZeroMinutes),
                    salaryFullK = numOr(R.id.edSalaryFullK, old.salaryFullK),
                    tierDirect = numOr(R.id.edTierDirect, old.tierDirect),
                    tierKey = numOr(R.id.edTierKey, old.tierKey),
                    tierMaybe = numOr(R.id.edTierMaybe, old.tierMaybe),
                    tierWatch = numOr(R.id.edTierWatch, old.tierWatch),
                    expPenaltyMax = numOr(R.id.edExpPenaltyMax, old.expPenaltyMax).coerceIn(0.0, 1.0),
                    expGapZero = numOr(R.id.edExpGapZero, old.expGapZero).coerceAtLeast(0.5),
                    expAlpha = numOr(R.id.edExpAlpha, old.expAlpha).coerceAtLeast(0.01),
                    expUnknownFactor = numOr(R.id.edExpUnknown, old.expUnknownFactor).coerceIn(0.0, 1.0),
                )
            )

            JdUi.ui(this) {
                JdUi.toast(this, "已保存")
                finish()
            }
        }
    }

    // ==================== 小工具 ====================

    /**
     * ed。
     *
     * @param id 标识符
     * @param value 值
     */
    private fun ed(id: Int, value: String?) {
        findViewById<EditText>(id).setText(value.orEmpty())
    }

    /**
     * txt。
     *
     * @param id 标识符
     */
    private fun txt(id: Int): String = findViewById<EditText>(id).text.toString().trim()

    /**
     * num或。
     *
     * @param id 标识符
     * @param fallback fallback 参数
     */
    private fun numOr(id: Int, fallback: Double): Double {
        val v = txt(id).toDoubleOrNull()
        return if (v == null || v < 0) fallback else v
    }

    /**
     * 拆分CSV。
     *
     * @param raw raw 参数
     */
    private fun splitCsv(raw: String): List<String> =
        raw.split(',', '，', '、', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /**
     * 数值回填格式：整数直接显示；一位小数够用就一位；否则保留两位。
     *
     * 经验曲线的 0.35 这类参数必须原样回填，否则「保存」会把 0.35 写成 0.4。
     */
    private fun num(v: Double): String = when {
        v == v.toLong().toDouble() -> v.toLong().toString()
        Math.abs(v * 10 - Math.round(v * 10)) < 1e-9 -> (Math.round(v * 10) / 10.0).toString()
        else -> (Math.round(v * 100) / 100.0).toString()
    }
}
