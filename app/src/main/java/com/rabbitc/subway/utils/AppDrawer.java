package com.rabbitc.subway.utils;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.drawerlayout.widget.DrawerLayout;

import com.rabbitc.subway.R;
import com.rabbitc.subway.activity.AboutActivity;
import com.rabbitc.subway.activity.CheckInActivity;
import com.rabbitc.subway.activity.CityInfoActivity;
import com.rabbitc.subway.activity.CoverageActivity;
import com.rabbitc.subway.activity.EditProfileActivity;
import com.rabbitc.subway.activity.FavoriteRoutesActivity;
import com.rabbitc.subway.activity.JdListActivity;
import com.rabbitc.subway.activity.MapManageActivity;
import com.rabbitc.subway.activity.MapViewActivity;
import com.rabbitc.subway.activity.MetroV2Activity;
import com.rabbitc.subway.activity.SettingActivity;
import com.rabbitc.subway.activity.StationDetectorActivity;
import com.rabbitc.subway.activity.StationInfoActivity;
import com.rabbitc.subway.activity.SyncActivity;
import com.rabbitc.subway.activity.TripHistoryActivity;

import java.util.Collections;

/**
 * 左侧抽屉的通用绑定：布局上 <include layout="@layout/include_drawer_panel"/>
 * 放进各页的 DrawerLayout（id 固定 mainDrawer），代码里一行 {@link #bind}
 * 即可接上全部入口。查询页 MainActivity 因「查看地图 / 城市详情」要带
 * 起终点与回传结果，仍走自己的专用绑定，不用本类。
 */
public final class AppDrawer {

    /**
     * 创建 AppDrawer 实例，初始化内部状态。
     */
    private AppDrawer() {
    }

