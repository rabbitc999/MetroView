package com.rabbitc.subway.jd.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 录制场景回放（对应 dsh 的 snapshot / replay 场景层）。
 *
 * 场景目录里的 jsonl 就是真实会话日志格式；`expected.json` 是人工审过的
 * golden 视图。新增场景只要放两个文件，不需要再写 Kotlin 断言；
 * 改投影/压缩语义时这里会第一时间变红。
 */
class ScenarioReplayTest {

    /**
     * expected。
     */
    @Serializable
    private data class Expected(
        val surface: List<String>,
        val transcript: List<String>,
        val surfaceSeqs: List<Long>,
        val activeLockSeq: Long? = null,
        val pressureTokens: Int,
        val images: List<List<String>> = emptyList(),
        val lastPairBalanced: Boolean? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scenarioDir: File by lazy {
        File(javaClass.getResource("/jdchat/scenarios")!!.toURI())
    }

    /**
     * fixtures。
     */
    private fun fixtures(): List<File> =
        scenarioDir.listFiles { f -> f.isFile && f.extension == "jsonl" }!!
            .sortedBy { it.name }

    /**
     * expected。
     */
    private fun expected(): Map<String, Expected> =
        json.decodeFromString(scenarioDir.resolve("expected.json").readText(Charsets.UTF_8))

    /**
     * every。
     */
    @Test
    fun `every recorded scenario replays to its golden surface`() {
        val expected = expected()
        for (fixture in fixtures()) {
            val name = fixture.nameWithoutExtension
            val exp = expected[name] ?: error("场景 $name 没有 expected.json 条目")
            val file = File.createTempFile("scenario-$name", ".jsonl").also { it.delete() }
            file.writeText(fixture.readText(Charsets.UTF_8), Charsets.UTF_8)

            val log = EventLog(file)
            val surface = foldSurface(log.events)
            val transcript = appendOnlyMessages(log.events)

            assertEquals("$name 事件 seq 必须从 1 连续", (1L..log.events.size.toLong()).toList(), log.events.map { it.seq })
            assertEquals("$name surface 文本", exp.surface, surface.modelMessages().map { it.text })
            assertEquals("$name surface seq", exp.surfaceSeqs, surface.nodes.map { it.seq })
            assertEquals("$name 用户 transcript", exp.transcript, transcript.map { it.text })
            assertEquals("$name 可见图片名", exp.images, surface.nodes.map { it.message.images })
            assertEquals("$name 压力读数", exp.pressureTokens, TokenMeter.surface(surface))

            val lock = log.activeLock()
            assertEquals("$name 事务锁", exp.activeLockSeq, lock?.seq)
            exp.lastPairBalanced?.let {
                assertEquals("$name 工具配对边界", it, toolPairingBalancedAt(log.events, log.lastSeq))
            }

            // 图片走 spill：日志只记文件名，绝不落 base64
            assertFalse("$name 日志不应含 base64", fixture.readText(Charsets.UTF_8).contains("base64"))
        }
    }

    /**
     * corpus。
     */
    @Test
    fun `corpus has no orphan fixture or expectation`() {
        val names = fixtures().map { it.nameWithoutExtension }.toSet()
        val expectedNames = expected().keys
        assertEquals("fixture 与 expected 必须一一对应", expectedNames, names)
        assertTrue("场景语料不能为空", names.isNotEmpty())
    }

    /**
     * live。
     */
    @Test
    fun `live append after replay never rewrites recorded bytes`() {
        for (fixture in fixtures()) {
            val file = File.createTempFile("scenario-append", ".jsonl").also { it.delete() }
            val raw = fixture.readText(Charsets.UTF_8)
            file.writeText(raw, Charsets.UTF_8)
            val log = EventLog(file)
            log.append(SessionEvent.USER, ChatMsg("user", "新增一条"), SurfaceOp.append())

            assertTrue("${fixture.name} 追加必须保留原始字节", file.readText(Charsets.UTF_8).startsWith(raw))
            assertEquals(log.lastSeq, log.events.size.toLong())
        }
    }
}
