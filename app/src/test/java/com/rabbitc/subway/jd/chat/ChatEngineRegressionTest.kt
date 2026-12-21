package com.rabbitc.subway.jd.chat

import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.parse.AiConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 对话引擎端到端离线回归：模拟模型返回值/溢出，不联网、不需要真机。
 * 重点钉住：注入领取时机、图片只落文件名、溢出后强制压缩重试一次、非溢出错误不吞。
 */
class ChatEngineRegressionTest {

    /**
     * 返回解析后的根数据节点。
     */
    private fun root(): File = File.createTempFile("jdengine", "").also {
        it.delete()
        it.mkdirs()
    }

    /**
     * 日志at。
     *
     * @param root root 参数
     */
    private fun logAt(root: File) = EventLog(File(root, "jd1.jsonl"))

    private val defaultPolicy = CompactPolicy(
        windowTokens = 100_000, outputReserve = 100, headroomTokens = 0,
    )

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `send claims injected context appends assistant and keeps images spilled`() = runBlocking {
        val root = root()
        val log = logAt(root)
        val calls = mutableListOf<List<AiClient.Message>>()
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "摘要"
            /**
             * 流式调用聊天接口并回调增量文本。
             */
            override fun streamChat(
                endpoint: AiConfig,
                messages: List<Message>,
                onDelta: (String) -> Boolean,
            ): String {
                calls += messages
                onDelta("你")
                onDelta("好")
                return "你好"
            }
        }
        val engine = ChatEngine(log, client, AiConfig(), ChatImageStore(root), defaultPolicy)

        engine.inject("JD：Java 后端")
        engine.inject("画像：五年经验")
        val deltas = mutableListOf<String>()
        val answer = engine.send(
            "帮我写招呼语",
            imageNames = listOf("missing.jpg"),
            onDelta = { deltas.add(it) },
            quickCommand = "请输出招呼语",
        )

