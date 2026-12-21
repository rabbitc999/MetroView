package com.rabbitc.subway.activity

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.about.AboutStory

/**
 * 作者的故事：全屏阅读页，内容来自 `assets/about/story.md`。
 *
 * 方向按块渲染（标题 / 章节号 / 段落 / 列表 / 代码块 / 分隔线 / 署名），而不是把整篇
 * 塞进一个 TextView —— 一篇四千字的文章，段落间距和代码块底色决定了它还能不能读下去。
 *
 * 退出再进来会回到上次的位置：读长文最烦的就是手滑退出后又从第一段开始。
 */
class AboutStoryActivity : AppCompatActivity() {

    private lateinit var scroll: ScrollView

    private val prefs by lazy { getSharedPreferences("about_story", MODE_PRIVATE) }

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about_story)

        findViewById<TextView>(R.id.editorTitle).text = "作者的故事"
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }
        scroll = findViewById(R.id.storyScroll)

        val md = runCatching {
            assets.open("about/story.md").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (md.isNullOrBlank()) {
            Toast.makeText(this, "故事文件缺失", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        render(AboutStory.parse(md))

        // 恢复上次读到的地方（等布局完成，否则 scrollTo 会被人 measure 冲掉）
        val saved = prefs.getInt(KEY_SCROLL, 0)
        if (saved > 0) scroll.post { scroll.scrollTo(0, saved) }
    }

    /**
     * 生命周期回调：界面让出前台时暂停耗时任务。
     */
    override fun onPause() {
        super.onPause()
        prefs.edit().putInt(KEY_SCROLL, scroll.scrollY).apply()
    }

    // ==================== 渲染 ====================

    /**
     * 刷新页面展示。
     *
     * @param blocks blocks 参数
     */
    private fun render(blocks: List<AboutStory.Block>) {
        val box = findViewById<LinearLayout>(R.id.storyBox)
        box.removeAllViews()
        blocks.forEach { b ->
            when (b) {
                is AboutStory.Block.Title -> {
                    box.addView(
                        text(b.text, 21f, R.color.qq_text, bold = true, top = dp(6), bottom = dp(2))
                    )
                }

                is AboutStory.Block.Heading -> box.addView(heading(b.num))

                is AboutStory.Block.Para -> {
                    box.addView(text(inline(b.text), 15f, R.color.qq_text, top = dp(14)))
                }

                is AboutStory.Block.Bullet -> {
                    val sp = SpannableStringBuilder(inline(b.text))
                    // 悬挂缩进 + 圆点：换行后与正文对齐，不回到圆点下面
                    sp.setSpan(
                        BulletSpan(dp(14), color(R.color.qq_blue)),
                        0, sp.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    box.addView(text(sp, 15f, R.color.qq_text, top = dp(8), left = dp(4)))
                }

                is AboutStory.Block.Code -> box.addView(code(b.lines))

                AboutStory.Block.Rule -> box.addView(rule())

                is AboutStory.Block.Sign -> {
                    box.addView(
                        text(b.text, 13f, R.color.qq_muted, top = dp(24), gravity = Gravity.END)
                    )
                }
            }
        }
    }

    /**
     * 章节号：「一」加右侧一条细线。
     *
     * 这篇的小节只有编号没有标题，而「一」「二」「三」本身就是横笔画——要是在上方再加一条
     * 装饰线，看着就是两道杠。所以线放到右边，读起来像「一 ————」这种传统章节分隔。
     */
    private fun heading(num: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(30) }
        }
        row.addView(text(num, 15f, R.color.qq_blue_dark, bold = true))
        row.addView(View(this).apply {
            setBackgroundColor(color(R.color.qq_line))
            layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f).apply { marginStart = dp(10) }
        })
        return row
    }

    /**
     * 代码块：等宽 + 灰底。
     *
     * 字号按最长一行自动缩：手机屏宽就三百多 dp，二十几行的代码里只要有一行超宽，
     * 折行之后缩进全乱，比字小更难读。缩到 9sp 还放不下就只能让它折了。
     */
    private fun code(lines: List<String>): View = TextView(this).apply {
        text = lines.joinToString("\n")
        typeface = Typeface.MONOSPACE
        textSize = fitCodeSize(lines)
        setTextColor(color(R.color.qq_text))
        setLineSpacing(0f, 1.35f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(color(R.color.qq_field))
        }
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) }
    }

    /** 最长一行按 12sp 量出来的宽度超过可用宽度时，按比例缩字号，下限 9sp。 */
    private fun fitCodeSize(lines: List<String>): Float {
        val probe = android.graphics.Paint().apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f * resources.displayMetrics.scaledDensity
        }
        val widest = lines.maxOfOrNull { probe.measureText(it) } ?: 0f
        val avail = resources.displayMetrics.widthPixels - dp(40) - dp(24)
        if (widest <= avail || widest <= 0f) return 12f
        return (12f * avail / widest).coerceAtLeast(9f)
    }

    /**
     * 规则条目数据模型。
     */
    private fun rule() = View(this).apply {
        setBackgroundColor(color(R.color.qq_line))
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1)).apply {
            topMargin = dp(26)
            bottomMargin = dp(6)
        }
    }

    /**
     * 行内样式：`` `代码` `` 走等宽字体 + 强调色，`**粗体**` 走加粗。
     *
     * 这篇正文里唯一会出现的行内标记就是反引号和加粗，所以手写扫描就够了。
     */
    private fun inline(src: String): CharSequence {
        val sb = SpannableStringBuilder()
        var i = 0
        while (i < src.length) {
            val tick = src.indexOf('`', i)
            val star = src.indexOf("**", i)
            val next = when {
                tick < 0 -> star
                star < 0 -> tick
                else -> minOf(tick, star)
            }
            if (next < 0) {
                sb.append(src, i, src.length)
                break
            }
            sb.append(src, i, next)
            if (next == tick) {
                val end = src.indexOf('`', tick + 1)
                if (end < 0) {                       // 落单的反引号，按普通字符处理
                    sb.append(src, tick, src.length)
                    break
                }
                val start = sb.length
                sb.append(src, tick + 1, end)
                sb.setSpan(TypefaceSpan(Typeface.MONOSPACE), start, sb.length, SPAN)
                sb.setSpan(ForegroundColorSpan(color(R.color.qq_blue_dark)), start, sb.length, SPAN)
                i = end + 1
            } else {
                val end = src.indexOf("**", star + 2)
                if (end < 0) {
                    sb.append(src, star, src.length)
                    break
                }
                val start = sb.length
                sb.append(src, star + 2, end)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, SPAN)
                i = end + 2
            }
        }
        return sb
    }

    /**
     * 返回展示用的文本。
     */
    private fun text(
        content: CharSequence,
        size: Float,
        colorRes: Int,
        bold: Boolean = false,
        top: Int = 0,
        bottom: Int = 0,
        left: Int = 0,
        gravity: Int = Gravity.START,
    ) = TextView(this).apply {
        text = content
        textSize = size
        setTextColor(color(colorRes))
        setLineSpacing(dp(6).toFloat(), 1.0f)
        this.gravity = gravity
        if (bold) setTypeface(typeface, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = top
            bottomMargin = bottom
            marginStart = left
        }
    }

    /**
     * 颜色。
     *
     * @param res res 参数
     */
    private fun color(res: Int): Int = getColor(res)
    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param v v 参数
     */
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val KEY_SCROLL = "scroll"
        private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        private const val SPAN = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
    }
}
