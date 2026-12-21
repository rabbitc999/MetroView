package com.rabbitc.subway;

import android.app.Application;

import androidx.appcompat.app.AppCompatDelegate;

import com.rabbitc.subway.utils.FutureMode;
import com.rabbitc.subway.utils.StatusBarBackdrop;

/**
 * 应用入口：进程启动时初始化全局设置，保证任何页面（含系统恢复的二级页）
 * 读取「未来模式」时都能拿到用户已保存的值；
 * 同时挂上状态栏底色回调，让状态栏与浅蓝标题栏连成一片（Android 15 强制 edge-to-edge 后的解法）。
 */
public class MetroApp extends Application {
    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     */
    @Override
    public void onCreate() {
        super.onCreate();
        // 只保留白天配色：不跟随系统深色模式，也不再提供切换入口。
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO);
        FutureMode.init(this);
        registerActivityLifecycleCallbacks(new StatusBarBackdrop());
    }
}
