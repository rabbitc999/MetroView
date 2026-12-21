package com.rabbitc.subway.jd.chat

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.rabbitc.subway.R
import kotlin.math.roundToInt

/**
 * 把 AI 输出的 ```svg / ```html 渲染成图（参考 ai-companion 的 HtmlPreview）。
 *
 * 用 WebView 是因为 SVG / HTML 本来就是浏览器原生渲染目标，CSS 渐变、滤镜、动效都能原样生效，
 * 不用额外引 SVG 库。安全边界：开启 JS 但不注入任何 @JavascriptInterface，
 * 禁止文件与 content 访问，模型脚本拿不到原生能力。
 */
object HtmlPreview {

    private const val MAX_SVG_HEIGHT_DP = 300
    private const val MIN_SVG_HEIGHT_DP = 120
    private const val HTML_HEIGHT_DP = 160
    private const val MAX_HTML_HEIGHT_DP = 320

    /**
     * 绑定数据与视图。
     */
    fun bind(
        container: LinearLayout,
        blocks: List<RichContent.Block>,
        maxWidthPx: Int,
        onOpen: (RichContent.Block) -> Unit,
    ): Boolean {
        destroyChildren(container)
        if (blocks.isEmpty()) {
            container.visibility = LinearLayout.GONE
            return false
        }
        container.visibility = LinearLayout.VISIBLE

        val context = container.context
        val gap = ChatImages.dp(context, 6)
        blocks.forEachIndexed { index, block ->
            val isSvg = block.code.contains("<svg", true)
            val wrapper = FrameLayout(context).apply {
                if (isSvg) setBackgroundResource(R.drawable.bg_search_bar)
                val pad = ChatImages.dp(context, 6)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(maxWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = if (index == 0) 0 else gap
                }
            }
            val height = heightFor(block, maxWidthPx, context)
            val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
            val web = createWebView(context).apply { layoutParams = params }
            if (!block.code.contains("<svg", true)) {
                // HTML 高度未知：加载完读一次 scrollHeight 再收紧/撑开。
                val density = context.resources.displayMetrics.density
                val minPx = ChatImages.dp(context, 80)
                val maxPx = ChatImages.dp(context, MAX_HTML_HEIGHT_DP)
                web.webViewClient = object : WebViewClient() {
                    /**
                     * WebView 页面加载完成回调。
                     *
                     * @param view 视图
                     * @param url 链接 参数
                     */
                    override fun onPageFinished(view: WebView, url: String?) {
                        view.evaluateJavascript(MEASURE_JS) { value ->
                            val css = value?.trim()?.toFloatOrNull() ?: return@evaluateJavascript
                            if (css <= 0f) return@evaluateJavascript
                            val target = (css * density).toInt().coerceIn(minPx, maxPx)
                            if (target != params.height) {
                                params.height = target
                                view.requestLayout()
                            }
                        }
                    }
                }
            }
            web.loadDataWithBaseURL(null, buildHtml(block), "text/html", "utf-8", null)
            wrapper.addView(web)

            // WebView 会吃掉触摸事件；盖透明层接点击，滑动仍交给外层 ScrollView。
            val tap = View(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                isClickable = true
                setOnClickListener { onOpen(block) }
            }
            wrapper.addView(tap)
            container.addView(wrapper)
        }
        return true
    }

    /** 离开屏幕或重渲染前必须销毁，WebView 持有 Context，不销毁会漏内存。 */
    fun destroyChildren(container: LinearLayout) {
        for (i in 0 until container.childCount) {
            val wrapper = container.getChildAt(i) as? FrameLayout ?: continue
            for (j in 0 until wrapper.childCount) {
                (wrapper.getChildAt(j) as? WebView)?.let {
                    it.stopLoading()
                    it.destroy()
                }
            }
        }
        container.removeAllViews()
    }

    /**
     * 创建web视图。
     *
     * @param context 上下文
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView =
        WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isClickable = false
            isFocusable = false
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                loadsImagesAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                textZoom = 100
            }
            webViewClient = WebViewClient()
        }

    /**
     * height为。
     *
     * @param block block 参数
     * @param widthPx widthpx 参数
     * @param context 上下文
     */
    private fun heightFor(block: RichContent.Block, widthPx: Int, context: Context): Int {
        val minHeight = ChatImages.dp(context, MIN_SVG_HEIGHT_DP)
        val maxHeight = ChatImages.dp(context, MAX_SVG_HEIGHT_DP)
        if (!block.code.contains("<svg", true)) return ChatImages.dp(context, HTML_HEIGHT_DP)

        val box = VIEW_BOX.find(block.code)
        if (box != null) {
            val w = box.groupValues[3].toFloatOrNull() ?: 0f
            val h = box.groupValues[4].toFloatOrNull() ?: 0f
            if (w > 0f && h > 0f) {
                return (widthPx * h / w).roundToInt().coerceIn(minHeight, maxHeight)
            }
        }
        return minHeight + (maxHeight - minHeight) / 2
    }

