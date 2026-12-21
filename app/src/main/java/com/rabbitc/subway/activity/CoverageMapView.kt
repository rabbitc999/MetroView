package com.rabbitc.subway.activity

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.core.content.ContextCompat
import com.rabbitc.subway.R
import kotlin.math.cos
import kotlin.math.min

/** Geographic preview of measured track and station check-ins. */
class CoverageMapView(
    context: Context,
    private val coverage: MetroV2ViewModel.Coverage,
    private val checked: Set<String>,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val density = resources.displayMetrics.density

    // 设计稿 17 的图例色全部收敛到 colors.xml，底色与 bg_map_area 保持一致
    private val surface = ContextCompat.getColor(context, R.color.qq_field)
    private val colorUnmeasured = ContextCompat.getColor(context, R.color.qq_muted)
    private val colorMeasured = ContextCompat.getColor(context, R.color.qq_coverage_measured)
    private val colorRepeated = ContextCompat.getColor(context, R.color.qq_coverage_repeated)
    private val colorCheckIn = ContextCompat.getColor(context, R.color.qq_coverage_checkin)

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        /**
         * 手势缩放回调。
         *
         * @param detector detector 参数
         */
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val updated = (zoom * detector.scaleFactor).coerceIn(1f, 12f)
            val factor = updated / zoom
            panX = detector.focusX - (detector.focusX - panX) * factor
            panY = detector.focusY - (detector.focusY - panY) * factor
            zoom = updated
            if (zoom == 1f) { panX = 0f; panY = 0f }
            invalidate()
            return true
        }
    })

    /**
     * 触摸事件回调：处理拖拽与点击。
     *
     * @param event event 参数
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1
            && !scaleDetector.isInProgress && zoom > 1f) {
            panX += event.x - lastX
            panY += event.y - lastY
            invalidate()
        }
        lastX = event.x
        lastY = event.y
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    /**
     * 执行点击行为。
     */
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    init {
        contentDescription = "实测区间与打卡站点示意图"
    }

    /**
     * 自定义绘制回调。
     *
     * @param canvas 是否canvas
     */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(surface)
        val points = coverage.points
        if (points.isEmpty()) return
        val minLon = points.values.minOf { it.first }
        val minLat = points.values.minOf { it.second }
        val maxLat = points.values.maxOf { it.second }
        val correction = cos(Math.toRadians((minLat + maxLat) / 2))
        val dx = ((points.values.maxOf { it.first } - minLon) * correction).coerceAtLeast(1e-6)
        val dy = (maxLat - minLat).coerceAtLeast(1e-6)
        val padding = 12 * density
        val scale = min((width - padding * 2) / dx, (height - padding * 2) / dy)
        if (scale <= 0) return
        val left = (width - dx * scale) / 2
        val top = (height - dy * scale) / 2
        val pixels = points.mapValues { (_, point) ->
            ((left + (point.first - minLon) * correction * scale) * zoom + panX).toFloat() to
                ((top + (maxLat - point.second) * scale) * zoom + panY).toFloat()
        }
        for (edge in coverage.edges.sortedBy { it.samples }) {
            val a = pixels[edge.start] ?: continue
            val b = pixels[edge.end] ?: continue
            paint.color = when (edge.samples) {
                0 -> colorUnmeasured
                1 -> colorMeasured
                else -> colorRepeated
            }
            paint.alpha = if (edge.samples == 0) 90 else 255
            paint.strokeWidth = (if (edge.samples == 0) 1.2f else 3.5f) * density
            canvas.drawLine(a.first, a.second, b.first, b.second, paint)
        }
        paint.color = colorCheckIn
        paint.alpha = 255
        for (name in checked) {
            val point = pixels[name] ?: continue
            canvas.drawCircle(point.first, point.second, 3.5f * density, paint)
        }
    }
}
