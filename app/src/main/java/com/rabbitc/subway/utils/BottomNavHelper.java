package com.rabbitc.subway.utils;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.rabbitc.subway.R;
import com.rabbitc.subway.activity.CityInfoActivity;
import com.rabbitc.subway.activity.MainActivity;
import com.rabbitc.subway.activity.MapViewActivity;

/** 查询 / 地图 / 城市详情三个顶层页面的通用底部导航。 */
public final class BottomNavHelper {
    /**
     * 创建 BottomNavHelper 实例，初始化内部状态。
     */
    private BottomNavHelper() {
    }

    /**
     * attach。
     *
     * @param activity 宿主 Activity
     * @param selectedItemId 选中条目id 参数
     */
    public static void attach(AppCompatActivity activity, int selectedItemId) {
        BottomNavigationView nav = activity.findViewById(R.id.bottomNav);
        if (nav == null) {
            return;
        }
        // 三个 tab 是三个 Activity，点一下整页就换掉了。底栏如果还播按下涟漪和选中态动画，
        // 就会在换页的一瞬间看到按钮「跳一下」。这里把涟漪直接设为透明，并在选中后把
        // item 上可能跑着的视图动画全部取消/跳到终态。
        nav.setItemRippleColor(ColorStateList.valueOf(Color.TRANSPARENT));
        nav.setSelectedItemId(selectedItemId);
        settleItemAnimations(nav);
        nav.setOnItemSelectedListener(item -> onItemSelected(activity, selectedItemId, item));
    }

    /** 把底栏 item 上残留的视图动画立刻收尾，避免换页后还在缩放/位移。 */
    private static void settleItemAnimations(BottomNavigationView nav) {
        nav.post(() -> {
            for (int i = 0; i < nav.getChildCount(); i++) {
                View item = nav.getChildAt(i);
                item.animate().cancel();
                item.jumpDrawablesToCurrentState();
                if (!(item instanceof ViewGroup)) {
                    continue;
                }
                ViewGroup group = (ViewGroup) item;
                for (int j = 0; j < group.getChildCount(); j++) {
                    View child = group.getChildAt(j);
                    child.animate().cancel();
                    child.jumpDrawablesToCurrentState();
                }
            }
        });
    }

    /**
     * 列表项选中回调。
     *
     * @param activity 宿主 Activity
     * @param selectedItemId 选中条目id 参数
     * @param item 列表项
     * @return 是否满足条件
     */
    private static boolean onItemSelected(AppCompatActivity activity, int selectedItemId, MenuItem item) {
        int id = item.getItemId();
        if (id == selectedItemId) {
            return true;
        }

        Class<?> target;
        if (id == R.id.nav_map) {
            target = MapViewActivity.class;
        } else if (id == R.id.nav_city) {
            target = CityInfoActivity.class;
        } else {
            target = MainActivity.class;
        }

        if (target == activity.getClass()) {
            return true;
        }

        Intent intent = new Intent(activity, target);
        if (target == CityInfoActivity.class) {
            // 底栏进来的城市详情是顶层页：标题栏不要返回箭头，返回键也不该退出到别的 tab 底下
            intent.putExtra(CityInfoActivity.EXTRA_AS_TAB, true);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // 三个顶层页之间是「平级切换」，不该有转场动画：直接瞬切。
        // FLAG_ACTIVITY_NO_ANIMATION 管新页面进入，overridePendingTransition 管旧页面退出。
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        activity.startActivity(intent);
        disableTransition(activity);
        activity.finish();
        return true;
    }

    /**
     * 关掉当前页的进出场动画。
     * <p>
     * Android 14（API 34）起 {@code overridePendingTransition} 已废弃，改用
     * {@code overrideActivityTransition}；两个都置 0 才能做到底栏切换完全不闪。
     * </p>
     */
    private static void disableTransition(AppCompatActivity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(AppCompatActivity.OVERRIDE_TRANSITION_OPEN, 0, 0);
            activity.overrideActivityTransition(AppCompatActivity.OVERRIDE_TRANSITION_CLOSE, 0, 0);
        } else {
            activity.overridePendingTransition(0, 0);
        }
    }
}