    private val VIEW_BOX = Regex("""viewBox\s*=\s*["']\s*([-\d.]+)[\s,]+([-\d.]+)[\s,]+([-\d.]+)[\s,]+([-\d.]+)""")

    private const val MEASURE_JS =
        "(function(){var d=document.documentElement;var b=document.body;" +
            "return Math.max(d?d.scrollHeight:0,b?b.scrollHeight:0,d?d.offsetHeight:0);})()"

    /** 全屏时把内容撑到屏幕大小；zoom 重新排版，字不会糊。 */
    private const val FIT_JS =
        "(function(){var done=false;function fit(){if(done)return;var w=document.querySelector('.cp-wrap');" +
            "if(!w)return;var vw=window.innerWidth,vh=window.innerHeight;" +
            "var r=w.getBoundingClientRect(),rw=r.width||1,rh=r.height||1;if(rw<2)return;done=true;" +
            "var s=Math.min(vw*0.94/rw,vh*0.94/rh);if(Math.abs(s-1)>0.02)w.style.zoom=s;}" +
            "setTimeout(fit,30);setTimeout(fit,200);})()"

    /**
     * 构建HTML。
     *
     * @param block block 参数
     * @param fullScreen fullscreen 参数
     */
    private fun buildHtml(block: RichContent.Block, fullScreen: Boolean = false): String {
        val code = block.code
        val isFullPage = code.contains("<html", true) || code.contains("<!doctype", true)
        if (isFullPage) {
            return if (code.contains("name=\"viewport\"", true)) code else injectViewport(code)
        }
        if (fullScreen) {
            return """
                <!doctype html>
                <html><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>
                  html, body { margin: 0; padding: 0; height: 100%; background: #000000; overflow: hidden; }
                  body {
                    display: flex; align-items: center; justify-content: center;
                    font-family: -apple-system, "PingFang SC", sans-serif;
                  }
                  .cp-wrap { flex: none; }
                  ${svgRule(code)}
                </style>
                </head><body><div class="cp-wrap">$code</div>
                <script>$FIT_JS</script></body></html>
            """.trimIndent()
        }
        return """
            <!doctype html>
            <html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              html, body { margin: 0; padding: 0; background: transparent; }
              body { font-family: -apple-system, "PingFang SC", sans-serif; }
              svg { display: block; width: 100%; height: auto; }
            </style>
            </head><body>$code</body></html>
        """.trimIndent()
    }

    /**
     * svgrule。
     *
     * @param code code 参数
     */
    private fun svgRule(code: String): String {
        val box = VIEW_BOX.find(code) ?: return ".cp-wrap svg { display: block; max-width: 100vw; max-height: 100vh; }"
        val w = box.groupValues[3].toFloatOrNull() ?: 0f
        val h = box.groupValues[4].toFloatOrNull() ?: 0f
        return if (w > 0f && h > 0f) {
            ".cp-wrap svg { display: block; width: ${w}px; height: ${h}px; }"
        } else {
            ".cp-wrap svg { display: block; max-width: 100vw; max-height: 100vh; }"
        }
    }

    /**
     * 显示fullscreen。
     *
     * @param context 上下文
     * @param block block 参数
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun showFullScreen(context: Context, block: RichContent.Block) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val web = createWebView(context).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = true
            isClickable = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.setSupportZoom(true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            loadDataWithBaseURL(null, buildHtml(block, fullScreen = true), "text/html", "utf-8", null)
        }
        root.addView(web)
        val hint = TextView(context).apply {
            text = "双指缩放 · 点这里关闭"
            setTextColor(Color.WHITE)
            textSize = 12f
            setBackgroundResource(R.drawable.bg_preview_hint)
            val padH = ChatImages.dp(context, 12)
            val padV = ChatImages.dp(context, 6)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = ChatImages.dp(context, 32)
                marginEnd = ChatImages.dp(context, 16)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(hint)
        dialog.setContentView(root)
        dialog.window?.let {
            it.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            it.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        dialog.setOnDismissListener {
            web.stopLoading()
            web.destroy()
        }
        dialog.show()
    }

    /**
     * injectviewport。
     *
     * @param html HTML 参数
     */
    private fun injectViewport(html: String): String {
        val meta = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html) ?: return meta + html
        return html.substring(0, head.range.last + 1) + meta + html.substring(head.range.last + 1)
    }
}
