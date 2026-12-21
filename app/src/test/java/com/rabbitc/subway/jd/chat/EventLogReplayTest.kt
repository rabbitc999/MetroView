package com.rabbitc.subway.jd.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 会话日志的持久化回归：日志是事实源，重新打开必须能确定性回放。
 */
class EventLogReplayTest {

    /**
     * 返回解析后的根数据节点。
     */
    private fun root(): File = File.createTempFile("jdreplay", "").also {
        it.delete()
        it.mkdirs()
    }

    /**
     * events。
     */
    @Test
    fun `events replay from jsonl with monotonic seq`() {
        val file = File(root(), "jd1.jsonl")
        val first = EventLog(file)
        first.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        val user = first.append(
            SessionEvent.USER,
            ChatMsg("user", "问题", MsgSource.USER, listOf("jd1_2_0.jpg")),
            SurfaceOp.append(),
        )
        first.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "回答"), SurfaceOp.append())

        assertEquals(3, file.readLines().size)
        val reopened = EventLog(file)
        assertEquals(3, reopened.events.size)
        assertEquals(user.seq, 2L)
        assertEquals(3L, reopened.lastSeq)
        assertEquals(listOf("系统", "问题", "回答"), reopened.events.map { it.message!!.text })
        assertEquals(listOf("jd1_2_0.jpg"), reopened.events[1].message!!.images)
        assertEquals(4L, reopened.append(SessionEvent.USER, ChatMsg("user", "新问题"), SurfaceOp.append()).seq)
        assertEquals(4, file.readLines().size)
    }

    /**
     * compaction。
     */
    @Test
    fun `compaction lock survives reopen and clears on end`() {
        val file = File(root(), "jd1.jsonl")
        val log = EventLog(file)
        assertNull(log.activeLock())
        val start = log.append(SessionEvent.COMPACT_START, turn = 7)

        val reopened = EventLog(file)
        assertNotNull(reopened.activeLock())
        assertEquals(start.seq, reopened.activeLock()!!.seq)

        reopened.append(SessionEvent.COMPACT_END, turn = 7, error = "SUMMARY_FAILED")
        assertNull(reopened.activeLock())
    }

    /**
     * 摘要。
     */
    @Test
    fun `summary metadata and corrupt lines survive replay rules`() {
        val file = File(root(), "jd1.jsonl")
        val log = EventLog(file)
        log.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
        log.append(
            SessionEvent.COMPACT_SUMMARY,
            summary = "浓缩摘要",
            shadowedSeqs = listOf(2, 3),
            shadowedTokens = 42,
            provider = "deepseek",
            model = "deepseek-chat",
        )
        file.appendText("{坏行}\n")

        val reopened = EventLog(file)
        assertEquals(2, reopened.events.size)
        val summary = reopened.events[1]
        assertEquals("浓缩摘要", summary.summary)
        assertEquals(listOf(2L, 3L), summary.shadowedSeqs)
        assertEquals(42, summary.shadowedTokens)
        assertEquals("deepseek", summary.provider)
        assertEquals("deepseek-chat", summary.model)
        // 摘要事件不产生 surface，模型看不到它
        assertEquals(1, foldSurface(reopened.events).size())
    }

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `session store keeps one safe filename per jd`() {
        val dir = root()
        val store = ChatSessionStore(dir)
        store.log("a/b:c").append(SessionEvent.USER, ChatMsg("user", "hi"), SurfaceOp.append())

        val expected = File(dir, "a_b_c.jsonl")
        assertTrue(expected.exists())
        assertEquals(1, EventLog(expected).events.size)
        store.delete("a/b:c")
        assertFalse(expected.exists())
    }
}
