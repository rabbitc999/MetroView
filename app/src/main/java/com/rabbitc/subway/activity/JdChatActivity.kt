package com.rabbitc.subway.activity

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.rabbitc.subway.R
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.JdUi
import com.rabbitc.subway.jd.JdPipeline
import com.rabbitc.subway.jd.parse.AiConfig
import com.rabbitc.subway.jd.ai.AiClient
import com.rabbitc.subway.jd.chat.ChatEngine
import com.rabbitc.subway.jd.chat.ChatImageStore
import com.rabbitc.subway.jd.chat.ChatImages
import com.rabbitc.subway.jd.chat.ChatMsg
import com.rabbitc.subway.jd.chat.ChatSessionStore
import com.rabbitc.subway.jd.chat.HtmlPreview
import com.rabbitc.subway.jd.chat.ImagePreviewDialog
import com.rabbitc.subway.jd.chat.MsgSource
import com.rabbitc.subway.jd.chat.RichContent
import com.rabbitc.subway.jd.chat.SessionEvent
import com.rabbitc.subway.jd.prompt.Prompts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * JD AI 助手对话页（每条 JD 一份会话）。
 *
 * 文本 + 图片发给多模态模型；「生成招呼语 / 定制简历」作为快捷指令，
 * 产出回填到档案，与详情页原有按钮并存。
 */
class JdChatActivity : Activity() {
    private lateinit var jdId: String
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var pressure: TextView
    private lateinit var imageStore: ChatImageStore
    private lateinit var engine: ChatEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** 已经有图片消息落库、但还没请求模型回复。 */
    private var imageMessagePending = false
    private var busy = false

