package com.rabbitc.subway.jd.chat

/**
 * Surface 投影：日志的有序「模型可见消息」视图（dsh 的 surface layer）。
 *
 * - 只有 [SessionEvent.MESSAGE_TYPES] 且带 surfaceOp 的事件进入 surface。
 * - `append` 追加一个节点；`replace` 遮蔽 [startSeq, endSeq] 之间的节点，
 *   把检查点放在被遮蔽范围的第一个位置。原始事件仍在日志里，可确定性回放。
 * - 人类 transcript 用 [appendOnlyMessages]：替换检查点不出现，用户看到的是原文。
 */
data class SurfaceNode(
    val seq: Long,
    val message: ChatMsg,
    val isReplacement: Boolean = false,
)

/**
 * surface。
 */
data class Surface(val nodes: List<SurfaceNode>) {
    /** 发给模型的消息序列（跳过空文本、无图的节点）。 */
    fun modelMessages(): List<ChatMsg> = nodes.map { it.message }
        .filter { it.text.isNotBlank() || it.images.isNotEmpty() }

    /**
     * 系统messages。
     */
    fun systemMessages(): List<ChatMsg> = nodes.map { it.message }
        .filter { it.role == "system" && it.text.isNotBlank() }

    /**
     * 大小。
     */
    fun size(): Int = nodes.size

    companion object {
        val EMPTY = Surface(emptyList())
    }
}

/** 纯函数：把事件列表折叠成 surface。 */
fun foldSurface(events: List<SessionEvent>): Surface {
    val nodes = mutableListOf<SurfaceNode>()
    for (ev in events) {
        if (ev.message == null || ev.surfaceOp == null) continue
        if (ev.type !in SessionEvent.MESSAGE_TYPES) continue
        when (ev.surfaceOp.op) {
            "append" -> nodes.add(SurfaceNode(ev.seq, ev.message))
            "replace" -> {
                val start = ev.surfaceOp.startSeq
                val end = ev.surfaceOp.endSeq
                val first = nodes.indexOfFirst { it.seq == start }
                if (first >= 0) {
                    val lastIdx = nodes.indexOfFirst { it.seq == end }.let { if (it >= 0) it else first }
                    val removeTo = maxOf(first, lastIdx)
                    val replacement = SurfaceNode(ev.seq, ev.message, isReplacement = true)
                    nodes[first] = replacement
                    if (removeTo > first) {
                        nodes.subList(first + 1, removeTo + 1).clear()
                    }
                } else {
                    // 检查点落在已被更早压缩遮蔽的范围：按位置近似插入，保证回放不丢摘要。
                    nodes.add(SurfaceNode(ev.seq, ev.message, isReplacement = true))
                }
            }
        }
    }
    return Surface(nodes)
}

/** 人类可读 transcript：只看 append 事件，压缩检查点不替换用户看到的内容。 */
fun appendOnlyMessages(events: List<SessionEvent>): List<ChatMsg> =
    events.asSequence()
        .filter { it.message != null && it.surfaceOp?.op == "append" && it.type in SessionEvent.MESSAGE_TYPES }
        .mapNotNull { it.message }
        .toList()

/** 找到工具调用/结果配对的安全边界：不在未回答的工具调用中间切分。 */
fun toolPairingBalancedAt(events: List<SessionEvent>, seq: Long): Boolean {
    var depth = 0
    for (ev in events) {
        if (ev.seq > seq) break
        val msg = ev.message ?: continue
        if (ev.type == SessionEvent.ASSISTANT && msg.text.contains("tool_call")) depth++
        if (ev.type == SessionEvent.TOOL_RESULT && depth > 0) depth--
    }
    return depth == 0
}
