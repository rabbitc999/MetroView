package com.rabbitc.subway.jd.chat

import com.rabbitc.subway.jd.ai.AiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 上下文引擎的离线单测：不调模型，只验证日志、投影、计量与压缩的确定性。 */
class ContextEngineTest {

    /**
     * 日志。
     */
    private fun log(): EventLog = EventLog(File.createTempFile("jdchat", ".jsonl").also { it.delete() })

    /**
     * fake客户端。
     */
    private fun fakeClient(): AiClient = object : AiClient() {
        /**
         * 标记任务完成并收尾。
         *
         * @param endpoint endpoint 参数
         * @param messages messages 参数
         */
        override fun complete(endpoint: com.rabbitc.subway.jd.parse.AiConfig, messages: List<Message>): String =
            "摘要：保留了关键事实与待办。"
    }

    /**
     * 追加。
     */
    @Test
    fun `append events project to surface in order`() {
        val l = log()
        l.append(SessionEvent.SYSTEM, ChatMsg("system", "系统指令"), SurfaceOp.append())
        l.append(SessionEvent.USER, ChatMsg("user", "问题一"), SurfaceOp.append())
        l.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "回答一"), SurfaceOp.append())

        val surface = foldSurface(l.events)
        assertEquals(3, surface.size())
        assertEquals(listOf("系统指令", "问题一", "回答一"), surface.modelMessages().map { it.text })
    }

    /**
     * replacement。
     */
    @Test
    fun `replacement shadows range but raw log keeps originals`() {
        val l = log()
        l.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        val a = l.append(SessionEvent.USER, ChatMsg("user", "一"), SurfaceOp.append())
        val b = l.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "二"), SurfaceOp.append())
        l.append(SessionEvent.USER, ChatMsg("user", "摘要", MsgSource.COMPACTION), SurfaceOp.replace(a.seq, b.seq))

        val surface = foldSurface(l.events)
        assertEquals(2, surface.size())
        assertEquals("摘要", surface.modelMessages()[1].text)
        // 原始事件仍在日志，transcript 不丢用户看到的内容
        assertEquals(listOf("系统", "一", "二"), appendOnlyMessages(l.events).map { it.text })
    }

    /**
     * injected。
     */
    @Test
    fun `injected source is distinguishable from direct user message`() {
        val l = log()
        l.append(SessionEvent.USER, ChatMsg("user", "注入上下文", MsgSource.INJECTED), SurfaceOp.append())
        l.append(SessionEvent.USER, ChatMsg("user", "直接输入", MsgSource.USER), SurfaceOp.append())
        val msgs = foldSurface(l.events).modelMessages()
        assertEquals(MsgSource.INJECTED, msgs[0].source)
        assertEquals(MsgSource.USER, msgs[1].source)
    }

    /**
     * token。
     */
    @Test
    fun `token meter uses fixed four-char heuristic`() {
        val msg = ChatMsg("user", "一二三四五六七八") // 8 chars => 2 tokens + overhead
        val expected = kotlin.math.ceil(8 / 4.0).toInt() + TokenMeter.ROLE_OVERHEAD + TokenMeter.BLOCK_OVERHEAD
        assertEquals(expected, TokenMeter.message(msg))
    }

    /**
     * compact。
     */
    @Test
    fun `compact policy default threshold and retain`() {
        val p = CompactPolicy(windowTokens = 1000, outputReserve = 100, headroomTokens = 100)
        assertEquals(800, p.threshold)
        assertEquals(144, p.retainTokens)
    }

    /**
     * compaction。
     */
    @Test
    fun `compaction writes start summary replace end and keeps raw log`() {
        val l = log()
        l.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        repeat(12) { i ->
            l.append(SessionEvent.USER, ChatMsg("user", "这是第 $i 条比较长的对话内容用于撑起 token 压力"), SurfaceOp.append())
            l.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "回答 $i"), SurfaceOp.append())
        }
        val before = l.events.size
        val engine = CompactionEngine(l, fakeClient(), com.rabbitc.subway.jd.parse.AiConfig(),
            CompactPolicy(windowTokens = 1000, outputReserve = 100, headroomTokens = 100))
        val result = engine.compactIfNeeded(force = true)

        assertTrue(result != null)
        val types = l.events.map { it.type }
        assertTrue(types.contains(SessionEvent.COMPACT_START))
        assertTrue(types.contains(SessionEvent.COMPACT_SUMMARY))
        assertTrue(types.contains(SessionEvent.COMPACT_END))
        assertTrue(l.events.size > before)
        assertFalse("压缩后 surface 应缩小", foldSurface(l.events).size() >= 25)
        // 事务锁已释放
        assertEquals(null, l.activeLock())
    }

    /**
     * tool。
     */
    @Test
    fun `tool pairing boundary rejects split tool call`() {
        val l = log()
        l.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "调用 tool_call: search"), SurfaceOp.append())
        assertFalse(toolPairingBalancedAt(l.events, l.lastSeq))
        l.append(SessionEvent.TOOL_RESULT, ChatMsg("tool", "结果"), SurfaceOp.append())
        assertTrue(toolPairingBalancedAt(l.events, l.lastSeq))
    }
}
