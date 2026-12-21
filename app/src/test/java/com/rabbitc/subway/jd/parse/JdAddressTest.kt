package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 地址兜底：标签 / 换行标签 / 街道级整行 / 拒绝行政区与无关信息。 */
class JdAddressTest {

    /**
     * labeled。
     */
    @Test
    fun `labeled address wins`() {
        val text = "职位：嵌入式\n工作地址：深圳市南山区科技园 1 栋 6 楼\n薪资：15-25K"
        assertEquals("深圳市南山区科技园 1 栋 6 楼", JdAddress.extract(text))
    }

    /**
     * 标签。
     */
    @Test
    fun `label with value on next line`() {
        val text = "公司地址：\n深圳宝安区雪花科创城润智研发中心 1 栋\nBOSS 安全提示"
        assertEquals("深圳宝安区雪花科创城润智研发中心 1 栋", JdAddress.extract(text))
    }

    /**
     * unlabeled。
     */
    @Test
    fun `unlabeled street line is scored`() {
        val text = "嵌入式软件工程师\n深圳·宝安区·西乡\n深圳宝安区雪花科创城润智研发中心 1 栋 6 楼\n15-25K"
        assertEquals("深圳宝安区雪花科创城润智研发中心 1 栋 6 楼", JdAddress.extract(text))
    }

    /**
     * pure。
     */
    @Test
    fun `pure district is not a detailed address`() {
        assertNull(JdAddress.extract("深圳·南山区·西乡\n薪资：15-25K"))
    }

    /**
     * 薪资。
     */
    @Test
    fun `salary and requirement lines are rejected`() {
        val text = "薪资：15-25K\n任职要求：熟悉深圳南山区渠道，能出差\n福利：五险一金"
        assertNull(JdAddress.extract(text))
    }
}
