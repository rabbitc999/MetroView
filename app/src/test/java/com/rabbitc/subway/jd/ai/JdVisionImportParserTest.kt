package com.rabbitc.subway.jd.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 图片导入的结构化字段解析：公司、地址、薪资、标签都要从模型 JSON 落进 JdFields。 */
class JdVisionImportParserTest {

    /**
     * parses。
     */
    @Test
    fun `parses company address and structured fields from model json`() {
        val output = """
            ```json
            {
              "rawText": "嵌入式软件工程师\n安克创新科技股份有限公司\n15-25K\n深圳·南山区",
              "title": "嵌入式软件工程师",
              "company": "安克创新科技股份有限公司",
              "salary": "15-25K·13薪",
              "salaryMinK": 15,
              "salaryMaxK": 25,
              "salaryMonths": 13,
              "city": "深圳",
              "district": "南山区",
              "area": "西乡",
              "address": "宝安区雪花科创城 1 栋 6 楼",
              "experience": "1-3年",
              "education": "本科",
              "companyStage": "已上市",
              "companyScale": "1000-9999人",
              "companyIndustry": "智能硬件",
              "companyWebsite": "https://example.com",
              "jobType": "全职",
              "department": "研发部",
              "headcount": "招 2 人",
              "workSchedule": "双休",
              "publishedAt": "3 天前",
              "deadline": "2026-12-31",
              "skills": ["C", "FreeRTOS"],
              "responsibilities": ["负责固件开发"],
              "requirements": ["熟悉 C 语言"],
              "welfare": ["五险一金", "双休"]
            }
            ```
        """.trimIndent()

        val result = JdVisionImportParser.parse(output)

        assertEquals("嵌入式软件工程师", result.fields.title)
        assertEquals("安克创新科技股份有限公司", result.fields.company)
        assertEquals("宝安区雪花科创城 1 栋 6 楼", result.fields.address)
        assertEquals("15-25K·13薪", result.fields.salary)
        assertEquals(15, result.fields.salaryMinK)
        assertEquals(25, result.fields.salaryMaxK)
        assertEquals(13, result.fields.salaryMonths)
        assertEquals("深圳", result.fields.city)
        assertEquals("南山区", result.fields.district)
        assertEquals("西乡", result.fields.area)
        assertEquals("已上市", result.fields.companyStage)
        assertEquals("1000-9999人", result.fields.companyScale)
        assertEquals("智能硬件", result.fields.companyIndustry)
        assertEquals("https://example.com", result.fields.companyWebsite)
        assertEquals("全职", result.fields.jobType)
        assertEquals("研发部", result.fields.department)
        assertEquals("招 2 人", result.fields.headcount)
        assertEquals("双休", result.fields.workSchedule)
        assertEquals("3 天前", result.fields.publishedAt)
        assertEquals("2026-12-31", result.fields.deadline)
        assertEquals(listOf("C", "FreeRTOS"), result.fields.skills)
        assertEquals(listOf("负责固件开发"), result.fields.responsibilities)
        assertEquals(listOf("熟悉 C 语言"), result.fields.requirements)
        assertEquals(listOf("五险一金", "双休"), result.fields.welfare)
        assertTrue(result.rawText.contains("安克创新"))
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `missing raw text is rebuilt from structured fields`() {
        val result = JdVisionImportParser.parse(
            """{"title":"Android 开发","company":"测试公司","salary":"20-30K","address":"南山区科技园"}""",
        )
        assertEquals("测试公司", result.fields.company)
        assertEquals("南山区科技园", result.fields.address)
        assertTrue(result.rawText.contains("测试公司"))
        assertTrue(result.rawText.contains("南山区科技园"))
    }

    /**
     * local。
     */
    @Test
    fun `local address extraction fills a null model address`() {
        val output = """
            {"rawText":"嵌入式工程师\n工作地址：深圳市南山区科技园 1 栋\n薪资：15-25K","title":"嵌入式工程师","company":"测试公司","salary":"15-25K","address":null}
        """.trimIndent()
        val result = JdVisionImportParser.parse(output)
        assertEquals("深圳市南山区科技园 1 栋", result.fields.address)
    }

    /**
     * address。
     */
    @Test
    fun `address fills missing city district and area`() {
        val output = """
            {"rawText":"嵌入式工程师\n15-25K","title":"嵌入式工程师","company":"测试公司","salary":"15-25K","address":"深圳宝安区雪花科创城 1 栋","city":null,"district":null,"area":null}
        """.trimIndent()
        val result = JdVisionImportParser.parse(output)
        assertEquals("深圳", result.fields.city)
        assertEquals("宝安区", result.fields.district)
        assertEquals("雪花科创城", result.fields.area)
    }

    /**
     * 把原始数据解析为内部模型。
     */
    @Test
    fun `non json output falls back to local text parser`() {
        val text = "Android 开发工程师\n公司：某某科技\n薪资：20-30K\n深圳·南山区"
        val result = JdVisionImportParser.parse(text)
        assertEquals(text, result.rawText)
        assertTrue(result.fields.title != null || result.fields.salary != null)
    }
}
