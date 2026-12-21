package com.rabbitc.subway.utils;

import android.content.Context;

/**
 * 未来模式（全局开关）。
 *
 * <p>开启后，路径规划会把数据中 {@code is_future = true} 的线路方向与远期站点当作可用，
 * 从而解锁尚未开通的线路（例如广州地铁 24 号线）。开关与高德 API Key 同在设置页，
 * 状态保存在 {@code SharedPreferences("app_settings")}。</p>
 *
 * <p>读取会被静态缓存，避免在绘图、列表过滤等高频路径里反复访问磁盘；
 * {@link #setEnabled(Context, boolean)} 会同步刷新缓存。</p>
 */
public final class FutureMode {

    private static final String PREFS = "app_settings";
    private static final String KEY_ENABLED = "future_mode";

    private static volatile Boolean cached;
    private static Context appContext;

    /**
     * 创建 FutureMode 实例，初始化内部状态。
     */
    private FutureMode() {
    }

    /** 在 Activity 启动时注入 Context，保证首次 {@link #isEnabled()} 能读到已保存的值。 */
    public static void init(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
    }

    /**
     * 是否开启未来模式。
     *
     * <p>未注入 Context 时返回 {@code false} 且不写缓存，避免纯算法/单元测试环境被误判。</p>
     */
    public static boolean isEnabled() {
        Boolean value = cached;
        if (value != null) {
            return value;
        }
        Context context = appContext;
        if (context == null) {
            return false;
        }
        value = ConfigStore.getBoolean(context, KEY_ENABLED, false);
        cached = value;
        return value;
    }

    /** 写入并立即生效；调用方负责提示用户重新规划。 */
    public static void setEnabled(Context context, boolean enabled) {
        init(context);
        cached = enabled;
        Context target = appContext != null ? appContext : context;
        ConfigStore.putBoolean(target, KEY_ENABLED, enabled);
    }
}
