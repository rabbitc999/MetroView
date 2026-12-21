package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * 可编排的 OpenAI 线路故障服务器（对应 dsh 的 scriptable-llm-wire-fault-server）。
 *
 * 起一个真实 loopback HTTP 服务，让 OkHttp 走完整请求/响应路径，覆盖：
 * 正常 completion、SSE 增量与坏片、用户取消、HTTP 错误分类、流被截断。
 * 这些以前只能连真实接口或装 APK 才能确认。
 */
class AiWireFaultTest {

    private var wire: Wire? = null

    /**
     * teardown。
     */
    @After
    fun tearDown() {
        wire?.close()
    }

    /**
     * 返回当前接口配置。
     *
     * @param w w 参数
     */
    private fun endpoint(w: Wire) = AiConfig(
        baseUrl = "http://127.0.0.1:${w.port}/v1",
        model = "wire-model",
        temperature = 0.3,
        maxOutputTokens = 128,
        apiKey = "test-key",
    )

    /**
     * completion。
     */
    @Test
    fun `completion reads assistant text and sends non streaming body`() {
        val w = Wire(
            body = """{"choices":[{"message":{"role":"assistant","content":"回答文本"}}]}""",
        ).also { wire = it }
        val answer = AiClient().complete(endpoint(w), listOf(AiClient.Message("user", "问题")))

        assertEquals("回答文本", answer)
        assertEquals(1, w.requests.size)
        assertTrue(w.requests[0].contains("\"model\":\"wire-model\""))
        assertTrue(w.requests[0].contains("\"stream\":false"))
        assertTrue(w.requests[0].contains("问题"))
    }

    /**
     * 流。
     */
    @Test
    fun `stream concatenates deltas and skips broken chunks until done`() {
        val w = Wire(
            contentType = "text/event-stream",
            body = buildString {
                appendLine("""data: {"choices":[{"delta":{"content":"你"}}]}""")
                appendLine()
                appendLine("data: {broken json")
                appendLine(""": keep-alive""")
                appendLine("""data: {"choices":[{"delta":{"content":"好"}}]}""")
                appendLine("data: [DONE]")
            },
        ).also { wire = it }
        val deltas = mutableListOf<String>()
        val answer = AiClient().streamChat(endpoint(w), listOf(AiClient.Message("user", "问题"))) {
            deltas += it
            true
        }

        assertEquals("你好", answer)
        assertEquals(listOf("你", "好"), deltas)
        assertTrue(w.requests[0].contains("\"stream\":true"))
    }

    /**
     * 流。
     */
    @Test
    fun `stream stops at first rejected delta and keeps partial text`() {
        val w = Wire(
            contentType = "text/event-stream",
            body = buildString {
                appendLine("""data: {"choices":[{"delta":{"content":"第一段"}}]}""")
                appendLine("""data: {"choices":[{"delta":{"content":"第二段"}}]}""")
                appendLine("data: [DONE]")
            },
        ).also { wire = it }
        val deltas = mutableListOf<String>()
        val answer = AiClient().streamChat(endpoint(w), listOf(AiClient.Message("user", "问题"))) {
            deltas += it
            false
        }

        assertEquals("第一段", answer)
        assertEquals(listOf("第一段"), deltas)
    }

    /**
     * http。
     */
    @Test
    fun `http overflow body maps to context window code`() {
        val w = Wire(
            status = 400,
            body = """{"error":{"message":"This model's maximum context window is exceeded"}}""",
        ).also { wire = it }

        val error = runCatching {
            AiClient().complete(endpoint(w), listOf(AiClient.Message("user", "很长很长的问题")))
        }.exceptionOrNull()

        assertTrue(error is AiClient.AiException)
        assertEquals(AiClient.AiException.CODE_OVERFLOW, (error as AiClient.AiException).code)
    }

    /**
     * http。
     */
    @Test
    fun `http rate limit maps to rate limit code`() {
        val w = Wire(status = 429, body = "too many requests").also { wire = it }

        val error = runCatching {
            AiClient().complete(endpoint(w), listOf(AiClient.Message("user", "问题")))
        }.exceptionOrNull()

        assertTrue(error is AiClient.AiException)
        assertEquals(AiClient.AiException.CODE_RATE_LIMIT, (error as AiClient.AiException).code)
    }

    /**
     * truncated。
     */
    @Test
    fun `truncated stream keeps the deltas received before eof`() {
        val w = Wire(
            contentType = "text/event-stream",
            body = """data: {"choices":[{"delta":{"content":"半"}}]}""" + "\n",
        ).also { wire = it }

        val answer = AiClient().streamChat(endpoint(w), listOf(AiClient.Message("user", "问题"))) { true }

        assertEquals("半", answer)
    }

    /**
     * 每个测试一份独立服务器，端口随机，避免并行测试互相干扰。
     * 用 ServerSocket 手写最小 HTTP/1.1，不依赖 com.sun.net.httpserver
     * （Android 单测的编译类路径里没有该 JDK 模块）。
     */
    private class Wire(
        private val status: Int = 200,
        private val body: String,
        private val contentType: String = "application/json",
    ) {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        private val worker = Thread { acceptLoop() }.apply {
            isDaemon = true
            name = "wire-fault-${server.localPort}"
            start()
        }

        /**
         * accept环线。
         */
        private fun acceptLoop() {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    socket.use { handle(it) }
                } catch (_: IOException) {
                    // 客户端取消后写回会断管，属于预期。
                }
            }
        }

        /**
         * 处理。
         *
         * @param socket socket 参数
         */
        private fun handle(socket: Socket) {
            val input = socket.getInputStream()
            val header = readHeader(input)
            val length = Regex("(?i)content-length:\\s*(\\d+)")
                .find(header)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buffer, read, length - read)
                if (n < 0) break
                read += n
            }
            requests += String(buffer, 0, read, Charsets.UTF_8)

            val bytes = body.toByteArray(Charsets.UTF_8)
            val head = buildString {
                append("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n")
                append("Content-Type: $contentType; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }

        /**
         * 读取头部。
         *
         * @param input 输入 参数
         */
        private fun readHeader(input: InputStream): String {
            val buffer = ByteArrayOutputStream()
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (buffer.size() <= 64 * 1024) {
                val b = input.read()
                if (b < 0) break
                buffer.write(b)
                if (b.toByte() == terminator[matched]) {
                    matched++
                    if (matched == terminator.size) break
                } else {
                    matched = if (b.toByte() == terminator[0]) 1 else 0
                }
            }
            return buffer.toString(Charsets.UTF_8.name())
        }

        val port: Int get() = server.localPort

        /**
         * 关闭并释放资源。
         */
        fun close() {
            runCatching { server.close() }
            worker.interrupt()
        }
    }
}
