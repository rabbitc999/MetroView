package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.ProfileStore
import com.rabbitc.subway.jd.parse.UserProfile
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * AI 真实调用测试（DeepSeek，OpenAI 兼容）。
 *
 * 运行方式：
 * ```
 * DEEPSEEK_API_KEY=sk-xxx ./gradlew :app:testDebugUnitTest --tests "*AiGenerateTest*"
 * ```
 * key 只从环境变量/系统属性读取，不落仓库；未设置时本测试自动跳过。
 * 输出落 tools/out/：ai_greeting.txt / ai_resume.md / ai_template.txt。
 */
class AiGenerateTest {

    private val apiKey: String? =
        System.getenv("DEEPSEEK_API_KEY") ?: System.getProperty("DEEPSEEK_API_KEY")

    /**
     * out方向。
     */
    private fun outDir(): File {
        // 兼容从仓库根或 app/ 目录起跑
        val cwd = File("").absoluteFile
        val candidates = listOf(cwd.resolve("tools/out"), cwd.parentFile?.resolve("tools/out"))
            .filterNotNull()
        val dir = candidates.firstOrNull { it.parentFile?.exists() == true } ?: cwd.resolve("tools/out")
        return dir.apply { mkdirs() }    }

    /**
     * 返回当前接口配置。
     *
     * @param apiKey api键 参数
     */
    private fun endpoint(apiKey: String) = AiConfig(
        baseUrl = "https://api.deepseek.com",
        model = "deepseek-flash",
        temperature = 0.7,
        maxOutputTokens = 2048,
        apiKey = apiKey,
    )

    /** 截图 1（Anker 嵌入式软件工程师 15-30K·16薪）解析结果的手工等价构造。 */
    private fun ankerJd() = JdFields(
        title = "嵌入式软件工程师",
        salary = "15-30K·16薪",
        salaryMinK = 15, salaryMaxK = 30, salaryMonths = 16,
        city = "深圳", district = "宝安区", area = "新安",
        experience = "1-3年", education = "本科",
        company = "安克创新科技股份有限公司",
        companyStage = "已上市", companyScale = "1000-9999人", companyIndustry = "智能硬件/消费电子",
        skills = listOf(),
        responsibilities = listOf(
            "负责嵌入式软件方案设计与开发，对整机功能、稳定性与性能负责",
            "负责异常工况调试、验证与量产问题闭环",
            "参与产品从立项、试产到量产的整机型开发流程",
            "安防方向：负责驱动、中间件与应用层开发，涵盖音视频采集处理、无线连接（Wi-Fi/Mesh/BLE）与本地智能分析等核心模块；负责低功耗、长续航优化",
            "母婴方向：负责 MCU 控制逻辑、状态机与外设驱动开发：负责电机/泵/加热/传感器等执行器协同控制；参与 RTOS 实时系统方案设计与移植开发",
        ),
        requirements = listOf(
            "2024—2026 届本科及以上学历，计算机、软件工程、电子、通信相关专业",
            "熟悉 C/C++ 基础、操作系统、数据结构等软知识；有 Linux/RTOS 开发经验优先",
            "对音视频专业知识（I2C/SPI/UART 等协议）与 Wi-Fi/Mesh/BLE 有了解者优先",
        ),
        jdText = "嵌入式软件工程师\n岗位职责：\n- 负责嵌入式软件方案设计与开发，对整机功能、稳定性与性能负责\n- 安防方向：负责驱动、中间件与应用层开发，涵盖音视频采集处理、无线连接（Wi-Fi/Mesh/BLE）与本地智能分析等核心模块\n- 母婴方向：负责 MCU 控制逻辑、状态机与外设驱动开发；参与 RTOS 实时系统方案设计与移植开发\n任职要求：\n- 2024—2026 届本科及以上学历，计算机、软件工程、电子、通信相关专业\n- 熟悉 C/C++ 基础、操作系统、数据结构等软知识；有 Linux/RTOS 开发经验优先",
    )

    /**
     * ai。
     */
    @Test
    fun `ai greeting with personal profile`() {
        val key = apiKey
        assumeTrue("DEEPSEEK_API_KEY 未设置，跳过", !key.isNullOrBlank())
        val client = AiClient()
        val ep = endpoint(key!!)
        val gen = GreetingGenerator(client, ep)
        val profile = UserProfile()
        val r = gen.generate(ankerJd(), profile, location = "深圳")

        println("==== 招呼语（来源: ${r.source} / 方向: ${r.direction}）====")
        println(r.text)
        File(outDir(), "ai_greeting.txt").writeText(
            "来源: ${r.source} / 方向: ${r.direction}\n\n${r.text}\n", Charsets.UTF_8,
        )
        assertTrue("招呼语不应为空", r.text.isNotBlank())
        // 个人信息应被附加（姓名/学历/届别出现）
        assertTrue("应包含姓名", r.text.contains(profile.name))
        assertTrue("应包含岗位词", r.text.contains("嵌入式"))
        // 模板降级也验证一遍（不调 API）
        val tpl = gen.templateGreeting(ankerJd(), profile, r.direction, "深圳")
        File(outDir(), "ai_template.txt").writeText(tpl, Charsets.UTF_8)
        assertTrue(tpl.contains(profile.name))
    }

    /**
     * ai。
     */
    @Test
    fun `ai resume tailor to structured md`() {
        val key = apiKey
        assumeTrue("DEEPSEEK_API_KEY 未设置，跳过", !key.isNullOrBlank())
        // 主稿：assets/resume_main.md（仓库内路径）
        val main = sequenceOf(
            File("src/main/assets/resume_main.md"),
            File("app/src/main/assets/resume_main.md"),
        ).firstOrNull { it.exists() }?.readText(Charsets.UTF_8)
        assumeTrue("未找到 resume_main.md，跳过", !main.isNullOrBlank())

        val store = ProfileStore(File(outDir(), "profile_test"), { main!! })
        val profile: UserProfile = store.loadProfile()

        val client = AiClient()
        val ep = endpoint(key!!)
        val tailor = ResumeTailor(client, ep)
        val md = tailor.tailor(ankerJd(), profile, main!!)
        println("==== 定制简历 md（前 60 行）====")
        md.lines().take(60).forEach { println(it) }
        File(outDir(), "ai_resume.md").writeText(md, Charsets.UTF_8)
        assertTrue("应保留头部姓名", md.contains(profile.name))
        assertTrue("应为 md2resume 格式（含 ## 段落）", md.contains("## "))
        assertTrue("两页约束：md 行数不应超 90", md.lines().size <= 90)
        // ProfileStore 往返：项目集与偏好可存取
        val p2 = profile.copy(
            preferredIndustries = listOf("智能硬件"),
            preferredTags = listOf("双休", "五险一金"),
        )
        store.saveProfile(p2)
        assertEquals(p2.preferredIndustries, store.loadProfile().preferredIndustries)
        assertTrue(store.loadProfile().projects.isNotEmpty())
    }

    /**
     * assertequals。
     *
     * @param a a 参数
     * @param b b 参数
     */
    private fun assertEquals(a: Any?, b: Any?) = org.junit.Assert.assertEquals(a, b)
}
