package com.rabbitc.subway.jd

import com.rabbitc.subway.jd.parse.UserProfile

/**
 * 用「个人信息配置」渲染一份 md 简历主稿（md2resume 格式）。
 *
 * 关键约定：
 * - 头部**一行 2~3 个字段**（`k: v | k: v`），个人信息不再一占 7 行；
 * - 分区依次为 个人优势 / 项目经历 / 工作经历 / 教育经历，条目用 `### 名称 | 起 | 止`；
 * - 若素材目录里存在 `avatar.*`，自动在头部插一行 1 寸证件照引用。
 *
 * 输出只是**底稿**：用户可以在全屏简历页继续改，或交给 AI 按 JD 定制。
 */
object ResumeRender {

    /** @param avatarFile 素材目录里的头像文件名（可空） */
    fun fromProfile(p: UserProfile, avatarFile: String? = null): String {
        val sb = StringBuilder()
        sb.append("# ").append(p.name.ifBlank { "姓名" }).append('\n')

        // 头部：每行最多 3 个字段
        val head = ArrayList<Pair<String, String>>()
        head.add("intention" to "目标岗位：" + (p.expectKeywords?.takeIf { it.isNotBlank() } ?: "软件工程师"))
        p.expectCity?.takeIf { it.isNotBlank() }?.let { head.add("city" to it) }
        p.phone.takeIf { it.isNotBlank() }?.let { head.add("phone" to it) }
        p.email.takeIf { it.isNotBlank() }?.let { head.add("email" to it) }
        p.major.takeIf { it.isNotBlank() }?.let { head.add("major" to it) }
        p.degree.takeIf { it.isNotBlank() }?.let { head.add("education" to it) }
        p.github.takeIf { it.isNotBlank() }?.let { head.add("github" to it) }
        (p.workYears.takeIf { it.isNotBlank() } ?: p.expectExperience)
            ?.takeIf { it.isNotBlank() }?.let { head.add("workyears" to it) }
        head.chunked(3).forEach { row ->
            sb.append(row.joinToString(" | ") { (k, v) -> "$k: $v" }).append('\n')
        }

        if (!avatarFile.isNullOrBlank()) {
            sb.append("![").append(p.name.ifBlank { "证件照" }).append("](").append(avatarFile).append(")\n")
        }

        if (p.strengths.isNotEmpty()) {
            sb.append('\n').append("## 个人优势").append('\n')
            p.strengths.forEach { sb.append("- ").append(it).append('\n') }
        }

        if (p.projects.isNotEmpty()) {
            sb.append('\n').append("## 项目经历").append('\n')
            p.projects.forEach { proj ->
                sb.append("### ").append(proj.name).append('\n')
                sb.append("- **项目内容** ").append(proj.summary).append('\n')
                proj.points.forEach { sb.append("- ").append(it).append('\n') }
                if (proj.tags.isNotEmpty()) {
                    sb.append("- **技术栈** ").append(proj.tags.joinToString("、")).append('\n')
                }
                proj.repo?.takeIf { it.isNotBlank() }?.let {
                    sb.append("- **仓库** ").append(it).append('\n')
                }
            }
        }

        if (p.workExperience.isNotEmpty()) {
            sb.append('\n').append("## 工作经历").append('\n')
            p.workExperience.forEach { w ->
                sb.append("### ").append(w.company).append(" | ").append(start(w.period))
                    .append(" | ").append(end(w.period)).append('\n')
                if (w.role.isNotBlank()) sb.append("- **岗位职责** ").append(w.role).append("；").append(w.summary).append('\n')
                else sb.append("- **岗位职责** ").append(w.summary).append('\n')
            }
        }

        if (p.educationEntries.isNotEmpty()) {
            sb.append('\n').append("## 教育经历").append('\n')
            p.educationEntries.forEach { e ->
                sb.append("### ").append(e.company).append(" | ").append(start(e.period))
                    .append(" | ").append(end(e.period)).append('\n')
                if (e.role.isNotBlank()) sb.append("- **专业** ").append(e.role).append('\n')
                if (e.summary.isNotBlank()) sb.append("- **主修与奖项** ").append(e.summary).append('\n')
            }
        }

        return sb.toString().trimEnd() + "\n"
    }

    /** `2026年08月 - 2026年11月` / `2022年09月-至今` → 起止两段。 */
    fun start(period: String): String = split(period).first

    /**
     * end。
     *
     * @param period period 参数
     */
    fun end(period: String): String = split(period).second

    /**
     * 拆分。
     *
     * @param period period 参数
     */
    private fun split(period: String): Pair<String, String> {
        val parts = period.split('-', '–', '~', '—').map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "" to ""
            parts.size == 1 -> parts[0] to ""
            else -> parts[0] to parts[1]
        }
    }

    /** 把 `2026年08月 - 2026年11月` 反解成 WorkEntry.period 期望的写法（原样返回即可）。 */
    fun periodOf(start: String, end: String): String = when {
        start.isBlank() && end.isBlank() -> ""
        end.isBlank() -> start
        start.isBlank() -> end
        else -> "$start - $end"
    }
}
