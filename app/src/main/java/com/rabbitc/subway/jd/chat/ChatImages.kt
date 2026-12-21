package com.rabbitc.subway.jd.chat

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import java.io.File
import kotlin.math.roundToInt

/**
 * 气泡里的图片渲染（参考 ai-companion 的 ImageMessages）。
 *
 * 单张按原比例铺满，最多 210dp 宽 / 260dp 高；两张及以上排两列方形网格，最多 6 张。
 * 解码按目标像素降采样并进 LruCache，避免相册原图直接进 ImageView 导致 OOM。
 */
object ChatImages {

    private const val MAX_IMAGES = 6
    private const val CACHE_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        /**
         * 大小的。
         *
         * @param key 键
         * @param value 值
         */
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param context 上下文
     * @param value 值
     */
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    /**
     * 刷新页面展示。
     */
    fun render(
        container: LinearLayout,
        files: List<File>,
        maxWidthPx: Int,
        onOpen: (File) -> Unit,
    ) {
        container.removeAllViews()
        val shown = files.take(MAX_IMAGES)
        if (shown.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val context = container.context
        val gap = dp(context, 4)
        val corner = dp(context, 10).toFloat()

        if (shown.size == 1) {
            val file = shown.first()
            val (width, height) = sizeFor(file, maxWidthPx, dp(context, 260), dp(context, 120))
            container.addView(imageView(context, file, width, height, corner, onOpen))
            return
        }

        val cell = (maxWidthPx - gap) / 2
        var row: LinearLayout? = null
        shown.forEachIndexed { index, file ->
            if (index % 2 == 0) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = if (index == 0) 0 else gap }
                }
                container.addView(row)
            }
            val view = imageView(context, file, cell, cell, corner, onOpen)
            view.layoutParams = LinearLayout.LayoutParams(cell, cell).apply {
                if (index % 2 == 1) marginStart = gap
            }
            row?.addView(view)
        }
    }

    /**
     * 图片视图。
     */
    private fun imageView(
        context: Context,
        file: File,
        width: Int,
        height: Int,
        corner: Float,
        onOpen: (File) -> Unit,
    ): ShapeableImageView {
        val view = ShapeableImageView(context)
        view.layoutParams = LinearLayout.LayoutParams(width, height)
        view.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, corner)
            .build()
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        val bitmap = load(file, maxOf(width, height))
        if (bitmap != null) {
            view.setImageBitmap(bitmap)
        } else {
            // 文件被清理掉了：留一个灰块，至少不会显示成破图
            view.setBackgroundColor(0xFFF1F2F4.toInt())
        }
        view.setOnClickListener { onOpen(file) }
        return view
    }

    /** 单图尺寸：保持原图宽高比，不裁剪；超高就把宽度反过来压。 */
    private fun sizeFor(file: File, maxWidth: Int, maxHeight: Int, minHeight: Int): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return maxWidth to maxHeight / 2
        val ratio = bounds.outHeight.toFloat() / bounds.outWidth

        var width = maxWidth
        var height = (width * ratio).roundToInt()
        if (height > maxHeight) {
            height = maxHeight
            width = (height / ratio).roundToInt()
        }
        if (height < minHeight) {
            height = minHeight
            width = (height / ratio).roundToInt().coerceAtMost(maxWidth)
        }
        return width to height
    }

    /**
     * 从本地存储读取数据。
     *
     * @param file 文件
     * @param targetPx 目标px 参数
     */
    fun load(file: File, targetPx: Int): Bitmap? {
        if (!file.isFile) return null
        val key = "${file.absolutePath}|$targetPx|${file.lastModified()}"
        cache.get(key)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath, options) }.getOrNull()
            ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * 返回采样数量。
     *
     * @param width width 参数
     * @param height height 参数
     * @param target 目标
     */
    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w / 2 >= target && h / 2 >= target) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }
}

/** 全屏看原图：黑底、等比完整显示，点任意位置关闭；不打断聊天页状态。 */
object ImagePreviewDialog {
    /**
     * 显示。
     *
     * @param context 上下文
     * @param file 文件
     */
    fun show(context: Context, file: File) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            ChatImages.load(file, 1440)?.let { setImageBitmap(it) }
        }
        dialog.setContentView(
            image,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        dialog.window?.let { window: Window ->
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            window.setGravity(Gravity.CENTER)
        }
        image.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }
}