    /**
     * 绑定抽屉宽度、入口点击、返回键与手势排除区。页面 setContentView 之后调用。
     * 查询页等需要特殊跳转参数的页面自行绑定同名控件即可，本方法对
     * 找不到的控件全部静默跳过。
     */
    public static void bind(final ComponentActivity activity) {
        final DrawerLayout drawer = activity.findViewById(R.id.mainDrawer);
        if (drawer == null) return;

        // 设计稿：抽屉宽度 = 屏宽 82%
        View drawerRoot = activity.findViewById(R.id.drawerRoot);
        if (drawerRoot != null) {
            ViewGroup.LayoutParams lp0 = drawerRoot.getLayoutParams();
            if (lp0 instanceof DrawerLayout.LayoutParams) {
                DrawerLayout.LayoutParams lp = (DrawerLayout.LayoutParams) lp0;
                lp.width = (int) (activity.getResources().getDisplayMetrics().widthPixels * 0.82f);
                drawerRoot.setLayoutParams(lp);
            }
        }

        // 标题栏头像入口（首页之外的页面）：点击从左侧打开抽屉。
        View titleAvatar = activity.findViewById(R.id.imgTitleAvatar);
        if (titleAvatar != null) {
            titleAvatar.setOnClickListener(v -> drawer.openDrawer(android.view.Gravity.START));
        }

        // 精简版隐藏地图编辑/实测相关入口，完整版保持可见（与查询页一致）。
        boolean showEditor = activity.getResources().getBoolean(R.bool.show_editor_entries);
        setVisibility(activity, R.id.coveragePreviewBtn, showEditor);
        setVisibility(activity, R.id.editMetroV2Btn, showEditor);

        // 城市详情 / 查看地图 / 站点信息：顶层三页互相跳转，普通 start 即可
        // （顶层页之间由 BottomNavHelper/CLEAR_TOP 语义自然收敛，无需回传结果）。
        bindRow(activity, R.id.toCityInfoBtn, CityInfoActivity.class);
        bindRow(activity, R.id.showMapBtn, MapViewActivity.class);
        bindRow(activity, R.id.toStationInfoBtn, StationInfoActivity.class);
        bindRow(activity, R.id.mapFileBtn, MapManageActivity.class);
        bindRow(activity, R.id.syncBtn, SyncActivity.class);
        bindRow(activity, R.id.checkInBtn, CheckInActivity.class);
        bindRow(activity, R.id.tripHistoryBtn, TripHistoryActivity.class);
        bindRow(activity, R.id.jdAssistantBtn, JdListActivity.class);
        bindRow(activity, R.id.favoriteBtn, FavoriteRoutesActivity.class);
        bindRow(activity, R.id.stationDetectorBtn, StationDetectorActivity.class);
        bindRow(activity, R.id.coveragePreviewBtn, CoverageActivity.class);
        bindRow(activity, R.id.editMetroV2Btn, MetroV2Activity.class);
        bindRow(activity, R.id.btnEditProfile, EditProfileActivity.class);
        bindRow(activity, R.id.drawerFootSettings, SettingActivity.class);

        // 「关于作者」是弹出的关于页，同样直接 start
        View.OnClickListener about = v -> closeDrawer(drawer,
                () -> activity.startActivity(new android.content.Intent(activity, AboutActivity.class)));
        setClick(activity, R.id.drawerFootAbout, drawer, about);

        // 返回键先收抽屉，再走默认返回
        activity.getOnBackPressedDispatcher().addCallback(activity, new OnBackPressedCallback(true) {
            /**
             * OnBackPressedDispatcher 回调：处理返回键的自定义逻辑。
             */
            @Override
            public void handleOnBackPressed() {
                if (drawer.isDrawerVisible(android.view.Gravity.START)) {
                    drawer.closeDrawer(android.view.Gravity.START);
                } else {
                    setEnabled(false);
                    activity.getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });

        excludeSystemGestureForDrawer(activity);
        refreshProfile(activity);
    }

    /** 把 SharedPreferences 里的头像与昵称刷新到标题栏和抽屉资料卡（onResume 时再刷一次）。 */
    public static void refreshProfile(Activity activity) {
        TextView name = activity.findViewById(R.id.tvProfileName);
        if (name != null) {
            name.setText(ProfileStore.getName(activity));
        }
        // 头像来自内部存储文件（不是相册临时 URI），避免重装后 URI 授权失效
        Bitmap bitmap = ProfileStore.loadAvatar(activity);
        ImageView drawerAvatar = activity.findViewById(R.id.imgDrawerAvatar);
        if (drawerAvatar != null) {
            if (bitmap != null) drawerAvatar.setImageBitmap(bitmap);
            else drawerAvatar.setImageResource(R.drawable.ic_avatar);
        }
        ImageView titleAvatar = activity.findViewById(R.id.imgTitleAvatar);
        if (titleAvatar != null) {
            if (bitmap != null) titleAvatar.setImageBitmap(bitmap);
            else titleAvatar.setImageResource(R.drawable.ic_avatar);
        }
    }

    /**
     * 设置visibility。
     *
     * @param activity 宿主 Activity
     * @param id 标识符
     * @param visible 是否可见
     */
    private static void setVisibility(Activity activity, int id, boolean visible) {
        View v = activity.findViewById(id);
        if (v != null) v.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /**
     * 绑定行。
     *
     * @param activity 宿主 Activity
     * @param id 标识符
     * @param target 目标
     */
    private static void bindRow(final Activity activity, int id, final Class<?> target) {
        setClick(activity, id, null, v ->
                activity.startActivity(new android.content.Intent(activity, target)));
    }

    private static void setClick(Activity activity, int id, @Nullable final DrawerLayout drawer,
                                 final View.OnClickListener action) {
        View v = activity.findViewById(id);
        if (v == null) return;
        v.setOnClickListener(view -> {
            if (drawer != null) {
                closeDrawer(drawer, () -> action.onClick(view));
            } else {
                action.onClick(view);
            }
        });
    }

    /**
     * 关闭抽屉。
     *
     * @param drawer 抽屉 参数
     * @param action action 参数
     */
    private static void closeDrawer(final DrawerLayout drawer, final Runnable action) {
        // 等抽屉收起动画过半再跳，避免视觉上「先跳页后收抽屉」的闪动
        drawer.closeDrawer(android.view.Gravity.START);
        drawer.postDelayed(action, 150);
    }

    /**
     * 手势导航设备上左缘滑动默认触发系统「返回」。声明左缘手势排除区
     * （系统限制每侧最多 200dp，取竖直居中一段），保证该区域左滑优先
     * 打开抽屉而非触发返回（API 29+）。与查询页实现一致。
     */
    private static void excludeSystemGestureForDrawer(final Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        final View decor = activity.getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            float density = activity.getResources().getDisplayMetrics().density;
            int edgeWidth = (int) (24 * density);
            int edgeHeight = (int) (200 * density); // 系统上限 200dp，超出会被整体忽略
            int top = Math.max(0, (decor.getHeight() - edgeHeight) / 2);
            decor.setSystemGestureExclusionRects(Collections.singletonList(new Rect(
                    0, top, edgeWidth, top + edgeHeight)));
        });
    }
}
