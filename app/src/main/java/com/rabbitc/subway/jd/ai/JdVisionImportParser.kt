package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JdParser
import com.rabbitc.subway.jd.parse.JdPlace
import com.rabbitc.subway.jd.parse.JdRules
import com.rabbitc.subway.jd.parse.JdTags
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 视觉模型返回的结构化 JD。模型能读到截图里的公司卡片、侧栏、标签，
 * 这些位置的信息正则经常抓不到，所以让模型直接给字段，再与本地解析结果合并。
 */
@Serializable
data class VisionJd(
    val rawText: String = "",
    val title: String? = null,
    val company: String? = null,
    val salary: String? = null,
    val salaryMinK: Int? = null,
    val salaryMaxK: Int? = null,
    val salaryMonths: Int? = null,
    val city: String? = null,
    val district: String? = null,
    val area: String? = null,
    val address: String? = null,
    val experience: String? = null,
    val education: String? = null,
    val companyStage: String? = null,
    val companyScale: String? = null,
    val companyIndustry: String? = null,
    val companyWebsite: String? = null,
    val jobType: String? = null,
    val department: String? = null,
    val headcount: String? = null,
    val workSchedule: String? = null,
    val publishedAt: String? = null,
    val deadline: String? = null,
    val skills: List<String> = emptyList(),
    val responsibilities: List<String> = emptyList(),
    val requirements: List<String> = emptyList(),
    val welfare: List<String> = emptyList(),
    val hrName: String? = null,
    val hrCompany: String? = null,
    val hrTitle: String? = null,
)

/**
 * 解析模型 JSON 并合并字段：AI 非空字段优先，缺失的仍用本地规则兜底。
 * 纯函数，方便离线回归（不碰 Android/网络）。
 */
object JdVisionImportParser {

    /**
     * 结果。
     */
    data class Result(val rawText: String, val fields: JdFields)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * 把原始数据解析为内部模型。
     *
     * @param modelOutput modeloutput 参数
     * @param rules 规则 参数
     */
    fun parse(modelOutput: String, rules: JdRules = JdRules.DEFAULT): Result {
        val payload = payloadOf(modelOutput)
        val vision = runCatching { json.decodeFromString<VisionJd>(payload) }.getOrNull()
            ?: return textFallback(modelOutput, rules)

        val raw = vision.rawText.trim().ifBlank { fallbackText(vision) }
        val parsed = JdParser.parseText(raw, rules)
        val fields = parsed.copy(
            title = vision.title.pick(parsed.title),
            company = vision.company.pick(parsed.company),
            salary = vision.salary.pick(parsed.salary),
            salaryMinK = vision.salaryMinK ?: parsed.salaryMinK,
            salaryMaxK = vision.salaryMaxK ?: parsed.salaryMaxK,
            salaryMonths = vision.salaryMonths ?: parsed.salaryMonths,
            city = vision.city.pick(parsed.city),
            district = vision.district.pick(parsed.district),
            area = vision.area.pick(parsed.area),
            address = vision.address.pick(parsed.address),
            experience = vision.experience.pick(parsed.experience),
            education = vision.education.pick(parsed.education),
            companyStage = vision.companyStage.pick(parsed.companyStage),
            companyScale = vision.companyScale.pick(parsed.companyScale),
            companyIndustry = vision.companyIndustry.pick(parsed.companyIndustry),
            companyWebsite = vision.companyWebsite.pick(parsed.companyWebsite),
            jobType = vision.jobType.pick(parsed.jobType),
            department = vision.department.pick(parsed.department),
            headcount = vision.headcount.pick(parsed.headcount),
            workSchedule = vision.workSchedule.pick(parsed.workSchedule),
            publishedAt = vision.publishedAt.pick(parsed.publishedAt),
            deadline = vision.deadline.pick(parsed.deadline),
            skills = JdTags.cleanTags(vision.skills).ifEmpty { parsed.skills },
            responsibilities = JdTags.cleanLines(vision.responsibilities).ifEmpty { parsed.responsibilities },
            requirements = JdTags.cleanLines(vision.requirements).ifEmpty { parsed.requirements },
            welfare = JdTags.cleanTags(vision.welfare).ifEmpty { parsed.welfare },
            hrName = vision.hrName.pick(parsed.hrName),
            hrCompany = vision.hrCompany.pick(parsed.hrCompany),
            hrTitle = vision.hrTitle.pick(parsed.hrTitle),
            jdText = raw.ifBlank { parsed.jdText },
        )
        val place = JdPlace.complete(fields.city, fields.district, fields.area, fields.address, raw)
        return Result(
            rawText = raw,
            fields = fields.copy(city = place.city, district = place.district, area = place.area),
        )
    }

    /**
     * string。
     *
     * @param fallback fallback 参数
     */
    private fun String?.pick(fallback: String?): String? =
        this?.trim()?.takeIf { it.isNotBlank() } ?: fallback

    /** 模型偶尔会带 ```json 围栏或前置说明，取第一个 { 到最后一个 }。 */
    private fun payloadOf(text: String): String {
        val trimmed = text.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        return if (start >= 0 && end > start) trimmed.substring(start, end + 1) else trimmed
    }

    /**
     * 文本fallback。
     *
     * @param output output 参数
     * @param rules 规则 参数
     */
    private fun textFallback(output: String, rules: JdRules): Result {
        val raw = output.trim().removeFences()
        return Result(rawText = raw, fields = JdParser.parseText(raw, rules))
    }

    /**
     * 删除fences。
     */
    private fun String.removeFences(): String =
        Regex("^```[a-zA-Z]*\\s*\\n([\\s\\S]*?)\\n?```\\s*$").find(this)
            ?.groupValues?.get(1) ?: this

    /** rawText 缺失时至少把结构化字段拼回可读文本，避免档案原文空白。 */
    private fun fallbackText(v: VisionJd): String = buildString {
        listOfNotNull(
            v.title, v.company, v.salary, v.city, v.district, v.area, v.address,
            v.experience, v.education, v.jobType, v.department, v.headcount,
            v.workSchedule, v.publishedAt,
        ).filter { it.isNotBlank() }
            .forEach { appendLine(it) }
        listOfNotNull(v.companyWebsite, v.deadline).filter { it.isNotBlank() }
            .forEach { appendLine(it) }
        if (v.skills.isNotEmpty()) appendLine("技能：${v.skills.joinToString("、")}")
        v.responsibilities.forEach { appendLine("· $it") }
        v.requirements.forEach { appendLine("· $it") }
        if (v.welfare.isNotEmpty()) appendLine("福利：${v.welfare.joinToString("、")}")
    }.trim()
}