        assertEquals("你好", answer)
        assertEquals(listOf("你", "好"), deltas)
        assertEquals(1, calls.size)
        assertEquals(4, calls[0].size)
        assertEquals("JD：Java 后端", calls[0][0].content)
        assertEquals("画像：五年经验", calls[0][1].content)
        assertEquals("帮我写招呼语", calls[0][2].content)
        assertEquals("请输出招呼语", calls[0][3].content)
        // 图片在事件里只记文件名；文件不存在时不发送伪造的 data-url
        assertTrue(calls[0][2].images.isEmpty())
        assertEquals(listOf("missing.jpg"), log.events.first { it.type == SessionEvent.USER && it.message?.source == MsgSource.USER }!!.message!!.images)
        assertEquals(listOf("JD：Java 后端", "画像：五年经验", "帮我写招呼语", "你好"), engine.transcript().map { it.text })
        // 聊天页只显示真实用户消息与回答，注入的 JD/个人情况不占用户消息流
        assertEquals(listOf("帮我写招呼语", "你好"), engine.visibleTranscript().map { it.text })
    }

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `overflow compacts once and retries with summary`() = runBlocking {
        val root = root()
        val log = logAt(root)
        // 极低保留预算：强制压缩遮蔽中间注入，保留第一条注入与当前用户消息。
        val policy = CompactPolicy(
            windowTokens = 1000, outputReserve = 100, headroomTokens = 0,
            thresholdRatio = 1.0, retainRatio = 0.02,
        )
        var callCount = 0
        val calls = mutableListOf<List<AiClient.Message>>()
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "浓缩摘要"
            /**
             * 流式调用聊天接口并回调增量文本。
             */
            override fun streamChat(
                endpoint: AiConfig,
                messages: List<Message>,
                onDelta: (String) -> Boolean,
            ): String {
                callCount++
                calls += messages
                if (callCount == 1) {
                    throw AiException("上下文溢出", code = AiException.CODE_OVERFLOW)
                }
                return "重试成功"
            }
        }
        val engine = ChatEngine(log, client, AiConfig(), ChatImageStore(root), policy)

        engine.inject("JD 上下文")
        engine.inject("个人画像")
        engine.inject("技能 Kotlin")
        assertEquals("重试成功", engine.send("请帮我优化"))

        assertEquals(2, callCount)
        assertEquals(4, calls[0].size) // 三条注入 + 用户消息
        assertEquals(3, calls[1].size) // 首条注入 + 摘要检查点 + 当前用户消息
        assertEquals("JD 上下文", calls[1][0].content)
        assertEquals("请帮我优化", calls[1][2].content)
        assertTrue(calls[1].any { it.content.contains("浓缩摘要") })
        val types = log.events.map { it.type }
        assertTrue(types.contains(SessionEvent.COMPACT_START))
        assertTrue(types.contains(SessionEvent.COMPACT_SUMMARY))
        assertTrue(types.contains(SessionEvent.COMPACT_END))
        assertEquals(null, log.activeLock())
        // 压缩检查点不替换用户看到的原文
        assertTrue(engine.transcript().any { it.text == "JD 上下文" })
        assertTrue(engine.transcript().any { it.text == "个人画像" })
    }

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `image message is persisted once and send can skip duplicate user event`() = runBlocking {
        val root = root()
        val file = File(root, "jd1.jsonl")
        val log = EventLog(file)
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "摘要"
            /**
             * 流式调用聊天接口并回调增量文本。
             */
            override fun streamChat(
                endpoint: AiConfig,
                messages: List<Message>,
                onDelta: (String) -> Boolean,
            ): String = "看到了"
        }
        val engine = ChatEngine(log, client, AiConfig(), ChatImageStore(root), defaultPolicy)

        engine.appendUserMessage("", listOf("a.jpg"))
        val reopened = EventLog(file)
        assertEquals(1, reopened.events.size)
        assertEquals(listOf("a.jpg"), reopened.events.last().message!!.images)
        assertEquals("", reopened.events.last().message!!.text)

        assertEquals("看到了", engine.send("", appendUser = false))
        assertEquals("图片消息不能重复", 1, log.events.count { it.type == SessionEvent.USER })
        assertEquals(1, log.events.count { it.type == SessionEvent.ASSISTANT })
    }

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `non overflow errors propagate without retry`() = runBlocking {
        val root = root()
        val log = logAt(root)
        var callCount = 0
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "摘要"
            /**
             * 流式调用聊天接口并回调增量文本。
             */
            override fun streamChat(
                endpoint: AiConfig,
                messages: List<Message>,
                onDelta: (String) -> Boolean,
            ): String {
                callCount++
                throw AiException("限流", code = AiException.CODE_RATE_LIMIT)
            }
        }
        val engine = ChatEngine(log, client, AiConfig(), ChatImageStore(root), defaultPolicy)

        val error = runCatching { engine.send("问题") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error is AiClient.AiException)
        assertEquals(AiClient.AiException.CODE_RATE_LIMIT, (error as AiClient.AiException).code)
        assertEquals(1, callCount)
        assertFalse(log.events.any { it.type == SessionEvent.COMPACT_START })
    }

    /**
     * 返回解析后的根数据节点。
     */
    @Test
    fun `pressure above threshold compacts before first request`() = runBlocking {
        val root = root()
        val log = logAt(root)
        val policy = CompactPolicy(
            windowTokens = 100, outputReserve = 50, headroomTokens = 49,
            retainRatio = 0.16,
        )
        val calls = mutableListOf<List<AiClient.Message>>()
        val client = object : AiClient() {
            /**
             * 标记任务完成并收尾。
             *
             * @param endpoint endpoint 参数
             * @param messages messages 参数
             */
            override fun complete(endpoint: AiConfig, messages: List<Message>): String = "短摘要"
            /**
             * 流式调用聊天接口并回调增量文本。
             */
            override fun streamChat(
                endpoint: AiConfig,
                messages: List<Message>,
                onDelta: (String) -> Boolean,
            ): String {
                calls += messages
                return "已回答"
            }
        }
        val logFile = File(root, "jd1.jsonl")
        logFile.writeText("")
        repeat(4) { i ->
            log.append(
                SessionEvent.USER,
                ChatMsg("user", "这是第 $i 条用来撑起压力的长对话内容", MsgSource.USER),
                SurfaceOp.append(),
            )
        }
        val engine = ChatEngine(log, client, AiConfig(), ChatImageStore(root), policy)

        assertEquals("已回答", engine.send("新问题"))
        assertEquals(1, calls.size)
        assertTrue("请求前应已压缩", calls[0].any { it.content.contains("短摘要") })
        assertEquals(null, log.activeLock())
    }
}