    companion object {
        private const val PICK_IMAGES = 2001
        const val EXTRA_JD_ID = "jdId"

        /**
         * 打开并载入指定数据。
         *
         * @param activity 宿主 Activity
         * @param jdId jdid 参数
         */
        fun open(activity: Activity, jdId: String) {
            activity.startActivity(Intent(activity, JdChatActivity::class.java).putExtra(EXTRA_JD_ID, jdId))
        }
    }

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_jd_chat)
        jdId = intent.getStringExtra(EXTRA_JD_ID).orEmpty()
        if (jdId.isBlank()) { finish(); return }

        list = findViewById(R.id.chatList)
        scroll = findViewById(R.id.chatScroll)
        input = findViewById(R.id.chatInput)
        pressure = findViewById(R.id.chatPressure)

        val record = JdStores.records(this).get(jdId)
        // 标题直接显示岗位，不再加「AI 助手 · 」前缀
        findViewById<TextView>(R.id.chatTitle).text =
            record?.title?.takeIf { it.isNotBlank() } ?: "AI 助手"

        imageStore = ChatImageStore.from(this)
        val sessions = ChatSessionStore.from(this)
        val log = sessions.log(jdId)
        val cfg = JdStores.profile(this).loadAiConfig()
        val key = JdPipeline.resolveKey(this, cfg.apiKey)
        val endpoint = cfg.copy(apiKey = key)
        engine = ChatEngine(log, AiClient(), endpoint, imageStore)

        // 系统段：JD 档案 + 个人配置（对应 dsh 的 section 装配）。
        // 文案在 resources/prompts/context_jd.tmpl、context_profile.tmpl，空字段整行不出现。
        val profile = JdStores.profile(this).loadProfile()
        val jdCtx = record?.let { Prompts.chatJdContext(it) }.orEmpty()
        val profileCtx = Prompts.chatProfileContext(profile)
        engine.inject(listOf(jdCtx, profileCtx).filter { it.isNotBlank() }.joinToString("\n"), MsgSource.INJECTED)
        // 上次只发了图片、还没等到回复时，重启后允许直接点发送继续
        imageMessagePending = engine.visibleTranscript().lastOrNull()?.let {
            it.role == "user" && it.text.isBlank() && it.images.isNotEmpty()
        } ?: false

        render()
        bindButtons()
    }

    /**
     * 为返回、发送、选图、招呼语与简历按钮绑定点击监听。
     *
     * <p>快捷指令只预填输入框文案，真正提示词取自 [Prompts]，避免把提示词模板硬编码在 Activity 里。</p>
     */
    private fun bindButtons() {
        findViewById<Button>(R.id.chatBack).setOnClickListener { finish() }
        findViewById<View>(R.id.chatSend).setOnClickListener { send() }
        findViewById<View>(R.id.chatImageBtn).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }, PICK_IMAGES)
        }
        findViewById<View>(R.id.chatQuickGreeting).setOnClickListener {
            input.setText("根据当前 JD 生成一段招呼语")
            send(quick = Prompts.quickGreeting(), quickKind = "greeting")
        }
        findViewById<View>(R.id.chatQuickResume).setOnClickListener {
            input.setText("根据当前 JD 定制我的简历")
            send(quick = Prompts.quickResume(), quickKind = "resume")
        }
    }

    /**
     * 处理子页面或系统选择器返回的结果。
     *
     * @param requestCode 请求码
     * @param resultCode 结果码
     * @param data 数据
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_IMAGES || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.getItemCount()) uris.add(clip.getItemAt(i).uri) }
            ?: data.data?.let { uris.add(it) }
        JdUi.bg {
            val names = uris.mapIndexedNotNull { i, uri ->
                // content:// 只在此处读一次并落盘，消息里仅存本地文件名（AGENTS.md 硬规则 6）
                runCatching {
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                        ?.let { bmp -> imageStore.save(jdId, System.currentTimeMillis(), i, bmp) }
                }.getOrNull()
            }
            if (names.isEmpty()) {
                JdUi.ui(this) { JdUi.toast(this, "没有读取到图片") }
                return@bg
            }
            // 选图即写入会话日志：即使不马上发送，重启后图片消息仍在
            engine.appendUserMessage("", names)
            JdUi.ui(this) {
                imageMessagePending = true
                render()
                JdUi.toast(this, "已添加 ${names.size} 张图片，点发送让 AI 看看")
            }
        }
    }

    /**
     * 发送消息并流式展示回复；纯图片消息复用已落库的用户事件。
     *
     * @param quick 快捷指令追加的提示词（招呼语/简历），为空表示普通对话
     * @param quickKind 快捷指令类别，决定回复回填到档案的哪个字段
     */
    private fun send(quick: String? = null, quickKind: String? = null) {
        if (busy) { JdUi.toast(this, "正在回复，请稍候"); return }
        val text = input.text.toString().trim()
        if (text.isBlank() && !imageMessagePending) return
        input.text.clear()
        val kind = quickKind ?: when {
            text.contains("招呼语") -> "greeting"
            text.contains("简历") -> "resume"
            else -> null
        }
        val appendUser = text.isNotBlank()
        // 图片消息已经在选图时落库；这里只补文字消息，避免同一条发两次
        if (appendUser) addBubble(ChatMsg("user", text, MsgSource.USER))
        busy = true

        scope.launch {
            val bubble = addBubble(ChatMsg("assistant", "思考中…", MsgSource.USER))
            val sb = StringBuilder()
            try {
                val answer = engine.send(
                    text = text,
                    imageNames = emptyList(),
                    onDelta = { delta ->
                        sb.append(delta)
                        JdUi.ui(this@JdChatActivity) { bubble.text.text = sb.toString() }
                    },
                    quickCommand = quick,
                    appendUser = appendUser,
                )
                JdUi.ui(this@JdChatActivity) {
                    imageMessagePending = false
                    bindBubble(bubble, ChatMsg("assistant", answer, MsgSource.USER))
                    render()
                    if (kind != null) applyQuickResult(answer, kind)
                }
            } catch (e: Exception) {
                JdUi.ui(this@JdChatActivity) {
                    // 失败不留在普通白气泡里：整条换成红色错误框
                    removeBubble(bubble)
                    addBubble(
                        ChatMsg("assistant", "失败：${e.message ?: "未知错误"}", MsgSource.USER),
                        error = true,
                    )
                    JdUi.toast(this@JdChatActivity, "AI 调用失败：${e.message}")
                }
            } finally {
                busy = false
            }
        }
    }

    /** 快捷指令产出回填档案。 */
    private fun applyQuickResult(answer: String, kind: String) {
        val rec = JdStores.records(this).get(jdId) ?: return
        val cleaned = answer.trim()
        if (kind == "greeting") {
            JdStores.records(this).upsert(rec.copy(greeting = cleaned))
            JdUi.toast(this, "招呼语已回填档案")
        } else if (kind == "resume") {
            JdStores.records(this).upsert(rec.copy(tailoredResumeMd = cleaned))
            JdUi.toast(this, "简历已回填档案")
        }
    }

    /** 气泡里的三个可变区域：文字 / 图片 / SVG·HTML 渲染区。 */
    private data class Bubble(
        val row: View,
        val text: TextView,
        val box: View,
        val imageGrid: LinearLayout,
        val codeGrid: LinearLayout,
    )

    /** 用人类 transcript 渲染：压缩检查点不替换用户看到的历史。 */
    private fun render() {
        // 重建前先销毁 WebView，否则滚动区和 WebView 会互相持有导致泄漏
        for (i in 0 until list.childCount) {
            list.getChildAt(i).findViewById<LinearLayout>(R.id.chatCodeGrid)
                ?.let { HtmlPreview.destroyChildren(it) }
        }
        list.removeAllViews()
        // 注入的 JD/个人情况只给模型看，不显示在聊天流里
        engine.visibleTranscript().forEach { addBubble(it) }
        pressure.text = "≈${engine.pressureTokens()} tokens"
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /**
     * 为一条消息创建气泡视图（错误回复走红色错误布局）。
     *
     * @param msg 要展示的消息
     * @param error 是否按错误样式展示
     * @return 气泡内可更新的视图句柄
     */
    private fun addBubble(msg: ChatMsg, error: Boolean = false): Bubble {
        val layout = when {
            error -> R.layout.item_chat_bubble_error
            msg.role == "user" -> R.layout.item_chat_bubble_user
            else -> R.layout.item_chat_bubble_ai
        }
        val row = layoutInflater.inflate(layout, list, false)
        val bubble = Bubble(
            row = row,
            text = row.findViewById(R.id.chatBubbleText),
            box = row.findViewById(R.id.chatBubbleBox),
            imageGrid = row.findViewById(R.id.chatImageGrid),
            codeGrid = row.findViewById(R.id.chatCodeGrid),
        )
        bindBubble(bubble, msg)
        list.addView(row)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        return bubble
    }

    /** 把一条消息填进气泡：普通文字、图片缩略图、可渲染的 SVG/HTML 块。 */
    private fun bindBubble(bubble: Bubble, msg: ChatMsg) {
        val parsed = RichContent.parse(msg.text)
        val display = buildString {
            append(parsed.text)
            if (msg.source == MsgSource.COMPACTION) append("\n(压缩摘要)")
        }
        bubble.text.text = display
        bubble.box.visibility = if (display.isBlank()) View.GONE else View.VISIBLE

        if (msg.images.isEmpty()) {
            bubble.imageGrid.removeAllViews()
            bubble.imageGrid.visibility = View.GONE
        } else {
            val files = msg.images.mapNotNull { imageStore.file(it) }
            ChatImages.render(bubble.imageGrid, files, ChatImages.dp(this, 210)) {
                ImagePreviewDialog.show(this, it)
            }
        }

        if (parsed.blocks.isEmpty()) {
            HtmlPreview.destroyChildren(bubble.codeGrid)
        } else {
            HtmlPreview.bind(bubble.codeGrid, parsed.blocks, ChatImages.dp(this, 220)) {
                HtmlPreview.showFullScreen(this, it)
            }
        }
    }

    /**
     * 移除一条气泡：先销毁其中的 WebView，再把它从列表里摘掉。
     *
     * @param bubble 待移除的气泡句柄
     */
    private fun removeBubble(bubble: Bubble) {
        HtmlPreview.destroyChildren(bubble.codeGrid)
        list.removeView(bubble.row)
    }
}
