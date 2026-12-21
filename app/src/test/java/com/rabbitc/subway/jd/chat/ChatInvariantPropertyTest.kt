package com.rabbitc.subway.jd.chat

import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.parse.AiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.ceil

/**
 * 协议形态代码的属性测试（对应 dsh 的 tests/properties.spec.ts）。
 *
 * 固定种子、可复现；生成器偏向「短文本 + 频繁 replace/压缩事件」，
 * 让交错与遮蔽边界比手写样例更容易撞出来。失败信息带 seed，照着复现即可。
 */
class ChatInvariantPropertyTest {

    private val messageTypes = SessionEvent.MESSAGE_TYPES

    // ------------------------------------------------------------------
    // 生成器（只依赖 nextInt(bound) / nextDouble()，避免 JDK 版本差异）
    // ------------------------------------------------------------------

    /**
     * int。
     *
     * @param rnd rnd 参数
     * @param min min 参数
     * @param max max 参数
     */
    private fun int(rnd: Random, min: Int, max: Int): Int = min + rnd.nextInt(max - min)
    /**
     * 长按。
     *
     * @param rnd rnd 参数
     * @param min min 参数
     * @param max max 参数
     */
    private fun long(rnd: Random, min: Long, max: Long): Long = min + rnd.nextInt((max - min).toInt()).toLong()
    /**
     * double。
     *
     * @param rnd rnd 参数
     * @param min min 参数
     * @param max max 参数
     */
    private fun double(rnd: Random, min: Double, max: Double): Double = min + rnd.nextDouble() * (max - min)

    /**
     * 返回展示用的文本。
     *
     * @param rnd rnd 参数
     * @param maxTokens maxtokens 参数
     */
    private fun text(rnd: Random, maxTokens: Int = 8): String {
        val pool = listOf("一", "二", "三", "kotlin", "JD", " ", "\n", "tool_call", "简历", "。")
        val n = rnd.nextInt(maxTokens + 1)
        return buildString { repeat(n) { append(pool[rnd.nextInt(pool.size)]) } }
    }

    /**
     * role。
     *
     * @param rnd rnd 参数
     */
    private fun role(rnd: Random): String = when (rnd.nextInt(3)) {
        0 -> "system"
        1 -> "assistant"
        else -> "user"
    }

    /**
     * source。
     *
     * @param rnd rnd 参数
     * @param role role 参数
     */
    private fun source(rnd: Random, role: String): String = when {
        role == "system" -> MsgSource.SYSTEM
        rnd.nextInt(5) == 0 -> MsgSource.INJECTED
        rnd.nextInt(8) == 0 -> MsgSource.COMPACTION
        else -> MsgSource.USER
    }

    /** 生成一串「协议合法但内容对抗」的事件，seq 由 EventLog 统一分配。 */
    private fun randomLog(rnd: Random, log: EventLog = EventLog(tempFile())): EventLog {
        repeat(rnd.nextInt(26)) {
            when (rnd.nextInt(10)) {
                0 -> log.append(SessionEvent.COMPACT_START, turn = long(rnd, 0, 5))
                1 -> log.append(SessionEvent.COMPACT_END, turn = long(rnd, 0, 5))
                2 -> {
                    log.append(
                        SessionEvent.COMPACT_SUMMARY,
                        summary = text(rnd, 4),
                        shadowedSeqs = listOf(1L, 2L),
                        shadowedTokens = rnd.nextInt(100),
                        provider = "p",
                        model = "m",
                    )
                }
                else -> {
                    val role = role(rnd)
                    val kind = if (role == "system") SessionEvent.SYSTEM
                    else if (rnd.nextInt(6) == 0) SessionEvent.TOOL_RESULT
                    else if (role == "assistant") SessionEvent.ASSISTANT else SessionEvent.USER
                    val images = if (rnd.nextInt(10) == 0) listOf("img_${rnd.nextInt(4)}.jpg") else emptyList()
                    val op = if (rnd.nextInt(8) == 0 && log.lastSeq > 0) {
                        val start = long(rnd, 1, log.lastSeq + 1)
                        val end = long(rnd, start, log.lastSeq + 1)
                        SurfaceOp.replace(start, end)
                    } else {
                        SurfaceOp.append()
                    }
                    log.append(kind, ChatMsg(role, text(rnd), source(rnd, role), images), op)
                }
            }
        }
        return log
    }

    /**
     * temp文件。
     */
    private fun tempFile(): File = File.createTempFile("jdprop", ".jsonl").also { it.delete() }

    // ------------------------------------------------------------------
    // 不变量
    // ------------------------------------------------------------------

