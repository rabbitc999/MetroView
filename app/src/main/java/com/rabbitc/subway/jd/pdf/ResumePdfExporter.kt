package com.rabbitc.subway.jd.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.Spanned
import android.text.style.StyleSpan
import com.rabbitc.subway.jd.parse.ResumeLayout
import com.rabbitc.subway.jd.parse.ResumeLayout.Block
import java.io.File

/**
 * 结构化简历 md → A4 PDF（android.graphics.pdf 离线渲染，无需 LaTeX）。
 *
 * 版式：A4 595×842pt，页边距 42pt；姓名 20pt 加粗、分区标题 13pt 加粗带分隔线、
 * 条目标题 11pt 加粗（时间右对齐）、正文 9.5pt 行距 1.35。页满自动换页。
 *
 * 头部支持一行 2~3 个字段（[Block.MetaRow]），超宽自动折行；
 * **头部照片**（第一个分区标题之前的图片）走右侧一栏：高度等于头部文字总高，
 * 于是「上沿齐姓名、下沿齐最后一条基础信息」，宽度按原图比例；其余图片默认 1 寸
 * （25×35mm ≈ 71×99pt）靠右，想再调就写 `![作品](shot.png:85%)` 指定占正文宽度百分比。
 *
 * 注：排版质量不及桌面 xelatex（resume.cls）链路；后者由 boss-agent-cli
 * `md2resume.py` 负责，App 侧产物（md 文件）可直接交给它编译出刊印级 PDF。
 */
class ResumePdfExporter {

    /**
     * 结果。
     */
    data class Result(val file: File, val pages: Int)

    private val pageW = 595
    private val pageH = 842
    private val margin = 42f
    private val textWidth = (pageW - margin * 2).toInt()

    /** 1 寸证件照：25mm × 35mm，按 1mm = 2.8346pt 折算（≈71×99pt）。 */
    private val photoW = 71f
    private val photoH = 99f

    /** 头部照片与左侧文字的间距。 */
    private val photoGap = 12f

    /**
     * @param imagesDir 图片素材目录（`filesDir/jd/images`）；md 里的 `![照片](avatar.png)` 在这里找
     */
    fun export(md: String, outFile: File, imagesDir: File? = null): Result {
        val blocks = ResumeLayout.parse(md)
        val doc = PdfDocument()
        var pageNo = 1
        var page = doc.startPage(pageInfo(pageNo))
        var canvas: Canvas = page.canvas
        var y = margin

        /**
         * 文本paint。
         *
         * @param size 大小 参数
         * @param bold bold 参数
         * @param color 颜色
         */
        fun textPaint(size: Float, bold: Boolean = false, color: Int = Color.rgb(34, 34, 34)) =
            android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size
                typeface = if (bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
                this.color = color
            }

        val namePaint = textPaint(20f, bold = true)
        val metaPaint = textPaint(9.5f, color = Color.rgb(70, 70, 70))
        val sectionPaint = textPaint(13f, bold = true)
        val itemPaint = textPaint(11f, bold = true)
        val datePaint = textPaint(9f, color = Color.rgb(110, 110, 110))
        val bodyPaint = textPaint(9.5f)
        // 项目符号画成实心圆点：跟正文同色，但比「·」重、且大小可控
        val bulletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bodyPaint.color
            style = Paint.Style.FILL
        }

        /**
         * new分页ifneeded。
         *
         * @param height height 参数
         */
        fun newPageIfNeeded(height: Float) {
            if (y + height > pageH - margin) {
                doc.finishPage(page)
                pageNo++
                page = doc.startPage(pageInfo(pageNo))
                canvas = page.canvas
                y = margin
            }
        }

        /**
         * 绘制。
         *
         * @param layout 布局 参数
         */
        fun draw(layout: StaticLayout) {
            newPageIfNeeded(layout.height.toFloat())
            canvas.save()
            canvas.translate(margin, y)
            layout.draw(canvas)
            canvas.restore()
            y += layout.height + 2f
        }

