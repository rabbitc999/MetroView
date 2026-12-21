package com.rabbitc.subway.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 版本比较是这段逻辑里唯一会「悄悄判错」的地方：
 * 判新了会天天弹窗，判旧了等于没有更新通道。所以单独钉几条。
 */
class UpdateCheckerTest {

    /**
     * 标签。
     */
    @Test
    fun `tag 带 v 前缀也能比`() {
        assertTrue(UpdateChecker.isNewer("v1.2.0", "1.0.0"))
        assertTrue(UpdateChecker.isNewer("v1.0.0", "0.9.9"))
    }

    /**
     * 本机版本带。
     */
    @Test
    fun `本机版本带 flavor 后缀时按数字段比较`() {
        // versionName 实际是 1.0.0-full / 1.0.0-lite
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0.0-full"))
        assertTrue(UpdateChecker.isNewer("v1.0.1", "1.0.0-lite"))
    }

    /**
     * 按数字比而不是按字符串比。
     */
    @Test
    fun `按数字比而不是按字符串比`() {
        assertTrue(UpdateChecker.isNewer("v1.10.0", "1.9.0"))
        assertTrue(UpdateChecker.isNewer("v1.2.0", "1.10.0").not())
    }

    /**
     * 位数不同时缺失位按。
     */
    @Test
    fun `位数不同时缺失位按 0 算`() {
        assertFalse(UpdateChecker.isNewer("v1.0", "1.0.1"))
        assertTrue(UpdateChecker.isNewer("v1.0.1", "1.0"))
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0"))
    }

    /**
     * 远端解析不出数字时不误报。
     */
    @Test
    fun `远端解析不出数字时不误报`() {
        assertFalse(UpdateChecker.isNewer(null, "1.0.0"))
        assertFalse(UpdateChecker.isNewer("", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("nightly", "1.0.0"))
    }

    // ==================== 发行版资产挑选 ====================

    private val release = """
        {"tag_name":"v1.2.0","html_url":"https://github.com/rabbitc999/MetroAndroid/releases/tag/v1.2.0",
         "assets":[
           {"name":"app-full-release.apk","browser_download_url":"https://x/full.apk"},
           {"name":"app-lite-release.apk","browser_download_url":"https://x/lite.apk"},
           {"name":"notes.txt","browser_download_url":"https://x/notes.txt"}
         ]}
    """.trimIndent()

    /**
     * lite。
     */
    @Test
    fun `lite 版挑 lite 包，full 版挑 full 包`() {
        val root = com.google.gson.JsonParser.parseString(release).asJsonObject
        assertEquals("https://x/lite.apk", UpdateChecker.pickApk(root, "lite"))
        assertEquals("https://x/full.apk", UpdateChecker.pickApk(root, "full"))
    }

    /**
     * tiny。
     */
    @Test
    fun `tiny 版挑 tiny 包，不会被当成 full`() {
        val json = """
            {"assets":[
              {"name":"MetroAndroid-1.0.1-full.apk","browser_download_url":"https://x/full.apk"},
              {"name":"MetroAndroid-1.0.1-lite.apk","browser_download_url":"https://x/lite.apk"},
              {"name":"MetroAndroid-1.0.1-tiny.apk","browser_download_url":"https://x/tiny.apk"}
            ]}
        """.trimIndent()
        val root = com.google.gson.JsonParser.parseString(json).asJsonObject
        assertEquals("https://x/tiny.apk", UpdateChecker.pickApk(root, "tiny"))
        // 只有 full / lite 时，tiny 退回第一个，不会去抓别的怪东西
        val twoOnly = com.google.gson.JsonParser.parseString(release).asJsonObject
        assertEquals("https://x/full.apk", UpdateChecker.pickApk(twoOnly, "tiny"))
    }

    /**
     * 没有同名包时退回第一个。
     */
    @Test
    fun `没有同名包时退回第一个 apk，没有 apk 时返回空`() {
        val onlyLite = com.google.gson.JsonParser
            .parseString("""{"assets":[{"name":"app.apk","browser_download_url":"https://x/only.apk"}]}""")
            .asJsonObject
        assertEquals("https://x/only.apk", UpdateChecker.pickApk(onlyLite, "full"))

        val noApk = com.google.gson.JsonParser
            .parseString("""{"assets":[{"name":"notes.txt","browser_download_url":"https://x/n.txt"}]}""")
            .asJsonObject
        assertNull(UpdateChecker.pickApk(noApk, "full"))

        val noAssets = com.google.gson.JsonParser.parseString("""{"tag_name":"v1"}""").asJsonObject
        assertNull(UpdateChecker.pickApk(noAssets, "full"))
    }
}
