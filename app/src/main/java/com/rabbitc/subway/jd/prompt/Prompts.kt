package com.rabbitc.subway.jd.prompt

import com.rabbitc.subway.jd.JdRecord
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.UserProfile

/**
 * 所有喂给模型的提示词都从这里取，调用方不再自己拼中文字符串。
 *
 * 分工：文案在 `resources/prompts/` 目录的 `.tmpl`，这里只负责「域对象 → 模板变量」。
 * 于是空字段的处理方式统一成两种，代码里不再出现 `if (x.isNotEmpty()) appendLine(...)`：
 * - 整块可选（JD 正文、技能标签、补充要求、候选项目集）→ 模板里 `{% if %}`，没有就不出这一块；
 * - 行内可选（薪资 / 地点 / 经验）→ 这里给「未写」「未知」这类中性词，保持每行结构稳定。
 */
object Prompts {

    /** 招聘截图 → 结构化字段。字段名必须和 JdVisionImportParser / JdFields 对齐，改名会直接丢字段。 */
    fun jdVision(): String = PromptTemplates.render("task_jd_vision")

    /** 聊天助手的稳定 system 段（不随轮次变化，保证缓存前缀稳定）。 */
    fun chatSystem(): String = PromptTemplates.render("system_chat")

    /** 聊天页注入的 JD 上下文（档案快照 + 评分，模型只解释不重算）。 */
    fun chatJdContext(record: JdRecord): String {
        val f = record.fields
        val extras = listOfNotNull(
            f.jobType,
            f.department,
            f.headcount,
            f.workSchedule,
            f.publishedAt?.let { "${it}发布" },
            f.deadline?.let { "截止 $it" },
        ).filter { it.isNotBlank() }
        return PromptTemplates.render(
            "context_jd",
            mapOf(
                "title" to f.title.orEmpty().ifBlank { "未命名岗位" },
                "company" to f.company.orEmpty().ifBlank { "未知公司" },
                "salary" to f.salary.orEmpty(),
                "location" to record.location,
                "address" to f.address.orEmpty(),
                "extras" to extras.joinToString(" · "),
                "score" to "${record.scoreTotal}/${record.scoreMax}（${record.tier}）",
                "jdText" to f.jdText.orEmpty(),
            ),
        )
    }

    /** 聊天页注入的个人背景（项目集取前 6 条，够模型理解又不会挤占预算）。 */
    fun chatProfileContext(profile: UserProfile): String =
        PromptTemplates.render(
            "context_profile",
            mapOf(
                "me" to me(profile),
                "projects" to profile.projects.take(6).map { project(it) },
            ),
        )

    /**
     * 招呼语 AI 的 user 消息。
     *
     * @param projects 已经按 JD 方向筛过、轮不到也算兜底的候选项目集（筛法留在 GreetingGenerator，
     *   这里只管怎么把选好的东西写进提示词）。
     */
    fun greetingUser(
        jd: JdFields,
        profile: UserProfile,
        direction: String,
        location: String?,
        projects: List<UserProfile.ProjectFact>,
    ): String {
        val facts = profile.directionFacts[direction] ?: profile.directionFacts["general"] ?: emptyList()
        val closing = profile.directionClosing[direction] ?: profile.directionClosing["general"].orEmpty()
        return PromptTemplates.render(
            "task_greeting_user",
            mapOf(
                "jd" to mapOf(
                    "company" to jd.company.orEmpty().ifBlank { "未知" },
                    "title" to jd.title.orEmpty().ifBlank { "未知" },
                    "place" to (location?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""),
                    "salary" to jd.salary.orEmpty().ifBlank { "未写" },
                    "experience" to jd.experience.orEmpty().ifBlank { "未写" },
                    "education" to jd.education.orEmpty().ifBlank { "未写" },
                    "text" to jd.jdText.orEmpty(),
                    "skills" to jd.skills.joinToString("、"),
                ),
                "me" to me(profile),
                "direction" to direction,
                "facts" to facts,
                "projects" to projects.map { project(it) },
                "closing" to closing,
            ),
        )
    }

    /**
     * 简历定制的 user 消息。
     *
     * @param jdBody JD **原文**：有原文就整段发，解析出的字段只是原文里的碎片。
     * @param intent 用户在界面上补的一句定制要求，空则不出现这一段。
     */
    fun resumeUser(
        jd: JdFields,
        profile: UserProfile,
        direction: String,
        jdBody: String?,
        intent: String?,
        resumeMainMd: String,
    ): String = PromptTemplates.render(
        "task_resume_user",
        mapOf(
            "company" to jd.company.orEmpty().ifBlank { "未知" },
            "title" to jd.title.orEmpty().ifBlank { "未知" },
            "salary" to jd.salary.orEmpty().ifBlank { "未写" },
            "direction" to direction,
            "skills" to jd.skills.joinToString("、"),
            "jdText" to jdBody.orEmpty().trim(),
            "intent" to intent.orEmpty(),
            "industries" to profile.preferredIndustries.joinToString("、"),
            "tags" to profile.preferredTags.joinToString("、"),
            "resume" to resumeMainMd,
        ),
    )

    /** 聊天页「生成招呼语」的快捷指令（追加 system 段）。 */
    fun quickGreeting(): String = PromptTemplates.render("task_quick_greeting")

    /** 聊天页「定制简历」的快捷指令（追加 system 段）。 */
    fun quickResume(): String = PromptTemplates.render("task_quick_resume")

    /** 历史压缩：只给「角色 + 正文」，摘要规则写在模板里。 */
    fun compaction(messages: List<Pair<String, String>>): String =
        PromptTemplates.render(
            "task_compaction",
            mapOf(
                "messages" to messages.map { mapOf("role" to it.first, "text" to it.second) },
            ),
        )

    /**
     * me。
     *
     * @param profile 个人资料 参数
     */
    private fun me(profile: UserProfile): Map<String, Any?> = mapOf(
        "name" to profile.name,
        "year" to profile.graduationYear,
        "major" to profile.major,
        "degree" to profile.degree,
    )

    /**
     * project。
     *
     * @param p p 参数
     */
    private fun project(p: UserProfile.ProjectFact): Map<String, Any?> = mapOf(
        "name" to p.name,
        "points" to p.points.joinToString("；"),
    )
}
