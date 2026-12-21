package com.rabbitc.subway.utils;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.rabbitc.subway.R;

/**
 * 让状态栏与浅蓝标题栏连成一片。
 * <p>
 * Android 15（API 35）起，targetSdk 35 的应用被强制 edge-to-edge，{@code android:statusBarColor}
 * 与 {@code Window.setStatusBarColor()} 都已失效，状态栏区域会露出页面背景（#F5F6F8），
 * 于是「系统状态栏一段灰 + 浅蓝标题栏一段」被切成两块。
 * </p>
 * <p>
 * 这里不再和系统 API 较劲，而是在每个 Activity 的内容层顶部盖一条与标题栏同色（qq_head）的
 * {@link View}，高度取状态栏 inset。所有页面根布局都用 {@code fitsSystemWindows="true"}
 * 把内容让到状态栏下方，所以这条色带只覆盖空白区域，不会挡住真实内容，也不拦截触摸。
 * </p>
 * <p>
 * 时机很关键：只能挂在 {@code onActivityResumed} 再加，因为 {@code AppCompatDelegateImpl.setContentView}
 * 内部会先 {@code removeAllViews()}，在 onCreate 期间加进去的 View 会被清掉。
 * </p>
 * <p>
 * API 35 以下 {@code statusBarColor} 仍然生效（见 themes.xml），无需重复绘制。
 * </p>
 * <p>
 * 例外：声明了 {@link WindowManager.LayoutParams#FLAG_FULLSCREEN} 的页面
 * （如全屏地图 MapFullscreenActivity）本来就不要状态栏，这里直接跳过，
 * 否则色带会盖住这类页面最顶部的内容。
 * </p>
 */
public final class StatusBarBackdrop implements Application.ActivityLifecycleCallbacks {

    private static final String TAG = "status_bar_backdrop";

    /**
     * 响应组件resumed。
     *
     * @param activity 宿主 Activity
     */
    @Override
    public void onActivityResumed(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return;
        }
        // 声明了 FLAG_FULLSCREEN 的页面（如全屏地图）本来就不要状态栏，
        // 再盖一条 qq_head 色带只会挡住内容顶部（地图的缩放按钮会被切掉半个）。
        if ((activity.getWindow().getAttributes().flags
                & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
            return;
        }
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || hasBackdrop(content)) {
            return;
        }

        View strip = new View(activity);
        strip.setTag(TAG);
        strip.setBackgroundColor(ContextCompat.getColor(activity, R.color.qq_head));
        strip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                statusBarHeight(activity),
                Gravity.TOP);
        content.addView(strip, params);

        // insets 可能还没分发，拿到真实高度后按需修正（取不到时保留资源里的默认高度）。
        View decor = activity.getWindow().getDecorView();
        decor.post(() -> {
            WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(decor);
            if (insets == null) {
                return;
            }
            // 页面根布局的 fitsSystemWindows 用的是「状态栏 ∪ 刘海」的并集高度，
            // 只取 statusBars 会在有刘海/挖孔的设备上留下一条灰边。
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            if (bars.top > 0 && bars.top != params.height) {
                params.height = bars.top;
                strip.setLayoutParams(params);
            }
        });
    }

    /**
     * 判断backdrop是否成立。
     *
     * @param content content 参数
     * @return 是否满足条件
     */
    private static boolean hasBackdrop(ViewGroup content) {
        for (int i = 0; i < content.getChildCount(); i++) {
            if (TAG.equals(content.getChildAt(i).getTag())) {
                return true;
            }
        }
        return false;
    }

    /** 兜底高度：优先读系统 status_bar_height，读不到给一个常见值。 */
    private static int statusBarHeight(Context context) {
        Resources resources = context.getResources();
        int id = resources.getIdentifier("status_bar_height", "dimen", "android");
        int height = id > 0 ? resources.getDimensionPixelSize(id) : 0;
        return height > 0 ? height : Math.round(24 * resources.getDisplayMetrics().density);
    }

    // ---------- 其余生命周期回调无需处理 ----------

    /**
     * 响应组件created。
     *
     * @param activity 宿主 Activity
     * @param savedInstanceState 保存的实例状态
     */
    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
    }

    /**
     * 响应组件started。
     *
     * @param activity 宿主 Activity
     */
    @Override
    public void onActivityStarted(Activity activity) {
    }

    /**
     * 响应组件paused。
     *
     * @param activity 宿主 Activity
     */
    @Override
    public void onActivityPaused(Activity activity) {
    }

    /**
     * 响应组件stopped。
     *
     * @param activity 宿主 Activity
     */
    @Override
    public void onActivityStopped(Activity activity) {
    }

    /**
     * 响应组件保存instance状态。
     *
     * @param activity 宿主 Activity
     * @param outState 待保存状态
     */
    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    /**
     * 响应组件destroyed。
     *
     * @param activity 宿主 Activity
     */
    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
