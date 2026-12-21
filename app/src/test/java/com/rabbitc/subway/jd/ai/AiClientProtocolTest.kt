package com.rabbitc.subway.jd.ai

import com.rabbitc.subway.jd.parse.AiConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OpenAI Compatible 协议回归：不联网、不调模型。
 *
 * 钉住三件以前只能靠真机/真接口确认的事：
 * 1. 纯文本消息与 vision 消息的 JSON 形状；
 * 2. 请求体字段（含 temperature 上限）；
 * 3. SSE 增量解析与错误分类（溢出恢复依赖它）。
 */
class AiClientProtocolTest {

    private val client = AiClient()

    /**
     * 文本。
     */
    @Test
    fun `text only message serializes content as string`() {
        val obj = AiClient.Message("user", "你好").toJsonObject() as JsonObject
        assertEquals("user", obj["role"]!!.jsonPrimitive.content)
        assertEquals("你好", (obj["content"] as JsonPrimitive).content)
    }

    /**
     * vision。
     */
    @Test
    fun `vision message serializes content as text then image parts`() {
        val obj = AiClient.Message(
            role = "user",
            content = "这张图里是什么",
            images = listOf("data:image/jpeg;base64,AAAA", "data:image/jpeg;base64,BBBB"),
        ).toJsonObject() as JsonObject

        val parts = obj["content"] as JsonArray
        assertEquals(3, parts.size)
        assertEquals("text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("这张图里是什么", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("image_url", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/jpeg;base64,AAAA",
            parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "data:image/jpeg;base64,BBBB",
            parts[2].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content,
        )
    }

    /**
     * 请求。
     */
    @Test
    fun `request body carries model stream flag and capped temperature`() {
        val body = client.buildBody(
            AiConfig(model = "vision-model", temperature = 1.9, maxOutputTokens = 777),
            listOf(AiClient.Message("system", "指令"), AiClient.Message("user", "问题")),
            stream = true,
        )
        assertEquals("vision-model", body["model"]!!.jsonPrimitive.content)
        assertEquals(1.2, body["temperature"]!!.jsonPrimitive.content.toDouble(), 0.0001)
        assertEquals(777L, body["max_tokens"]!!.jsonPrimitive.content.toLong())
        assertTrue(body["stream"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(2, (body["messages"] as JsonArray).size)
    }

    /**
     * 错误。
     */
    @Test
    fun `error classification separates overflow from rate limit auth and server`() {
        assertEquals(
            AiClient.AiException.CODE_OVERFLOW,
            client.classify(400, "{\"error\":{\"message\":\"This model's maximum context window is exceeded\"}}").code,
        )
        assertEquals(
            AiClient.AiException.CODE_OVERFLOW,
            client.classify(400, "context length exceeded").code,
        )
        assertEquals(AiClient.AiException.CODE_AUTH, client.classify(401, "invalid api key").code)
        assertEquals(AiClient.AiException.CODE_AUTH, client.classify(403, "forbidden").code)
        assertEquals(AiClient.AiException.CODE_RATE_LIMIT, client.classify(429, "too many requests").code)
        assertEquals(AiClient.AiException.CODE_SERVER, client.classify(503, "upstream busy").code)
        assertEquals(AiClient.AiException.CODE_UNKNOWN, client.classify(422, "bad request").code)
    }

    /**
     * sse。
     */
    @Test
    fun `sse lines distinguish delta skip and done`() {
        val chunk = """data: {"choices":[{"delta":{"content":"你好"}}]}"""
        val (kind, delta) = client.parseSseLine(chunk)
        assertEquals(AiClient.SseLineKind.DELTA, kind)
        assertEquals("你好", delta)

        assertEquals(AiClient.SseLineKind.DONE to "", client.parseSseLine("data: [DONE]"))
        assertEquals(AiClient.SseLineKind.DONE to "", client.parseSseLine("data:"))
        assertEquals(AiClient.SseLineKind.SKIP to "", client.parseSseLine(": keep-alive"))
        assertEquals(AiClient.SseLineKind.SKIP to "", client.parseSseLine("""data: {broken json"""))
        assertEquals(
            AiClient.SseLineKind.DELTA to "",
            client.parseSseLine("""data: {"choices":[]}"""),
        )
    }

    /**
     * endpoint。
     */
    @Test
    fun `endpoint url is normalized exactly once`() {
        assertEquals("https://api.example.com/v1/chat/completions", AiClient.normalizeUrl("https://api.example.com/v1///"))
        assertEquals("https://api.example.com/v1/chat/completions", AiClient.normalizeUrl("https://api.example.com/v1/chat/completions"))
    }
}
