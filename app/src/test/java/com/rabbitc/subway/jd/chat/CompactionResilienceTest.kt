package com.rabbitc.subway.jd.chat

import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.parse.AiConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 具名故障回归（对应 dsh 的 CBR-001 这类编号用例）。
 *
 * 每个用例固定一种真实会踩的失败模式；改压缩事务、溢出恢复或工具配对时，
 * 先看这里哪一条变红。编号同时出现在测试名里，便于在报告里定位。
 */
class CompactionResilienceTest {

    /**
     * temp日志。
     */
    private fun tempLog(): EventLog =
        EventLog(File.createTempFile("jdresilience", ".jsonl").also { it.delete() })

    /**
     * 历史日志。
     *
     * @param pairs pairs 参数
     * @param chars chars 参数
     */
    private fun historyLog(pairs: Int = 4, chars: Int = 100): EventLog {
        val log = tempLog()
        log.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        repeat(pairs) { i ->
            log.append(SessionEvent.USER, ChatMsg("user", "历史 $i " + "x".repeat(chars)), SurfaceOp.append())
            log.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "回答 $i " + "y".repeat(chars)), SurfaceOp.append())
        }
        return log
    }

    /**
     * compactpolicy。
     */
    private fun compactPolicy() = CompactPolicy(
        windowTokens = 1000, outputReserve = 100, headroomTokens = 0,
        thresholdRatio = 1.0, retainRatio = 0.02,
    )

    /**
     * enginepolicy。
     */
    private fun enginePolicy() = CompactPolicy(
        windowTokens = 10_000, outputReserve = 100, headroomTokens = 0,
        thresholdRatio = 1.0, retainRatio = 0.02,
    )

    /**
     * fake客户端。
     */
    private class FakeClient(
        private val onComplete: (List<AiClient.Message>) -> String = { "短摘要" },
        private val onStream: (Int, List<AiClient.Message>) -> String,
    ) : AiClient() {
        var streamCalls = 0
        /**
         * 标记任务完成并收尾。
         *
         * @param endpoint endpoint 参数
         * @param messages messages 参数
         */
        override fun complete(endpoint: AiConfig, messages: List<Message>): String = onComplete(messages)
        /**
         * 流式调用聊天接口并回调增量文本。
         */
        override fun streamChat(
            endpoint: AiConfig,
            messages: List<Message>,
            onDelta: (String) -> Boolean,
        ): String {
            streamCalls++
            return onStream(streamCalls, messages)
        }
    }

    /**
     * 图片store。
     */
    private fun imageStore(): ChatImageStore =
        ChatImageStore(File.createTempFile("jdimg", "").also { it.delete(); it.mkdirs() })

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-001 summary failure releases lock and leaves surface untouched`() {
        val log = historyLog()
        val before = foldSurface(log.events)
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String =
                throw IllegalStateException("summarizer down")
        }

        val result = CompactionEngine(log, client, AiConfig(), compactPolicy()).compactIfNeeded(force = true)

        assertNull("失败不能返回成功", result)
        assertNull("事务锁必须释放", log.activeLock())
        val end = log.events.last()
        assertEquals(SessionEvent.COMPACT_END, end.type)
        assertEquals("summarizer down", end.error)
        assertFalse("失败不能写检查点", log.events.any { it.surfaceOp?.op == "replace" })
        assertEquals("失败不能改可见视图", before, foldSurface(log.events))
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-002 summary not shorter is rejected without checkpoint`() {
        val log = historyLog()
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "x".repeat(50_000)
        }

        val result = CompactionEngine(log, client, AiConfig(), compactPolicy()).compactIfNeeded(force = true)

        assertNull(result)
        assertNull(log.activeLock())
        assertEquals("SUMMARY_NOT_SHORTER", log.events.last().error)
        assertFalse(log.events.any { it.type == SessionEvent.COMPACT_SUMMARY })
        assertFalse(log.events.any { it.surfaceOp?.op == "replace" })
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-003 crash leaves start lock and blocks a second compaction`() {
        val log = historyLog()
        val crashed = log.append(SessionEvent.COMPACT_START, turn = 9)
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "短摘要"
        }
        val engine = CompactionEngine(log, client, AiConfig(provider = "deepseek", model = "deepseek-chat"), compactPolicy())

        assertNull("有未匹配 start 时不能再压", engine.compactIfNeeded(force = true))
        assertEquals("不能叠加第二个 start", 1, log.events.count { it.type == SessionEvent.COMPACT_START })
        assertEquals(crashed.seq, log.activeLock()!!.seq)

        log.append(SessionEvent.COMPACT_END, turn = 9)
        val result = engine.compactIfNeeded(force = true)
        assertNotNull("人工收尾后应恢复", result)
        assertNull(log.activeLock())
        val summary = log.events.first { it.type == SessionEvent.COMPACT_SUMMARY }
        assertEquals("deepseek", summary.provider)
        assertEquals("deepseek-chat", summary.model)
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-004 repeated overflow retries once then propagates`() = runBlocking {
        val log = historyLog()
        val client = FakeClient(onStream = { _, _ ->
            throw AiClient.AiException("still too long", code = AiClient.AiException.CODE_OVERFLOW)
        })
        val engine = ChatEngine(log, client, AiConfig(), imageStore(), enginePolicy())
        val assistantsBefore = log.events.count { it.type == SessionEvent.ASSISTANT }

        val error = runCatching { engine.send("继续") }.exceptionOrNull()

        assertTrue(error is AiClient.AiException)
        assertEquals(AiClient.AiException.CODE_OVERFLOW, (error as AiClient.AiException).code)
        assertEquals("只允许一次重试", 2, client.streamCalls)
        assertEquals("只压缩一次", 1, log.events.count { it.type == SessionEvent.COMPACT_SUMMARY })
        assertNull(log.activeLock())
        assertEquals("失败不能新增 assistant", assistantsBefore, log.events.count { it.type == SessionEvent.ASSISTANT })
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-005 transient error after overflow is not swallowed by retry`() = runBlocking {
        val log = historyLog()
        val client = FakeClient(onStream = { call, _ ->
            if (call == 1) throw AiClient.AiException("overflow", code = AiClient.AiException.CODE_OVERFLOW)
            throw AiClient.AiException("upstream 502", code = AiClient.AiException.CODE_SERVER)
        })
        val engine = ChatEngine(log, client, AiConfig(), imageStore(), enginePolicy())

        val error = runCatching { engine.send("继续") }.exceptionOrNull()

        assertTrue(error is AiClient.AiException)
        assertEquals(AiClient.AiException.CODE_SERVER, (error as AiClient.AiException).code)
        assertEquals(2, client.streamCalls)
        assertEquals(1, log.events.count { it.type == SessionEvent.COMPACT_SUMMARY })
        assertNull(log.activeLock())
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-006 blank answer still produces one assistant event`() = runBlocking {
        val log = tempLog()
        val client = FakeClient(onStream = { _, _ -> "" })
        val engine = ChatEngine(log, client, AiConfig(), imageStore(), enginePolicy())

        val answer = engine.send("问题")

        assertEquals("（模型未返回内容）", answer)
        assertEquals(SessionEvent.ASSISTANT, log.events.last().type)
        assertEquals(answer, log.events.last().message!!.text)
    }

    /**
     * jd。
     */
    @Test
    fun `JD-CHAT-007 compaction never cuts through an open tool pair`() {
        val log = tempLog()
        log.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        repeat(3) { i ->
            log.append(SessionEvent.USER, ChatMsg("user", "历史 $i " + "x".repeat(100)), SurfaceOp.append())
        }
        val open = log.append(
            SessionEvent.ASSISTANT,
            ChatMsg("assistant", "调用 tool_call: search"),
            SurfaceOp.append(),
        )
        // 保留预算只够最后一条 assistant，逼压缩边界落在未闭合的工具调用上。
        val policy = CompactPolicy(
            windowTokens = 1000, outputReserve = 100, headroomTokens = 0,
            thresholdRatio = 1.0, retainRatio = 0.022,
        )
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "短摘要"
        }

        val result = CompactionEngine(log, client, AiConfig(), policy).compactIfNeeded(force = true)

        assertNotNull(result)
        assertFalse("不能遮蔽未闭合的工具调用", result!!.shadowedSeqs.contains(open.seq))
        assertFalse(toolPairingBalancedAt(log.events, open.seq))
        assertTrue(foldSurface(log.events).nodes.any { it.seq == open.seq })
    }
}
