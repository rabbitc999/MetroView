package com.rabbitc.subway.utils;

import android.content.Context;

/**
 * 防沉迷模式（全局开关，默认开启）。
 *
 * <p>开启时，随机路线 / 最长路线的总时长上限为 <b>4 小时</b>；
 * 关闭后不再限制（只保留「不短于最短路径 1.2 倍」的下限）。
 * 状态保存在 {@code SharedPreferences("app_settings")} 的 {@code anti_addiction} 键。</p>
 */
public final class AntiAddictionMode {

    private static final String PREFS = "app_settings";
    private static final String KEY_ENABLED = "anti_addiction";

    private static volatile Boolean cached;
    private static Context appContext;

    /**
     * 创建 AntiAddictionMode 实例，初始化内部状态。
     */
    private AntiAddictionMode() {
    }

    /**
     * 初始化组件内部状态。
     *
     * @param context 上下文
     */
    public static void init(Context context) {
        if (context != null) appContext = context.getApplicationContext();
    }

    /** 是否开启防沉迷（默认开启；无 Context 时按开启处理）。 */
    public static boolean isEnabled() {
        Boolean value = cached;
        if (value != null) return value;
        Context context = appContext;
        if (context == null) return true;
        value = ConfigStore.getBoolean(context, KEY_ENABLED, true);
        cached = value;
        return value;
    }

    /** 随机 / 最长路线的时长上限（小时）；关掉防沉迷时给一个很大的值。 */
    public static double maxHours() {
        return isEnabled() ? 4.0 : 24.0 * 365;
    }

    /**
     * 设置开关状态并即时生效。
     *
     * @param context 上下文
     * @param enabled 是否启用
     */
    public static void setEnabled(Context context, boolean enabled) {
        init(context);
        cached = enabled;
        Context target = appContext != null ? appContext : context;
        ConfigStore.putBoolean(target, KEY_ENABLED, enabled);
    }
}
