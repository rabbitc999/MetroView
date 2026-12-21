package com.rabbitc.subway.jd.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * JD AI 助手的会话事件日志（参照 dsh 的「日志即事实源」）。
 *
 * 设计要点：
 * - 事件只追加，永不删改；压缩不修改旧事件，只追加一条 replace 检查点。
 * - [seq] 单调递增，作为事件身份与投影边界。
 * - 每条 JD 一份会话文件（`filesDir/jd/chats/<jdId>.jsonl`），一行一个事件。
 * - 图片以文件形式落在 `filesDir/jd/chats/images/`，事件只记相对文件名，
 *   避免 base64 撑爆 jsonl（对应 dsh 的 spill 思路）。
 */
@Serializable
data class SessionEvent(
    val seq: Long,
    val type: String,
    /** 模型可见消息；仅 message-producing 事件有值。 */
    val message: ChatMsg? = null,
    /** append 或 replace；仅 message-producing 事件有值。 */
    val surfaceOp: SurfaceOp? = null,
    /** 摘要文本，compaction/summary 事件专用。 */
    val summary: String = "",
    /** 被遮蔽的 surface seq 集合（按 surface 顺序），检查点事件专用。 */
    val shadowedSeqs: List<Long> = emptyList(),
    /** 被遮蔽内容估算 token，影子价协议用。 */
    val shadowedTokens: Int = 0,
    /** 压缩事务归属：start/end 配对用，null 表示手动压缩。 */
    val turn: Long? = null,
    /** 压缩失败时的错误码，写在 compaction/end 上。 */
    val error: String? = null,
    /** 摘要使用的模型路由，compaction/summary 专用。 */
    val provider: String = "",
    val model: String = "",
    /** 事件时间戳，仅用于展示；投影与回放不依赖它。 */
    val at: Long = System.currentTimeMillis(),
) {
    companion object {
        const val SYSTEM = "system/message"
        const val USER = "user/message"
        const val ASSISTANT = "assistant/message"
        const val TOOL_RESULT = "tool/result"
        const val COMPACT_START = "compaction/start"
        const val COMPACT_SUMMARY = "compaction/summary"
        const val COMPACT_END = "compaction/end"
        const val PRUNE = "compaction/prune"

        val MESSAGE_TYPES = setOf(SYSTEM, USER, ASSISTANT, TOOL_RESULT)
    }
}

/** 消息发送来源：区分用户直接输入与注入的上下文（dsh 用 source 而非独立事件类型）。 */
object MsgSource {
    const val USER = "user"
    const val INJECTED = "injected"
    const val TOOL = "tool"
    const val SYSTEM = "system"
    const val COMPACTION = "compaction"
}

/**
 * 一条模型可见消息。[images] 存图片文件名（相对会话图片目录），
 * 发送时才读成 base64 data-url。
 */
@Serializable
data class ChatMsg(
    val role: String,
    val text: String,
    val source: String = MsgSource.USER,
    val images: List<String> = emptyList(),
)

/** surface 操作：追加到尾部，或遮蔽一个已有范围。 */
@Serializable
data class SurfaceOp(val op: String, val startSeq: Long = -1, val endSeq: Long = -1) {
    companion object {
        /**
         * 追加内容。
         */
        fun append() = SurfaceOp("append")
        /**
         * 替换。
         *
         * @param start 起点站
         * @param end 终点站
         */
        fun replace(start: Long, end: Long) = SurfaceOp("replace", start, end)
    }
}

/**
 * 追加式事件日志。所有方法同步 IO，调用方放后台线程。
 */
class EventLog(private val file: java.io.File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val cache = mutableListOf<SessionEvent>()

    init {
        file.parentFile?.mkdirs()
        if (file.exists()) {
            file.readLines().asSequence().filter { it.isNotBlank() }
                .mapNotNull { line -> runCatching { json.decodeFromString<SessionEvent>(line) }.getOrNull() }
                .forEach { cache.add(it) }
        }
    }

    val events: List<SessionEvent> get() = cache.toList()
    val lastSeq: Long get() = cache.lastOrNull()?.seq ?: 0L

    /**
     * 追加内容。
     */
    @Synchronized
    fun append(
        type: String,
        message: ChatMsg? = null,
        surfaceOp: SurfaceOp? = null,
        summary: String = "",
        shadowedSeqs: List<Long> = emptyList(),
        shadowedTokens: Int = 0,
        turn: Long? = null,
        error: String? = null,
        provider: String = "",
        model: String = "",
    ): SessionEvent {
        val ev = SessionEvent(
            seq = lastSeq + 1, type = type, message = message, surfaceOp = surfaceOp,
            summary = summary, shadowedSeqs = shadowedSeqs, shadowedTokens = shadowedTokens,
            turn = turn, error = error, provider = provider, model = model,
        )
        cache.add(ev)
        file.appendText(json.encodeToString(SessionEvent.serializer(), ev) + "\n")
        return ev
    }

    /** 最新的未匹配 compaction/start；有则压缩正在进行中。 */
    fun activeLock(): SessionEvent? {
        var start: SessionEvent? = null
        for (ev in cache) {
            when (ev.type) {
                SessionEvent.COMPACT_START -> start = ev
                SessionEvent.COMPACT_END -> start = null
            }
        }
        return start
    }
}
