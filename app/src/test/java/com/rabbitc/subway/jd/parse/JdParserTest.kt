package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析引擎单测：fixture 取自 2026-12-01 的 4 张 BOSS 直聘职位详情页截图
 * （G:\Screenshot_2026-12-01-*.jpg），按 OCR 实际输出版式整理。
 */
class JdParserTest {

    /**
     * 线路。
     */
    private fun lines(vararg t: String): List<JdLine> =
        t.mapIndexed { i, s -> JdLine(s.trim(), top = i * 0.03f, bottom = i * 0.03f + 0.02f) }

    // ============ 截图 1：Anker 嵌入式软件工程师 15-30K·16薪 ============
    private val shot1 = lines(
        "嵌入式软件工程师 15-30K·16薪",
        "深圳·宝安区·新安",
        "1-3年 本科",
        "来女士",
        "Anker · 招聘HR",
        "今日活跃·刚改",
        "职位详情",
        "嵌入式软件工程师",
        "同步盖负责安克安防产品线（摄像头、可视门铃、智能门锁等）与母婴产品线（穿戴式吸奶器、奶瓶清洗机、辅食机等）。",
        "工作地点：安克方向—深圳/杭州；母婴方向—深圳（MCU方向）。",
        "岗位职责：",
        "- 负责嵌入式软件方案设计与开发，对整机功能、稳定性与性能负责",
        "- 负责异常工况调试、验证与量产问题闭环",
        "- 参与产品从立项、试产到量产的整机型开发流程",
        "- 安防方向：负责驱动、中间件与应用层开发，涵盖音视频采集处理、无线连接（Wi-Fi/Mesh/BLE）与本地智能分析等核心模块；负责低功耗、长续航优化",
        "- 母婴方向：负责 MCU 控制逻辑、状态机与外设驱动开发：负责电机/泵/加热/传感器等执行器协同控制；参与 RTOS 实时系统方案设计与移植开发",
        "任职要求：",
        "- 2024—2026 届本科及以上学历，计算机、软件工程、电子、通信、... 查看更多",
        "安克创新科技股份有限公司",
        "已上市 · 1000-9999人 · 智能硬件/消费电子",
        "BOSS安全提示",
        "该职位要求发布者招聘用户做出任何要求求职者出资交纳的保证金行为均属违法行为…",
        "立即沟通",
    )

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `shot1 fields`() {
        val f = JdParser.parse(shot1)
        assertEquals("嵌入式软件工程师", f.title)
        assertEquals("15-30K·16薪", f.salary)
        assertEquals(15, f.salaryMinK)
        assertEquals(30, f.salaryMaxK)
        assertEquals(16, f.salaryMonths)
        assertEquals("深圳", f.city)
        assertEquals("宝安区", f.district)
        assertEquals("新安", f.area)
        assertEquals("1-3年", f.experience)
        assertEquals("本科", f.education)
        assertEquals("来女士", f.hrName)
        assertEquals("Anker", f.hrCompany)
        assertEquals("招聘HR", f.hrTitle)
        assertEquals("安克创新科技股份有限公司", f.company)
        assertEquals("已上市", f.companyStage)
        assertEquals("1000-9999人", f.companyScale)
        assertEquals("智能硬件/消费电子", f.companyIndustry)
        assertTrue(f.usable)
        // 正文：到公司卡为止
        val jd = f.jdText ?: ""
        assertTrue(jd.contains("岗位职责"))
        assertTrue(jd.contains("无线连接"))
        assertTrue(!jd.contains("安克创新科技股份有限公司"))
        assertTrue(!jd.contains("BOSS安全提示"))
        assertTrue(!jd.contains("立即沟通"))
        assertTrue(f.responsibilities.isNotEmpty())
        assertTrue(f.requirements.isNotEmpty())
    }

