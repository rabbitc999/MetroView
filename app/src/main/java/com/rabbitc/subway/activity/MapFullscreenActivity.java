package com.rabbitc.subway.activity;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.rabbitc.subway.R;
import com.rabbitc.subway.algorithm.MetroGraph;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.view.SubwayMapView;

import java.util.ArrayList;

/**
 * 全屏地图页：整屏只放一张地铁线路图，横屏竖屏都能全屏。
 *
 * <p><b>为什么单独开一个 Activity，而不是把地图页的 WebView 搬大？</b>
 * 地图页里的地图是 300dp 高的卡片，把同一个 View 搬进全屏容器要同时处理
 * viewport 变化、系统栏 insets、横竖屏重建三件事，任何一环没对齐就会出现
 * 半屏白边或者投影按旧尺寸计算。独立页面天生就是全屏、天生就能转屏，
 * 返回键也天然等于「退出全屏」。</p>
 *
 * <p>地图数据来自同一个 {@link DataCache}，起终点与已选路径由 Intent 带过来，
 * 所以进全屏后看到的是同一条路线，只是更大。</p>
 */
public class MapFullscreenActivity extends BaseActivity {

    private SubwayMapView mapView;

    /**
     * 用一个窗口标志声明「本页不要状态栏」。
     *
     * <p>作用有两个：一是配合 {@link #hideSystemBars()} 真正收掉状态栏；二是给
     * {@code StatusBarBackdrop} 一个明确信号——那个工具类会给每个页面顶部补一条
     * qq_head 色带（API 35 起 statusBarColor 失效的替代方案），全屏地图不需要，
     * 补上去会把地图顶部的 ＋/－ 按钮盖掉半截。</p>
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        super.onCreate(savedInstanceState);
    }

    /**
     * 响应数据就绪。
     *
     * @param savedInstanceState 保存的实例状态
     */
    @Override
    protected void onDataReady(Bundle savedInstanceState) {
        try {
            setContentView(R.layout.activity_map_fullscreen);
            // 早一点收起系统栏：地图是按 WebView 的实际宽高算投影的，
            // 尺寸稳定得越早，首帧定位就越准。
            hideSystemBars();

            mapView = findViewById(R.id.fullscreenMapView);
            // 左上角红叉：页内唯一的退出入口（返回键/手势同样有效）
            findViewById(R.id.btnExitFullscreen).setOnClickListener(v -> finish());

            loadMap();
            restoreRouteFromIntent();
        } catch (Exception e) {
            Log.e("MapFullscreen", "全屏地图启动失败", e);
            finish();
        }
    }

    /**
     * 生命周期回调：界面回到前台时恢复状态或刷新数据。
     */
    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
    }

    /** 从其它页面回来 / 转屏后系统栏会重新出现，重新压一次。 */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    /**
     * 注入线网数据。
     *
     * <p>{@link SubwayMapView#setData()} 会自己去 DataCache 取 JSON；这里额外把
     * 建好的 {@link MetroGraph} 递过去，起终点路线才能在进全屏后重新规划出来。</p>
     */
    private void loadMap() {
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        String keyCity = cache.getKeyCity();
        if (metroData == null) {
            mapView.showError("地图数据未就绪");
            return;
        }
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(metroData, keyCity);
        mapView.setMetroGraph(graph);
        mapView.setData();
    }

    /**
     * 按 Intent 里的起终点 / 路径重画路线。
     *
     * <p>WebView 还没加载完时 {@link SubwayMapView} 会先把请求暂存，
     * 等页面就绪的回调里再画，所以这里不需要关心时序。</p>
     */
    private void restoreRouteFromIntent() {
        Intent intent = getIntent();
        if (intent == null) return;

        ArrayList<String> pathStations = intent.getStringArrayListExtra("path_stations");
        if (pathStations != null && pathStations.size() >= 2) {
            mapView.drawPathWithStations(new ArrayList<>(pathStations));
            return;
        }
        String start = intent.getStringExtra("start_station");
        String end = intent.getStringExtra("end_station");
        if (start != null && end != null) {
            mapView.drawPath(start, end);
        }
    }

    /** 隐藏状态栏与导航栏；从边缘上滑可临时唤出，不会把地图挤小。 */
    private void hideSystemBars() {
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.systemBars());
    }
}
