package com.rabbitc.subway.jd.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 城市 / 区 / 商圈：城市行、详细地址、模型缺字段三种来源都要能补齐。 */
class JdPlaceTest {

    /**
     * address。
     */
    @Test
    fun `address supplies city district and area`() {
        val p = JdPlace.fromAddress("深圳宝安区雪花科创城润智研发中心 1 栋 6 楼")
        assertEquals("深圳", p.city)
        assertEquals("宝安区", p.district)
        assertEquals("雪花科创城", p.area)
    }

    /**
     * province。
     */
    @Test
    fun `province prefixed address keeps city without suffix`() {
        val p = JdPlace.fromAddress("广东省深圳市南山区科技园 1 栋")
        assertEquals("深圳", p.city)
        assertEquals("南山区", p.district)
        assertEquals("科技园", p.area)
    }

    /**
     * 城市。
     */
    @Test
    fun `city line supplies district and business area`() {
        val p = JdPlace.fromText("嵌入式工程师\n深圳·南山区·西乡\n15-25K")
        assertEquals("深圳", p.city)
        assertEquals("南山区", p.district)
        assertEquals("西乡", p.area)
    }

    /**
     * 标记任务完成并收尾。
     */
    @Test
    fun `complete keeps existing fields and fills only blanks`() {
        val p = JdPlace.complete(
            city = "深圳",
            district = null,
            area = null,
            address = "深圳宝安区雪花科创城 1 栋",
            rawText = null,
        )
        assertEquals("深圳", p.city)
        assertEquals("宝安区", p.district)
        assertEquals("雪花科创城", p.area)
    }

    /**
     * 标记任务完成并收尾。
     */
    @Test
    fun `no place information returns nulls`() {
        val p = JdPlace.complete(null, null, null, null, "薪资：15-25K")
        assertNull(p.city)
        assertNull(p.district)
        assertNull(p.area)
    }
}