    // ============ 截图 4：嵌入式软件工程师 (MCU) 20-40K·15薪，含技能标签 ============
    private val shot4 = lines(
        "嵌入式软件工程师",
        "(MCU) 20-40K·15薪",
        "深圳·宝安区",
        "3-5年 本科",
        "何女士",
        "破壳创想 · 入职招聘专员",
        "今日活跃",
        "职位详情",
        "RTOS C 通信相关专业 机械设计制造相关专业 嵌入式软件开发经验 ARM开发 计算机相关专业",
        "岗位职责:",
        "1、算法开发与移植：负责 MCU 平台（如 ARM Cortex-M 系列）的应用程序开发与维护，涵盖",
        "GPIO、UART、SPI、I2C、CAN 通信等外设接口，以及各类传感器、通信模块的精准控制与数据通信;",
        "2、RTOS 系统设计及优化：基于 FreeRTOS、RT-Thread 或 uC/OS 等实时操作系统进行系统架构设计，确保系统的高实时性与稳定可控性；",
        "3、业务框架开发：主持嵌入式业务软件框架的设计与迭代，实现产品核心业务逻辑，并负责系统功耗策略的落实与深度优化；",
        "4、系统级联调测试：配合硬件工程师进行板级系统联调，熟练使用示波器、逻辑分析仪等工具解决软硬件兼容性问题；主导系统压力测试及故障诊断（如死锁、内存泄漏等）的排查与闭环。",
        "任职要求:",
        "1、学历与经验：计算机、电子信息、自动化等相关专业本科及以上学历，具备3年以... 查看更多",
        "深圳破壳创智科技有限公司",
        "20-99人 · 智能硬件/消费电子",
        "BOSS安全提示",
        "立即沟通",
    )

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `shot4 fields`() {
        val f = JdParser.parse(shot4)
        assertEquals("嵌入式软件工程师(MCU)", f.title)
        assertEquals("20-40K·15薪", f.salary)
        assertEquals(20, f.salaryMinK)
        assertEquals(40, f.salaryMaxK)
        assertEquals("深圳", f.city)
        assertEquals("宝安区", f.district)
        assertNull(f.area)
        assertEquals("3-5年", f.experience)
        assertEquals("本科", f.education)
        assertEquals("何女士", f.hrName)
        // 版式 B：HR 行与公司行分开
        assertEquals("破壳创想", f.hrCompany)
        assertEquals("入职招聘专员", f.hrTitle)
        assertEquals("深圳破壳创智科技有限公司", f.company)
        assertNull(f.companyStage)
        assertEquals("20-99人", f.companyScale)
        // 技能标签
        assertTrue(f.skills.contains("RTOS"))
        assertTrue(f.skills.contains("C"))
        assertTrue(f.skills.contains("ARM开发"))
        assertTrue(f.skills.contains("嵌入式软件开发经验"))
        assertTrue(f.requirements.isNotEmpty())
    }

