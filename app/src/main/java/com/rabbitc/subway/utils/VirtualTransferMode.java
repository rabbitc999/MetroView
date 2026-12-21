package com.rabbitc.subway.utils;

import android.content.Context;

/**
 * 虚拟换乘开关（全局，默认开启）。
 *
 * <p>关闭后路径规划不再使用 {@code virtual_transfers}（异名站之间的站外步行换乘），
 * 例如 梅塘 ↔ 深理工、复兴门 ↔ 太平桥。状态保存在
 * {@code SharedPreferences("app_settings")}，键名 {@code virtual_transfer}。</p>
 *
 * <p>与 {@link FutureMode} 一样做静态缓存；没有注入 Context 时（纯算法/单元测试）
 * 按默认「开启」返回。</p>
 */
public final class VirtualTransferMode {

    private static final String PREFS = "app_settings";
    private static final String KEY_ENABLED = "virtual_transfer";

    private static volatile Boolean cached;
    private static Context appContext;

    /**
     * 创建 VirtualTransferMode 实例，初始化内部状态。
     */
    private VirtualTransferMode() {
    }

    /** 注入 Context，保证首次读取能拿到已保存的值。 */
    public static void init(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
    }

    /** 是否允许虚拟换乘；未注入 Context 时默认开启。 */
    public static boolean isEnabled() {
        Boolean value = cached;
        if (value != null) return value;
        Context context = appContext;
        if (context == null) return true;
        value = ConfigStore.getBoolean(context, KEY_ENABLED, true);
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

    /** 仅供单元测试：直接改内存缓存，{@code null} 表示清空缓存。 */
    public static void setCachedForTest(Boolean value) {
        cached = value;
    }
}