    /**
     * surface。
     */
    @Test
    fun `surface projection is deterministic ordered and never invents nodes`() {
        for (seed in 1L..200L) {
            val rnd = Random(seed)
            val log = randomLog(rnd)
            val surface = foldSurface(log.events)
            val again = foldSurface(log.events)

            assertEquals("seed=$seed 投影应确定性", surface, again)
            val seqs = surface.nodes.map { it.seq }
            assertEquals("seed=$seed seq 不应重复", seqs.size, seqs.distinct().size)
            assertTrue("seed=$seed 节点必须来自日志", surface.nodes.all { n -> log.events.any { it.seq == n.seq } })
            // 检查点的 seq 比它保留的尾部新，会被放在被遮蔽范围的起始位置，
            // 所以整条 surface 不保证 seq 递增；但「非检查点」节点必须保持日志顺序。
            val plainSeqs = surface.nodes.filter { !it.isReplacement }.map { it.seq }
            assertEquals("seed=$seed 普通节点必须递增", plainSeqs.sorted(), plainSeqs)

            val surfaceEvents = log.events.count {
                it.message != null && it.surfaceOp != null && it.type in messageTypes
            }
            assertTrue("seed=$seed 投影不能凭空增加消息", surface.size() <= surfaceEvents)
            assertTrue("seed=$seed 可见消息不能多于节点", surface.modelMessages().size <= surface.size())

            val transcript = appendOnlyMessages(log.events)
            val appendEvents = surfaceEvents - log.events.count { it.surfaceOp?.op == "replace" && it.message != null }
            assertEquals("seed=$seed transcript 只认 append", appendEvents.toLong(), transcript.size.toLong())
            assertEquals(
                "seed=$seed transcript 保持事件顺序",
                log.events.filter { it.message != null && it.surfaceOp?.op == "append" && it.type in messageTypes }.map { it.message },
                transcript,
            )
        }
    }

    /**
     * 替换。
     */
    @Test
    fun `replace keeps every raw event so replay never loses transcript`() {
        for (seed in 1L..80L) {
            val rnd = Random(seed)
            val log = randomLog(rnd)
            val beforeEvents = log.events.toList()
            val beforeTranscript = appendOnlyMessages(beforeEvents)
            if (beforeEvents.isEmpty()) continue

            val start = rnd.nextLong(1, log.lastSeq + 1)
            val end = rnd.nextLong(start, log.lastSeq + 1)
            log.append(
                SessionEvent.USER,
                ChatMsg("user", "检查点", MsgSource.COMPACTION),
                SurfaceOp.replace(start, end),
            )

            assertEquals("seed=$seed 替换不能删原始事件", beforeEvents.size + 1, log.events.size)
            assertEquals("seed=$seed 用户 transcript 不能变", beforeTranscript, appendOnlyMessages(log.events))
        }
    }

    /**
     * event。
     */
    @Test
    fun `event log replays byte identical events and seq stays monotonic`() {
        for (seed in 1L..60L) {
            val rnd = Random(seed)
            val file = tempFile()
            file.writeText("")
            randomLog(rnd, EventLog(file))
            val expected = EventLog(file).events
            val replay = EventLog(file).events

            assertEquals("seed=$seed 回放事件必须相等", expected, replay)
            assertEquals("seed=$seed seq 必须从 1 连续", (1L..expected.size.toLong()).toList(), replay.map { it.seq })
            val rawBefore = file.readText()
            EventLog(file).append(SessionEvent.USER, ChatMsg("user", "追加"), SurfaceOp.append())
            assertTrue("seed=$seed 追加必须只追加不重写", file.readText().startsWith(rawBefore))
        }
    }

    /**
     * token。
     */
    @Test
    fun `token meter is non negative and monotonic in text and images`() {
        for (seed in 1L..200L) {
            val rnd = Random(seed)
            val a = text(rnd)
            val b = text(rnd)
            val base = TokenMeter.message(ChatMsg("user", a))
            val longer = TokenMeter.message(ChatMsg("user", a + b))
            val withImage = TokenMeter.message(ChatMsg("user", a, images = listOf("x.jpg")))

            assertTrue("seed=$seed 计量不能为负", base >= TokenMeter.ROLE_OVERHEAD + TokenMeter.BLOCK_OVERHEAD)
            assertTrue("seed=$seed 更长文本不能更便宜", longer >= base)
            assertEquals("seed=$seed 图片按 1024 粗估", base + 1024, withImage)
        }
        val surface = Surface(
            listOf(
                SurfaceNode(1, ChatMsg("system", "系统")),
                SurfaceNode(2, ChatMsg("user", "问题")),
            )
        )
        assertEquals(
            surface.nodes.sumOf { TokenMeter.message(it.message) },
            TokenMeter.surface(surface),
        )
    }

