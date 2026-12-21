// com.rabbitc.subway.widget.DragTipView.java
package com.rabbitc.subway.widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

/**
 * 可拖动的悬浮 Tip 球。
 *
 * <p>平时只是页面角落的一颗小圆球；按住可以拖动（始终被限制在父容器范围内），
 * 原地点击（手指位移未超过触摸 slop）时回调 {@link OnTipClickListener}，
 * 由宿主决定展示什么内容（如 Toast 提示起终点）。
 */
public class DragTipView extends FrameLayout {

    /** 点击（非拖动）回调。 */
    public interface OnTipClickListener {
        /** 用户原地点击了悬浮球。 */
        void onTipClick();
    }

    private OnTipClickListener listener;
    private boolean dragging;
    private float downRawX;
    private float downRawY;
    private float startX;
    private float startY;
    private final int touchSlop;

    /**
     * 创建 DragTipView 实例，初始化内部状态。
     *
     * @param context 上下文
     */
    public DragTipView(Context context) {
        this(context, null);
    }

    /**
     * 创建 DragTipView 实例，初始化内部状态。
     *
     * @param context 上下文
     */
    public DragTipView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    /**
     * 创建 DragTipView 实例，初始化内部状态。
     *
     * @param context 上下文
     * @param defStyleAttr defstyleattr 参数
     */
    public DragTipView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    /** 注册原地点击回调。 */
    public void setOnTipClickListener(OnTipClickListener listener) {
        this.listener = listener;
    }

    /**
     * 响应attached转为window。
     */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // 悬浮球不参与滚动/按键焦点链，避免抢走列表的触摸事件
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    /**
     * 响应触摸event。
     *
     * @param event event 参数
     * @return 是否满足条件
     */
    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startX = getX();
                startY = getY();
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                }
                if (dragging) {
                    setX(clamp(startX + dx, 0, parentWidth() - getWidth()));
                    setY(clamp(startY + dy, 0, parentHeight() - getHeight()));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!dragging && listener != null) {
                    listener.onTipClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /**
     * parentwidth。
     *
     * @return 计算得到的浮点数值
     */
    private float parentWidth() {
        ViewGroup parent = (ViewGroup) getParent();
        return parent != null ? parent.getWidth() : getWidth();
    }

    /**
     * parentheight。
     *
     * @return 计算得到的浮点数值
     */
    private float parentHeight() {
        ViewGroup parent = (ViewGroup) getParent();
        return parent != null ? parent.getHeight() : getHeight();
    }

    /**
     * clamp。
     *
     * @param value 值
     * @param min min 参数
     * @param max max 参数
     * @return 计算得到的浮点数值
     */
    private static float clamp(float value, float min, float max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
    }
}