        /**
         * 布局。
         */
        fun layout(
            text: CharSequence,
            paint: android.text.TextPaint,
            indent: Int = 0,
            lineSpacing: Float = 1.35f,
            width: Int = textWidth,
        ) =
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width - indent)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, lineSpacing)
                .build()

        /** 头部一行 2~3 个字段拼成一段（绘制与量高共用）。 */
        fun metaRowText(fields: List<ResumeLayout.MetaField>): String {
            val sb = StringBuilder()
            fields.forEachIndexed { i, f ->
                if (i > 0) sb.append("   ")
                sb.append(metaLabel(f.key)).append("：").append(f.value)
            }
            return sb.toString()
        }

        // ---------------- 头部照片：右侧一栏，顶齐姓名、底齐基础信息 ----------------
        // 头部块 = 第一个分区标题之前的内容。照片高度取这些文字的总高、宽度按原图比例，
        // 于是照片天然「上沿对齐姓名、下沿对齐最后一条基础信息」；头部文字按剩余宽度折行。
        val headerEnd = blocks.indexOfFirst { it is Block.SectionTitle }.let { if (it < 0) blocks.size else it }
        val head = blocks.subList(0, headerEnd)
        // 照片必须排在姓名/基础信息之后才算「头部照片」（写在姓名之前按普通图片处理）
        val firstHeadText = head.indexOfFirst { it is Block.Name || it is Block.Meta || it is Block.MetaRow }
        val headPhotoIdx = head.indexOfFirst { it is Block.Image }
        val headPhoto = if (firstHeadText in 0 until headPhotoIdx) head[headPhotoIdx] as Block.Image else null
        val headBmp = headPhoto?.let { loadBitmap(it.ref, imagesDir) }
        val headerTop = y
        var headColW = photoW
        var headerH = 0f
        if (headBmp != null) {
            // 高度与列宽互相决定，迭代两次收敛：列变窄 → 文字可能折行 → 头部变高 → 列再变宽
            repeat(2) {
                val w = (textWidth - headColW - photoGap).toInt()
                var h = 0f
                for (b in blocks.subList(0, headerEnd)) {
                    h += when (b) {
                        is Block.Name -> layout(b.text, namePaint, width = w).height + 2f
                        is Block.Meta -> layout("${metaLabel(b.key)}：${b.value}", metaPaint, width = w).height + 2f
                        is Block.MetaRow -> layout(metaRowText(b.fields), metaPaint, width = w).height + 2f
                        else -> 0f
                    }
                }
                headerH = h
                headColW = (headerH * headBmp.width / headBmp.height)
                    .coerceIn(photoW * 0.5f, textWidth * 0.32f)
            }
        }

        /** 头部文字可用宽度：照片列占掉右侧一条（只在头部区域生效）。 */
        fun textW(): Int =
            if (headBmp != null && y < headerTop + headerH - 1f) (textWidth - headColW - photoGap).toInt()
            else textWidth

        /** 头部一行 2~3 个字段：拼成一段，靠 StaticLayout 自动折行。 */
        fun drawMetaRow(fields: List<ResumeLayout.MetaField>, paint: android.text.TextPaint) {
            if (fields.isEmpty()) return
            draw(layout(metaRowText(fields), paint, width = textW()))
        }

        /** 图片：默认 1 寸证件照尺寸靠右；指定百分比时按正文宽度比例等比缩放。 */
        fun drawImage(img: Block.Image) {
            val bmp = loadBitmap(img.ref, imagesDir)
            if (bmp == null) {
                draw(layout("［图片未找到：${img.ref}］", metaPaint))
                return
            }
            val maxW = if (img.widthPercent < 100) textWidth * img.widthPercent / 100f else photoW
            val maxH = if (img.widthPercent < 100) pageH.toFloat() else photoH
            val scale = minOf(maxW / bmp.width, maxH / bmp.height)
            val w = bmp.width * scale
            val h = bmp.height * scale
            newPageIfNeeded(h + 6f)
            val left = if (w <= textWidth * 0.6f) pageW - margin - w else margin
            canvas.drawBitmap(bmp, null, android.graphics.RectF(left, y, left + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
            if (!img.alt.isNullOrBlank()) {
                val capW = metaPaint.measureText(img.alt)
                canvas.drawText(img.alt, left + (w - capW) / 2f, y + h + 8f, metaPaint)
                y += h + 12f
            } else {
                y += h + 6f
            }
            bmp.recycle()
        }

        /** 头部照片：高度 = 头部块高度，宽度按比例；不画 alt 说明（证件照无需标注）。 */
        fun drawHeaderPhoto(bmp: Bitmap, boxH: Float) {
            val aspect = bmp.width.toFloat() / bmp.height
            var w = boxH * aspect
            var h = boxH
            if (w > textWidth * 0.32f) {
                w = textWidth * 0.32f
                h = w / aspect
            }
            val left = pageW - margin - w
            canvas.drawBitmap(
                bmp, null,
                android.graphics.RectF(left, headerTop, left + w, headerTop + h),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            bmp.recycle()
        }

        for (b in blocks) {
            when (b) {
                is Block.Name -> draw(layout(b.text, namePaint, width = textW()))
                is Block.Meta -> draw(layout("${metaLabel(b.key)}：${b.value}", metaPaint, width = textW()))
                is Block.MetaRow -> drawMetaRow(b.fields, metaPaint)
                is Block.TagRow -> draw(layout("技能标签：" + b.tags.joinToString(" · "), metaPaint))
                is Block.SectionTitle -> {
                    y += 8f
                    draw(layout(b.text, sectionPaint))
                    newPageIfNeeded(10f)
                    val lp = Paint().apply {
                        strokeWidth = 0.8f
                        color = Color.rgb(180, 180, 180)
                    }
                    canvas.drawLine(margin, y, pageW - margin, y, lp)
                    y += 10f
                }
                is Block.ItemTitle -> {
                    val date = listOfNotNull(b.start, b.end).joinToString(" - ")
                    val dateW = if (date.isEmpty()) 0f else datePaint.measureText(date)
                    val head = layout(b.title, itemPaint, indent = (dateW + 10f).toInt())
                    newPageIfNeeded(head.height.toFloat())
                    canvas.save()
                    canvas.translate(margin, y)
                    head.draw(canvas)
                    canvas.restore()
                    if (date.isNotEmpty()) {
                        canvas.drawText(date, pageW - margin - dateW, y + itemPaint.textSize, datePaint)
                    }
                    y += head.height + 4f
                }
                is Block.Bullet -> {
                    // 悬挂缩进：正文每一行都从缩进槽右侧开始，圆点画在槽里。
                    // 原来是把「· 」拼进文本再整体左缩进，结果续行跟圆点对齐、而不是跟正文对齐，
                    // 看着像没缩进；而且「·」在 9.5pt 下小得几乎看不见。
                    val dotSlot = (bodyPaint.textSize * 1.2f).toInt()
                    val span = SpannableStringBuilder()
                    if (b.bold != null) {
                        val start = span.length
                        span.append("${b.bold}：")
                        span.setSpan(StyleSpan(Typeface.BOLD), start, span.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    span.append(b.text)
                    val sl = StaticLayout.Builder
                        .obtain(span, 0, span.length, bodyPaint, textWidth - dotSlot)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0f, 1.35f)
                        .setIndents(intArrayOf(dotSlot), null)
                        .build()
                    newPageIfNeeded(sl.height.toFloat())
                    canvas.save()
                    canvas.translate(margin, y)
                    sl.draw(canvas)
                    // 实心圆点：半径 0.18em，纵向落在首行大写字母的视觉中心
                    canvas.drawCircle(
                        dotSlot * 0.42f,
                        bodyPaint.textSize * 0.62f,
                        bodyPaint.textSize * 0.18f,
                        bulletPaint,
                    )
                    canvas.restore()
                    y += sl.height + 2f
                }
                is Block.Image -> if (headBmp != null && b === headPhoto) {
                    drawHeaderPhoto(headBmp, headerH)
                    // 照片不占额外高度：头部结束后直接往下走
                    y = maxOf(y, headerTop + headerH) + 8f
                } else {
                    drawImage(b)
                }
            }
        }

        doc.finishPage(page)
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { doc.writeTo(it) }
        doc.close()
        return Result(outFile, pageNo)
    }

    /** 头部字段的中文标签（theme 等内部字段 parse 阶段已丢弃）。 */
    private fun metaLabel(key: String): String = when (key) {
        "intention" -> "求职意向"
        "phone" -> "电话"
        "email" -> "邮箱"
        "major" -> "专业"
        "education" -> "学历"
        "github" -> "GitHub"
        "version" -> "版本"
        "city" -> "城市"
        "age" -> "年龄"
        "wechat" -> "微信"
        "blog" -> "博客"
        "website" -> "主页"
        "school" -> "院校"
        "workyears" -> "工作经验"
        "status" -> "状态"
        else -> key
    }

    /**
     * 分页信息。
     *
     * @param no no 参数
     */
    private fun pageInfo(no: Int) = PdfDocument.PageInfo.Builder(pageW, pageH, no).create()

    /** 先按绝对路径找，再按素材目录 + 文件名找。 */
    private fun loadBitmap(ref: String, imagesDir: File?): Bitmap? = runCatching {
        val direct = File(ref)
        val f = when {
            direct.isAbsolute && direct.exists() -> direct
            imagesDir != null -> File(imagesDir, File(ref).name)
            else -> null
        }
        if (f == null || !f.exists()) null else BitmapFactory.decodeFile(f.absolutePath)
    }.getOrNull()
}
