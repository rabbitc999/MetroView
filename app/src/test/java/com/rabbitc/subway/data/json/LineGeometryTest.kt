package com.rabbitc.subway.data.json

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `lines[id].geometry` 有两种写法，解析层必须都认：
 *
 * - 老口径 `"polyline"`（字符串）——广州东环城际等还没生成轨道数据的线；
 * - 新口径 `{tracks, spans}`（对象）——§13 的线级实测轨道图。
 *
 * 这里钉住「两种都能解析、写回后还能再解析」，
 * 免得哪天把适配器改坏，整个城市的 JSON 直接解析失败。
 */
class LineGeometryTest {

    private val gson = Gson()

    /**
     * 字符串。
     */
    @Test
    fun `字符串 polyline 仍能解析`() {
        val line = gson.fromJson("""{"name":"S2","geometry":"polyline"}""", Line::class.java)
        assertNotNull(line.geometry)
        assertTrue(line.geometry.polyline)
        assertNull(line.geometry.tracks)
    }

    /**
     * 对象形态解析出轨道与区间。
     */
    @Test
    fun `对象形态解析出轨道与区间`() {
        val json = """
            {"name":"首都机场线","geometry":{
              "tracks":[{"id":"T1","path":[[116.41,39.94],[116.42,39.95]],"length_km":1.5}],
              "spans":[{"track":"T1","from":"北新桥","to":"东直门","from_km":0.0,"to_km":1.5}]
            }}
        """.trimIndent()
        val line = gson.fromJson(json, Line::class.java)
        val g = line.geometry
        assertNotNull(g)
        assertEquals(1, g.tracks.size)
        assertEquals("T1", g.tracks[0].id)
        assertEquals(1.5, g.tracks[0].lengthKm, 1e-9)
        assertEquals(2, g.tracks[0].path.size)
        assertEquals(116.41, g.tracks[0].path[0][0], 1e-9)
        assertEquals(1, g.spans.size)
        assertEquals("东直门", g.spans[0].to)
        assertEquals(1.5, g.spans[0].toKm, 1e-9)
    }

    /**
     * 没有。
     */
    @Test
    fun `没有 geometry 字段时为 null`() {
        val line = gson.fromJson("""{"name":"1号线"}""", Line::class.java)
        assertNull(line.geometry)
    }

    /**
     * 对象写回再解析内容不变。
     */
    @Test
    fun `对象写回再解析内容不变`() {
        val src = """
            {"name":"S2","geometry":{"polyline":true,
              "tracks":[{"id":"T1","path":[[116.1,40.2],[116.2,40.3]],"length_km":2.25}],
              "spans":[{"track":"T1","from":"南口","to":"八达岭","from_km":0.0,"to_km":2.25}]}}
        """.trimIndent()
        val line = gson.fromJson(src, Line::class.java)
        val json = gson.toJson(line)
        val again = gson.fromJson(json, Line::class.java)
        assertTrue(again.geometry.polyline)
        assertEquals(1, again.geometry.tracks.size)
        assertEquals("南口", again.geometry.spans[0].from)
        assertEquals(2.25, again.geometry.spans[0].toKm, 1e-9)
    }
}