    /**
     * sse。
     */
    @Test
    fun `sse parser never throws on arbitrary payloads`() {
        val client = AiClient()
        val alphabet = "data:{}[]\",choicesdeltacontentDONE \t\r\nabc\\0123456789"
        for (seed in 1L..500L) {
            val rnd = Random(seed)
            val line = buildString {
                repeat(rnd.nextInt(80)) { append(alphabet[rnd.nextInt(alphabet.length)]) }
            }
            try {
                val (kind, _) = client.parseSseLine(line)
                assertNotNull("seed=$seed kind 不应为 null", kind)
            } catch (e: Exception) {
                throw AssertionError("seed=$seed 解析崩了：${line.replace("\n", "\\n")}", e)
            }
        }
    }

    /**
     * tool。
     */
    @Test
    fun `tool pairing never throws and rejects an unmatched open call`() {
        for (seed in 1L..100L) {
            val rnd = Random(seed)
            val log = randomLog(rnd)
            for (seq in 0L..log.lastSeq) {
                toolPairingBalancedAt(log.events, seq) // 只要求不抛
            }
        }

        val log = EventLog(tempFile())
        log.append(SessionEvent.ASSISTANT, ChatMsg("assistant", "调用 tool_call: search"), SurfaceOp.append())
        val open = log.lastSeq
        assertTrue(!toolPairingBalancedAt(log.events, open))
        log.append(SessionEvent.TOOL_RESULT, ChatMsg("tool", "结果"), SurfaceOp.append())
        assertTrue(toolPairingBalancedAt(log.events, log.lastSeq))
    }

    /**
     * compaction。
     */
    @Test
    fun `compaction either shrinks surface atomically or leaves it untouched`() {
        for (seed in 1L..40L) {
            val rnd = Random(seed)
            val log = EventLog(tempFile())
            log.append(SessionEvent.SYSTEM, ChatMsg("system", "系统"), SurfaceOp.append())
            repeat(int(rnd, 1, 12)) { i ->
                log.append(
                    SessionEvent.USER,
                    ChatMsg("user", "第 $i 条 " + text(rnd, 30)),
                    SurfaceOp.append(),
                )
                log.append(
                    SessionEvent.ASSISTANT,
                    ChatMsg("assistant", "回答 $i " + text(rnd, 20)),
                    SurfaceOp.append(),
                )
            }
            val beforeSurface = foldSurface(log.events)
            val beforeTranscript = appendOnlyMessages(log.events)
            val policy = CompactPolicy(
                windowTokens = int(rnd, 200, 2000),
                outputReserve = 100,
                headroomTokens = 0,
                retainRatio = double(rnd, 0.01, 0.5),
                thresholdRatio = 0.8,
            )
            val compactor = CompactionEngine(log, fakeSummarizer(), AiConfig(provider = "p", model = "m"), policy)

            val result = compactor.compactIfNeeded(force = true)
            assertNull("seed=$seed 压缩结束必须释放事务锁", log.activeLock())
            assertEquals("seed=$seed 压缩不能改用户 transcript", beforeTranscript, appendOnlyMessages(log.events))

            if (result == null) {
                assertEquals("seed=$seed 失败时 surface 不能变", beforeSurface, foldSurface(log.events))
            } else {
                val after = foldSurface(log.events)
                assertTrue("seed=$seed 压缩后必须更小", after.size() < beforeSurface.size())
                assertTrue("seed=$seed 必须有遮蔽范围", result.shadowedSeqs.isNotEmpty())
                assertTrue("seed=$seed 遮蔽 token 必须为正", result.shadowedTokens > 0)
                assertTrue("seed=$seed 遮蔽范围必须来自旧 surface", result.shadowedSeqs.all { seq ->
                    beforeSurface.nodes.any { it.seq == seq }
                })
                val types = log.events.filter { it.seq >= result.startSeq }.map { it.type }
                assertEquals(
                    "seed=$seed 事务事件顺序",
                    listOf(SessionEvent.COMPACT_START, SessionEvent.COMPACT_SUMMARY, SessionEvent.USER, SessionEvent.COMPACT_END),
                    types.take(4),
                )
                val summaryEvent = log.events.first { it.type == SessionEvent.COMPACT_SUMMARY }
                assertEquals("seed=$seed provider 要记录", "p", summaryEvent.provider)
                assertEquals("seed=$seed model 要记录", "m", summaryEvent.model)
                assertEquals("seed=$seed shadowed 范围要一致", result.shadowedSeqs, summaryEvent.shadowedSeqs)
            }
        }
    }

    /**
     * fakesummarizer。
     */
    private fun fakeSummarizer() = object : AiClient() {
        /**
         * 标记任务完成并收尾。
         *
         * @param endpoint endpoint 参数
         * @param messages messages 参数
         */
        override fun complete(endpoint: AiConfig, messages: List<Message>): String = "短摘要"
    }
}
