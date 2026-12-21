package com.rabbitc.subway.jd.chat

import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.parse.AiConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * JD AI 对话引擎：把「注入 → 装配 → 计量 → 压缩 → 调用」串成一次轮次。
 *
 * 与 dsh 一致的语义：
 * - 上下文注入通过 [inject] 写入待领取队列，在下一个 pre-step 边界生效；
 * - 用户消息直接 [send]，与注入上下文分门别类（source）；
 * - 请求前压力检查会自动压缩；提供方确认溢出则强制压缩后重试一次。
 */
class ChatEngine(
    private val log: EventLog,
    private val client: AiClient,
    private val endpoint: AiConfig,
    private val images: ChatImageStore,
    private val policy: CompactPolicy = CompactPolicy(),
) {
    /** 待领取的注入上下文（dsh 的 next-step inbox）。 */
    private val inbox = mutableListOf<ChatMsg>()

    /** 注入补充上下文。不唤醒模型，下一次 send 时一并领取。 */
    fun inject(text: String, source: String = MsgSource.INJECTED) {
        if (text.isBlank()) return
        inbox.add(ChatMsg("user", text.trim(), source))
    }

    /**
     * 选图后立即写入一条用户消息，保证图片消息落进会话日志、重启后还在。
     * 只记录，不唤醒模型；真正回复仍由 [send] 触发。
     */
    fun appendUserMessage(text: String, imageNames: List<String> = emptyList()): ChatMsg {
        val msg = ChatMsg("user", text.trim(), MsgSource.USER, imageNames)
        log.append(SessionEvent.USER, message = msg, surfaceOp = SurfaceOp.append())
        return msg
    }

    /**
     * 发送一条用户消息，返回 assistant 文本。
     * [onDelta] 用于流式显示；[quickCommand] 为快捷指令（生成招呼语/简历）的系统追加指令。
     * [appendUser] 为 false 时只请求模型，不再追加用户事件（图片消息已在选图时落库）。
     */
    suspend fun send(
        text: String,
        imageNames: List<String> = emptyList(),
        onDelta: (String) -> Unit = {},
        quickCommand: String? = null,
        appendUser: Boolean = true,
    ): String = withContext(Dispatchers.IO) {
        // 1) 领取注入上下文（pre-step 边界）
        val pending = inbox.toList(); inbox.clear()
        pending.forEach { msg ->
            log.append(SessionEvent.USER, message = msg, surfaceOp = SurfaceOp.append())
        }

        // 2) 写入用户消息（图片只记文件名）；图片消息可能已经在选图时写入
        if (appendUser) {
            log.append(
                SessionEvent.USER,
                message = ChatMsg("user", text.trim(), MsgSource.USER, imageNames),
                surfaceOp = SurfaceOp.append(),
            )
        }

        // 3) 压力检查 + 自动压缩（quickCommand 额外占预算）
        val compactor = CompactionEngine(log, client, endpoint, policy)
        compactor.compactIfNeeded(force = false)

        // 4) 装配请求：system 段 + surface + 快捷指令
        val surface = foldSurface(log.events)
        val messages = mutableListOf<AiClient.Message>()
        surface.systemMessages().firstOrNull()?.let { messages.add(AiClient.Message("system", it.text)) }
        surface.modelMessages().filter { it.role != "system" }.forEach { msg ->
            val urls = msg.images.mapNotNull { images.dataUrl(it) }
            messages.add(AiClient.Message(msg.role, msg.text, urls))
        }
        if (!quickCommand.isNullOrBlank()) messages.add(AiClient.Message("system", quickCommand))

        // 5) 调用：先流式，溢出则强制压缩后重试一次
        var answer = runCatching {
            client.streamChat(endpoint, messages) { delta -> onDelta(delta); true }
        }.getOrElse { e ->
            // 只有提供方明确报溢出才压缩重试；网络/鉴权异常直接上抛，避免掩盖真正故障
            if (e is AiClient.AiException && e.code == AiClient.AiException.CODE_OVERFLOW) {
                val recovered = compactor.compactIfNeeded(force = true)
                if (recovered != null) {
                    val retryMessages = foldSurface(log.events).modelMessages().map { msg ->
                        AiClient.Message(msg.role, msg.text, msg.images.mapNotNull { images.dataUrl(it) })
                    }.toMutableList()
                    if (!quickCommand.isNullOrBlank()) retryMessages.add(AiClient.Message("system", quickCommand))
                    client.streamChat(endpoint, retryMessages) { delta -> onDelta(delta); true }
                } else throw e
            } else throw e
        }

        if (answer.isBlank()) answer = "（模型未返回内容）"
        log.append(
            SessionEvent.ASSISTANT,
            message = ChatMsg("assistant", answer, MsgSource.USER),
            surfaceOp = SurfaceOp.append(),
        )
        answer
    }

    /** 当前会话的模型可见消息（UI 渲染用）。 */
    fun surface(): Surface = foldSurface(log.events)

    /** 完整 transcript（含注入上下文，调试/回放用）。 */
    fun transcript(): List<ChatMsg> = appendOnlyMessages(log.events)

    /** 聊天页显示用：注入的 JD/个人情况属于系统上下文，不占用户消息流。 */
    fun visibleTranscript(): List<ChatMsg> =
        appendOnlyMessages(log.events).filter { it.source != MsgSource.INJECTED }

    /**
     * 估算当前模型可见上下文的压力 token 数。
     *
     * <p>与压缩引擎共用 [TokenMeter] 口径，UI 显示的占用值与压缩阈值判断始终一致；
     * 不调用模型，仅按字符数与图片数做启发式估算。</p>
     *
     * @return 当前 surface 的估算 token 数
     */
    fun pressureTokens(): Int = TokenMeter.surface(foldSurface(log.events))
}