    // ============ 截图 3：嵌入式 Linux 应用工程师 13-16K·13薪，含【公司福利】 ============
    private val shot3 = lines(
        "嵌入式 Linux 应用工程师 13-16K·13薪",
        "深圳·宝安区·西乡",
        "1-3年 本科",
        "谭女士",
        "深圳奇境绿色科技有限公司 · 招聘者",
        "职位详情",
        "岗位职责：",
        "(1) 基于Linux系统设计与开发测试程序、测试用例，验证产品功能、并找出产品问题点；",
        "(2) 负责基于Linux平台的系统驱动程序开发、测试与维护；",
        "(3) 根据公司技术文档规范编写相应的开发文档;",
        "(4) 负责批量生产检测专用程序的设计与开发；",
        "任职要求：",
        "(1) 本科学历，电子等相关专业，1年或以上工作经验(非单片机)；",
        "(2) 熟练掌握Linux下的socket编程，多线程编程，进程间通信等；",
        "(3) 熟练使用ARM下Linux编译以及调试工具；",
        "(4) 熟悉软件开发流程，具有良好的编程习惯和文档撰写能力；",
        "(5) 熟悉I2C、SPI、UART、网络、视频、LCD、音频等常见驱动开发；",
        "【公司信息】公司位于深圳，拥有独立的研发与生产团队。",
        "【公司福利】双休+入职买五险一金+每月全勤奖300元+年度员工旅游+定期体检+节日福利+带薪年假",
        "深圳奇境绿色科技有限公司",
        "已上市 · 500-999人 · 智能硬件/消费电子",
        "BOSS安全提示",
        "立即沟通",
    )

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `shot3 fields`() {
        val f = JdParser.parse(shot3)
        assertEquals("嵌入式Linux应用工程师", f.title)
        assertEquals("13-16K·13薪", f.salary)
        assertEquals(13, f.salaryMinK)
        assertEquals(16, f.salaryMaxK)
        assertEquals(13, f.salaryMonths)
        assertEquals("深圳", f.city)
        assertEquals("宝安区", f.district)
        assertEquals("西乡", f.area)
        assertEquals("1-3年", f.experience)
        assertEquals("本科", f.education)
        // 版式 B：名行 + 公司·头衔行
        assertEquals("谭女士", f.hrName)
        assertEquals("深圳奇境绿色科技有限公司", f.hrCompany)
        assertEquals("招聘者", f.hrTitle)
        assertEquals("深圳奇境绿色科技有限公司", f.company)
        assertEquals("已上市", f.companyStage)
        assertEquals("500-999人", f.companyScale)
        // 职责/要求按 (n) 序号条目提取
        assertEquals(4, f.responsibilities.size)
        assertEquals(5, f.requirements.size)
        assertTrue(f.responsibilities[0].startsWith("基于Linux系统设计"))
        assertTrue(f.requirements[0].startsWith("本科学历"))
        // 福利提取（评分器福利维度）
        assertTrue(f.welfare.contains("双休"))
        assertTrue(f.welfare.contains("五险一金"))
        assertTrue(f.welfare.contains("带薪年假"))
    }

    // ============ 评分：口径对齐 match_score.py ============
    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `score matches match_score py`() {
        val f = JdParser.parse(shot1)
        // 全配置 + 关键词命中（shot1 无福利信息 → 福利分不加）：25+25+20+15+10 = 95
        val c1 = JdScore.Criteria(city = "深圳", salary = "10-20K", experience = "1-3年", education = "本科", query = "嵌入式")
        assertEquals(95, JdScore.score(f, c1).score)
        // 薪资低于预期（期望 40K 起步）：25→0，其余不变
        val c2 = JdScore.Criteria(city = "深圳", salary = "40-50K", experience = "1-3年", education = "本科", query = "嵌入式")
        val r2 = JdScore.score(f, c2)
        assertEquals(70, r2.score)
        assertTrue(r2.mismatches.contains("薪资低于预期"))
        // 岗位要求（本科）低于期望（博士）不算不匹配；岗位高于期望（大专）才算
        val c3 = JdScore.Criteria(education = "大专")
        val r3 = JdScore.score(f, c3)
        assertTrue(r3.mismatches.contains("学历低于要求"))
        // 无期望配置时只加福利分（福利为空时 0）
        val fNoWelfare = f.copy(welfare = emptyList())
        assertEquals(0, JdScore.score(fNoWelfare, JdScore.Criteria()).score)
    }

    // ============ 噪声过滤 ============
    /**
     * noise。
     */
    @Test
    fun `noise filtering`() {
        assertTrue(JdParser.isNoise(JdLine("立即沟通")))
        assertTrue(JdParser.isNoise(JdLine("你的竞争力分析")))
        assertTrue(JdParser.isNoise(JdLine("BOSS安全提示")))
        assertTrue(JdParser.isNoise(JdLine("今日活跃·刚改")))
        assertTrue(!JdParser.isNoise(JdLine("任职要求：")))
        assertTrue(!JdParser.isNoise(JdLine("负责嵌入式软件方案设计与开发")))
    }

    // ============ 边角 ============
    /**
     * 从文本中提取薪资与职位。
     */
    @Test
    fun `salary parsing edge cases`() {
        // 「20-40K」无薪月数
        val r = JdParser.findSalaryAndTitle(lines("测试岗 20-40K", "其它"))
        assertEquals("20-40K", r!!.salary)
        assertNull(r.months)
        // 空输入
        assertNull(JdParser.findSalaryAndTitle(emptyList()))
        assertTrue(JdParser.parse(emptyList()).let { !it.usable })
    }
}
