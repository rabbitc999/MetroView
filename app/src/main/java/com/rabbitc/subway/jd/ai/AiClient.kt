package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 端点配置复用 parse.AiConfig（baseUrl/model/temperature/maxOutputTokens/apiKey）。 */
typealias Endpoint = AiConfig

/**
 * OpenAI 兼容聊天客户端。
 *
 * 在原有非流式基础上增加：
 * - [Message.images] 以 base64 data-url 随请求分段发送（vision）；
 * - [streamChat] 流式 SSE，增量回调；
 * - 错误分类，尤其是 `CONTEXT_WINDOW_EXCEEDED` 供压缩引擎做溢出恢复。
 *
 * `open` 只为单元测试能覆写它截获「真正发出去的 messages」，运行时没有子类。
 */
open class AiClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    /**
     * 消息。
     */
    @Serializable
    data class Message(
        val role: String,
        val content: String,
        /** base64 data-url 列表；为空时 content 序列化为字符串，非空时为分段数组。 */
        val images: List<String> = emptyList(),
    ) {
        /**
         * 转为JSONobject。
         */
        fun toJsonObject() = buildJsonObject {
            put("role", role)
            if (images.isEmpty()) {
                put("content", content)
            } else {
                put("content", JsonArray(
                    listOf(buildJsonObject { put("type", "text"); put("text", content) }) +
                        images.map { url ->
                            buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject { put("url", url) })
                            }
                        }
                ))
            }
        }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * aiexception。
     */
    class AiException(
        message: String,
        val statusCode: Int = -1,
        val code: String = CODE_UNKNOWN,
    ) : Exception(message) {
        companion object {
            const val CODE_UNKNOWN = "UNKNOWN"
            const val CODE_OVERFLOW = "CONTEXT_WINDOW_EXCEEDED"
            const val CODE_NETWORK = "NETWORK"
            const val CODE_RATE_LIMIT = "RATE_LIMIT"
            const val CODE_SERVER = "SERVER"
            const val CODE_AUTH = "AUTH"
        }
    }

    /** 非流式补全。返回 assistant 文本。 */
    open fun complete(endpoint: Endpoint, messages: List<Message>): String {
        val body = buildBody(endpoint, messages, stream = false).toString()
        val request = Request.Builder()
            .url(normalizeUrl(endpoint.baseUrl))
            .header("Authorization", "Bearer ${endpoint.apiKey}")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw classify(resp.code, text)
                val parsed = json.decodeFromString(Response.serializer(), text)
                return parsed.choices.firstOrNull()?.message?.content.orEmpty()
            }
        } catch (e: IOException) {
            throw AiException("网络错误：${e.message}", code = AiException.CODE_NETWORK)
        }
    }

    /**
     * 流式补全：逐增量回调 [onDelta]，返回完整文本。
     * 取消由调用方在 onDelta 里返回 false 表示。
     */
    open fun streamChat(
        endpoint: Endpoint,
        messages: List<Message>,
        onDelta: (String) -> Boolean = { true },
    ): String {
        val body = buildBody(endpoint, messages, stream = true).toString()
        val request = Request.Builder()
            .url(normalizeUrl(endpoint.baseUrl))
            .header("Authorization", "Bearer ${endpoint.apiKey}")
            .header("Accept", "text/event-stream")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val sb = StringBuilder()
        try {
            http.newCall(request).execute().use { resp ->
                val responseBody = resp.body ?: throw AiException("响应体为空")
                if (!resp.isSuccessful) throw classify(resp.code, responseBody.string())
                val source = responseBody.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    val (kind, delta) = parseSseLine(line)
                    if (kind == SseLineKind.DONE) break
                    if (kind == SseLineKind.SKIP) continue
                    if (delta.isNotEmpty()) {
                        sb.append(delta)
                        if (!onDelta(delta)) break
                    }
                }
            }
        } catch (e: IOException) {
            if (sb.isEmpty()) throw AiException("网络错误：${e.message}", code = AiException.CODE_NETWORK)
        }
        return sb.toString()
    }

    /** SSE 单行语义：跳过的行 / 增量文本 / 流结束。抽出来供离线回归测试直接覆盖。 */
    internal enum class SseLineKind { SKIP, DELTA, DONE }

    /**
     * 解析sse线路。
     *
     * @param line 线路
     */
    internal fun parseSseLine(line: String): Pair<SseLineKind, String> {
        if (!line.startsWith("data:")) return SseLineKind.SKIP to ""
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return SseLineKind.DONE to ""
        val chunk = parseChunk(payload) ?: return SseLineKind.SKIP to ""
        return SseLineKind.DELTA to (chunk.choices.firstOrNull()?.delta?.content.orEmpty())
    }

    /** 宽容解析分片：坏片跳过，不让整条流中断。 */
    internal fun parseChunk(payload: String): StreamResponse? {
        if (!payload.startsWith("{")) return null
        return runCatching { json.decodeFromString(StreamResponse.serializer(), payload) }.getOrNull()
    }

    /**
     * 构建body。
     *
     * @param endpoint endpoint 参数
     * @param messages messages 参数
     * @param stream 流 参数
     */
    internal fun buildBody(endpoint: Endpoint, messages: List<Message>, stream: Boolean) = buildJsonObject {
        put("model", endpoint.model)
        put("temperature", endpoint.temperature.coerceAtMost(1.2))
        put("max_tokens", endpoint.maxOutputTokens)
        put("stream", stream)
        put("messages", JsonArray(messages.map { it.toJsonObject() }))
    }

    /** 错误分类：提供方确认的上下文溢出单独标记，供压缩引擎恢复。 */
    fun classify(status: Int, body: String): AiException {
        val lower = body.lowercase()
        if (status == 401 || status == 403) return AiException("鉴权失败 HTTP $status", status, AiException.CODE_AUTH)
        if (status == 429) return AiException("请求限流 HTTP 429", status, AiException.CODE_RATE_LIMIT)
        if (status >= 500) return AiException("服务错误 HTTP $status", status, AiException.CODE_SERVER)
        val overflow = lower.contains("context window") || lower.contains("context_length")
            || lower.contains("maximum context") || lower.contains("too many tokens")
            || lower.contains("context length exceeded")
        if (overflow || status == 400 && lower.contains("context")) {
            return AiException("上下文溢出", status, AiException.CODE_OVERFLOW)
        }
        return AiException("HTTP $status: ${body.take(200)}", status)
    }

    /**
     * 响应。
     */
    @Serializable
    data class Response(val choices: List<Choice> = emptyList()) {
        /**
         * choice。
         */
        @Serializable
        data class Choice(val message: Message? = null)
    }

    /**
     * 流响应。
     */
    @Serializable
    data class StreamResponse(val choices: List<StreamChoice> = emptyList()) {
        /**
         * 流choice。
         */
        @Serializable
        data class StreamChoice(val delta: Delta? = null)
        /**
         * delta。
         */
        @Serializable
        data class Delta(val content: String = "")
    }

    companion object {
        /**
         * normalize链接。
         *
         * @param baseUrl base链接 参数
         */
        fun normalizeUrl(baseUrl: String): String {
            val t = baseUrl.trim().trimEnd('/')
            return if (t.endsWith("/chat/completions")) t else "$t/chat/completions"
        }
    }
}
