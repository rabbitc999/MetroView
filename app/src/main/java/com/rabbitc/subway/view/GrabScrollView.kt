package com.rabbitc.subway.view

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ScrollView
import kotlin.math.abs

/**
 * 会从输入框手里把「竖向拖动」抢回来的 ScrollView。
 *
 * 默认的 ScrollView 遇到铺满屏幕的多行 EditText 时，竖向拖动会被输入框吃掉（它想选文字），
 * 页面就滚不动，用户只能找空白缝去拖。这里在 [onInterceptTouchEvent] 里判断：
 * 竖向位移超过阈值就先接管，输入框收到 ACTION_CANCEL，后面交给自己滚。
 *
 * 只抢「明显更竖」的拖动，横向拖动照旧留给输入框（选词、移动光标还能用）。
 */
class GrabScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ScrollView(context, attrs) {

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f

    /**
     * 响应intercept触摸event。
     *
     * @param ev ev 参数
     */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
            }

            MotionEvent.ACTION_MOVE -> {
                val dy = abs(ev.y - downY)
                val dx = abs(ev.x - downX)
                if (dy > slop * 1.5f && dy > dx * 1.5f) return true
            }
        }
        return super.onInterceptTouchEvent(ev)
    }
}
