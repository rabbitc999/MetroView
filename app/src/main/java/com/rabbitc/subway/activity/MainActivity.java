package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.Manifest;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.FuzzyStationAdapter;
import com.rabbitc.subway.adapter.RouteSegmentAdapter;
import com.rabbitc.subway.algorithm.MetroGraph;
import com.rabbitc.subway.algorithm.TimeCalculator;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DataLoader;
import com.rabbitc.subway.data.FavoriteRoute;
import com.rabbitc.subway.data.MapFileInfo;
import com.rabbitc.subway.data.PathResult;
import com.rabbitc.subway.data.RouteSegment;
import com.rabbitc.subway.data.SearchWeight;
import com.rabbitc.subway.data.TripHistory;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.utils.CoordinateUtils;
import com.rabbitc.subway.utils.FavoriteRouteManager;
import com.rabbitc.subway.utils.FutureMode;
import com.rabbitc.subway.utils.VirtualTransferMode;
import com.rabbitc.subway.utils.RouteSession;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.GraphicsViewUtils;
import com.rabbitc.subway.utils.LocationHelper;
import com.rabbitc.subway.update.UpdateChecker;
import com.rabbitc.subway.utils.BottomNavHelper;
import com.rabbitc.subway.utils.ProfileStore;
import com.rabbitc.subway.utils.StationUtils;
import com.rabbitc.subway.utils.TextMatchUtils;
import com.rabbitc.subway.utils.TripHistoryManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 主界面：地铁线路查询、路径规划、收藏路线、地图切换等。
 * <p>
 * 新增功能：附近站点每 10 秒自动刷新一次（仅在视图可见时执行）。
 */
public class MainActivity extends AppCompatActivity {

    // ---------- 常量 ----------
    private static final int REQUEST_CODE_OPEN_FILE = 1;
    private static final int REQUEST_CODE_MAP = 5;
    private static final int REQUEST_CODE_COMMUTE = 7;
    private static final int REQUEST_CODE_SETTINGS = 8;
    private static final int REQUEST_CODE_CITY_INFO = 9;
    private static final int REQUEST_CODE_LINE_INFO = 10;
    private static final int REQUEST_CODE_TRIP_HISTORY = 11;
    private static final int REQUEST_LOCATION_PERMISSION = 1001;

    // ---------- 视图 ----------
    private AutoCompleteTextView startInput, endInput;
    private Button swapBtn, randomBtn;
    private View showMapBtn;
    private View mapFileBtn;
    private Button timeMinButton, transferMinButton, crowdMinButton;
    private Button shortestDistanceButton, cheapRouteButton, customWeightButton;
    private View jdAssistantBtn;
    private TextView summaryText;
    private LinearLayout favoriteContainer;
    private Button btnSaveFavorite, btnShowPath;
    private View checkInBtn, tripHistoryBtn, favoriteBtn;
    private View nearbyStationView;
    private LinearLayout nearbyStationContainer;
    private View summaryTable, resultView;
    private DrawerLayout mainDrawer;
    private LinearLayout routeSegmentContainer;
    private Button moreStrategyBtn;
    private GridLayout strategyGridLayout;
    private TextView tvTitle;
    private TextView tvProfileName;
    private ImageView imgTitleAvatar;
    private ImageView imgDrawerAvatar;
    private MetroTools metroTools;

    // ---------- 数据 ----------
    private MetroGraph metroGraph;
    private String graphJson;
    /** 当前图是否在「未来模式」下构建，用于开关切换后自动重建。 */
    private Boolean graphFutureMode;
    private Boolean graphVirtualTransfer;
    private List<String> allStations;
    private List<String> searchPath = new ArrayList<>();
    private FavoriteRouteManager favoriteManager;
    private TripHistoryManager tripHistoryManager;
    private QueryResultData lastResult;
    private String lastQueryMode = "综合推荐";

    // ---------- 线程与异步 ----------
    private final ExecutorService singleQueryExecutor = Executors.newSingleThreadExecutor();
    private ExecutorService batchQueryExecutor;
    private Future<?> currentSingleTask;
    private Future<?> currentBatchTask;
    private final AtomicLong singleQueryId = new AtomicLong(0);
    private final AtomicLong batchQueryId = new AtomicLong(0);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // ---------- 附近站点定时刷新 ----------
    private Handler mHandler = new Handler(Looper.getMainLooper());          // 主线程 Handler
    private Runnable mRefreshNearbyRunnable;                                 // 定时刷新任务
    private boolean isFetchingLocation = false;                              // 防止重复定位请求

    // ---------- 生命周期 ----------

    /**
     * 应用启动入口，初始化主界面。
     * <p>
     * 执行以下初始化流程：
     * <ol>
     *   <li>初始化所有视图控件（起终点输入框、查询按钮、结果展示区域等）</li>
     *   <li>检查 {@link DataCache} 缓存有效性，无效则通过 {@link DataLoader} 加载数据</li>
     *   <li>构建 {@link MetroGraph} 地铁图数据结构</li>
     *   <li>初始化收藏路线管理器 {@link FavoriteRouteManager}</li>
     *   <li>加载用户偏好 {@link SearchWeight} 权重配置</li>
     *   <li>启动附近站点定时刷新任务（每 10 秒执行一次）</li>
     * </ol>
     *
     * @param savedInstanceState 保存的实例状态
     */
    @SuppressLint("SetTextI18n")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 未来模式开关需要在建图前初始化，保证首次读取到用户保存的设置
        FutureMode.init(this);
        super.onCreate(savedInstanceState);
        metroTools = new MetroTools(this);
        setContentView(R.layout.activity_main);
        // 不上架商店就没有更新通道：启动时静默查一次 GitHub 发行版（一天最多一次，可在设置里关）
        UpdateChecker.checkOnLaunch(this);
        excludeSystemGestureForDrawer();

        initViews();
        setupListeners();
        BottomNavHelper.attach(this, R.id.nav_query);

        DataCache cache = DataCache.getInstance();
        if (!cache.isCacheValid()) {
            boolean loaded = DataLoader.loadData(this);
            if (!loaded) {
                Toast.makeText(this, "地铁数据加载失败", Toast.LENGTH_LONG).show();
                enableUI(false);
                return;
            }
        }

        favoriteManager = new FavoriteRouteManager(this);
        tripHistoryManager = new TripHistoryManager(this);
        buildMetroGraph();
        enableUI(true);

        summaryTable.setVisibility(View.GONE);
        resultView.setVisibility(View.GONE);
        btnShowPath.setVisibility(View.GONE);
        lastResult = null;

        // 底栏互跳会以 CLEAR_TOP 重建本页、intent 不带 extras：
        // 从会话恢复最近一次查询（输入框 + 结果区），保证「查询 → 地图 → 查询」状态不丢
        RouteSession session = RouteSession.get();
        String sessionStart = session.getStartStation();
        String sessionEnd = session.getEndStation();
        boolean inputEmpty = startInput.getText().toString().trim().isEmpty()
                && endInput.getText().toString().trim().isEmpty();
        if (inputEmpty && !TextUtils.isEmpty(sessionStart) && !TextUtils.isEmpty(sessionEnd)) {
            startInput.setText(sessionStart);
            endInput.setText(sessionEnd);
            QueryResultData cached = session.getLastResult();
            if (cached != null && sessionStart.equals(cached.start) && sessionEnd.equals(cached.end)) {
                // 起终点没变：直接复用上次结果（不重跑查询、不重复记行程历史）
                lastResult = cached;
                renderResult(cached);
            } else {
                // 地图上新选的起终点：按当前策略立即查询一次，让结果与输入一致
                performSingleQuery(getEffectiveWeight());
            }
        }

        // 刷新附近站点（首次加载）
        loadNearbyStations();

        // 获取位置权限
        if (!LocationHelper.hasLocationPermission(this)) {
            ActivityCompat.requestPermissions(this,
                    new String[]{
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION},
                    REQUEST_LOCATION_PERMISSION);
        }

        // ========== 启动附近站点定时刷新（每 10 秒） ==========
        mRefreshNearbyRunnable = new Runnable() {
            /**
             * 执行任务主体。
             */
            @Override
            public void run() {
                // 只有当附近站点视图可见时才执行刷新，避免不必要的定位
                if (nearbyStationView != null && nearbyStationView.getVisibility() == View.VISIBLE) {
                    loadNearbyStations();
                }
                // 继续下一轮定时
                mHandler.postDelayed(this, 10000);
            }
        };
        mHandler.postDelayed(mRefreshNearbyRunnable, 10000);
        // ===================================================

        // 从历史行程页直接带 extra 拉起时（底部导航 tab 场景），启动后立刻回填
        Intent launchIntent = getIntent();
        if (launchIntent != null && (launchIntent.hasExtra(TripHistoryActivity.EXTRA_RETURN_TRIP)
                || launchIntent.hasExtra(TripHistoryActivity.EXTRA_RETURN_START))) {
            getWindow().getDecorView().post(() -> applyTripHistorySelection(getIntent()));
        }
    }

    /**
     * 切换菜单展开/收起。
     */
    private void toggleMenu() {
        if (mainDrawer.isDrawerVisible(Gravity.START)) {
            mainDrawer.closeDrawer(Gravity.START);
        } else {
            hideKeyboard();
            mainDrawer.openDrawer(Gravity.START);
        }
    }

    /**
     * 设置抽屉action。
     *
     * @param button button 参数
     * @param action action 参数
     */
    private void setDrawerAction(View button, View.OnClickListener action) {
        button.setOnClickListener(view -> {
            mainDrawer.closeDrawer(Gravity.START);
            action.onClick(view);
        });
    }

    /**
     * 手势导航设备上左缘滑动默认触发系统"返回"。
     * 声明左缘手势排除区（系统限制每侧最多 200dp，取竖直居中一段），
     * 保证该区域左滑优先打开菜单而非触发返回（API 29+）。
     */
    private void excludeSystemGestureForDrawer() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        final View decor = getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            float density = getResources().getDisplayMetrics().density;
            int edgeWidth = (int) (24 * density);
            int edgeHeight = (int) (200 * density); // 系统上限 200dp，超出会被整体忽略
            int top = Math.max(0, (decor.getHeight() - edgeHeight) / 2);
            decor.setSystemGestureExclusionRects(Collections.singletonList(new Rect(
                    0, top, edgeWidth, top + edgeHeight)));
        });
    }

    /** 把 SharedPreferences 里的头像与昵称刷新到标题栏和抽屉资料卡。 */
    private void bindProfileViews() {
        if (tvProfileName != null) {
            tvProfileName.setText(ProfileStore.getName(this));
        }
        // 头像来自内部存储文件（不是相册临时 URI），避免重装后 URI 授权失效导致 onResume 崩溃
        Bitmap avatarBitmap = ProfileStore.loadAvatar(this);
        if (imgTitleAvatar != null) {
            if (avatarBitmap != null) imgTitleAvatar.setImageBitmap(avatarBitmap);
            else imgTitleAvatar.setImageResource(R.drawable.ic_avatar);
        }
        if (imgDrawerAvatar != null) {
            if (avatarBitmap != null) imgDrawerAvatar.setImageBitmap(avatarBitmap);
            else imgDrawerAvatar.setImageResource(R.drawable.ic_avatar);
        }
    }

    /**
     * 页面恢复时刷新收藏路线卡片，并尝试加载附近站点（若已授权）。
     */
    @Override
    protected void onResume() {
        super.onResume();
        bindProfileViews();
        if (DataCache.getInstance().isCacheValid() && favoriteManager != null) {
            boolean mapChanged = !java.util.Objects.equals(graphJson, DataCache.getInstance().getJsonData());
            // 在设置页切换「未来模式」后，返回本页要按新规则重建图和站点候选
            boolean futureModeChanged = graphFutureMode != null
                    && graphFutureMode != FutureMode.isEnabled();
            // 虚拟换乘开关同理：关掉后必须重建图，否则旧图里还留着步行边
            boolean vtModeChanged = graphVirtualTransfer != null
                    && graphVirtualTransfer != VirtualTransferMode.isEnabled();
            if (mapChanged || futureModeChanged || vtModeChanged) {
                clearPath();
                clearResults();
                buildMetroGraph();
            }
            updateFavoriteCards();
            if (nearbyStationView != null && nearbyStationView.getVisibility() != View.VISIBLE
                    && LocationHelper.hasLocationPermission(this)) {
                loadNearbyStations();
            }
        }
    }

    /**
     * 页面销毁时清理资源：
     * <ul>
     *   <li>停止定时刷新任务（移除 Handler 回调）</li>
     *   <li>关闭线程池，移除所有待处理消息</li>
     * </ul>
     */
    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 停止定时刷新
        if (mHandler != null && mRefreshNearbyRunnable != null) {
            mHandler.removeCallbacks(mRefreshNearbyRunnable);
        }
        // 关闭线程池
        if (singleQueryExecutor != null) singleQueryExecutor.shutdownNow();
        if (batchQueryExecutor != null) batchQueryExecutor.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
    }

    /** 应用历史行程页选中的行程：回填起终点并恢复/重新计算结果。 */
    private void applyTripHistorySelection(Intent data) {
        if (data == null) return;
        TripHistory trip = (TripHistory) data.getSerializableExtra(TripHistoryActivity.EXTRA_RETURN_TRIP);
        String backStart = trip != null ? trip.startStation
                : data.getStringExtra(TripHistoryActivity.EXTRA_RETURN_START);
        String backEnd = trip != null ? trip.endStation
                : data.getStringExtra(TripHistoryActivity.EXTRA_RETURN_END);
        String backMode = trip != null ? trip.mode
                : data.getStringExtra(TripHistoryActivity.EXTRA_RETURN_MODE);
        if (TextUtils.isEmpty(backStart) || TextUtils.isEmpty(backEnd)) return;

        startInput.setText(backStart);
        endInput.setText(backEnd);
        lastQueryMode = TextUtils.isEmpty(backMode) ? "综合推荐" : backMode;
        hideKeyboard();
        if (trip != null && trip.pathNodes != null && !trip.pathNodes.isEmpty()
                && trip.segments != null) {
            restoreTripResult(trip);
        } else if ("最长路线".equals(lastQueryMode)) {
            performLongestQuery();
        } else if ("随机路线".equals(lastQueryMode)) {
            performRandomQuery();
        } else {
            performSingleQuery(createWeightForMode(lastQueryMode));
        }
    }

    /**
     * 复用已有 Activity 时收到新 Intent：更新目标站点/路线并刷新。
     *
     * @param intent 来源 Intent
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        if (intent.hasExtra(TripHistoryActivity.EXTRA_RETURN_TRIP)
                || intent.hasExtra(TripHistoryActivity.EXTRA_RETURN_START)) {
            // 等这一轮布局结束再回填，避免 performSingleQuery 在控件还没测量时跑
            getWindow().getDecorView().post(() -> applyTripHistorySelection(intent));
        }
    }

    /**
     * 处理从子页面返回的结果。
     * （原有逻辑不变，略作保留）
     */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQUEST_CODE_TRIP_HISTORY) {
            applyTripHistorySelection(data);
            return;
        }

        String start = data.getStringExtra("start_station");
        String end = data.getStringExtra("end_station");
        boolean validStart = start != null && !start.contains("未选择");
        boolean validEnd = end != null && !end.contains("未选择");

        switch (requestCode) {
            case REQUEST_CODE_MAP:
            case REQUEST_CODE_CITY_INFO:
            case REQUEST_CODE_LINE_INFO:
                if (validStart) startInput.setText(start);
                else { startInput.setText(""); clearPath(); }
                if (validEnd) endInput.setText(end);
                else { endInput.setText(""); clearPath(); }
                if (!validStart || !validEnd) return;
                String returnedStart = startInput.getText().toString().trim();
                String returnedEnd = endInput.getText().toString().trim();
                if (lastResult != null
                        && returnedStart.equals(lastResult.start)
                        && returnedEnd.equals(lastResult.end)) {
                    restoreLastResult();
                } else {
                    performSingleQuery(getEffectiveWeight());
                }
                return;
            case REQUEST_CODE_SETTINGS:
                String currentStart = startInput.getText().toString().trim();
                String currentEnd = endInput.getText().toString().trim();
                if (!TextUtils.isEmpty(currentStart) && !TextUtils.isEmpty(currentEnd)) {
                    performSingleQuery(getEffectiveWeight());
                }
                return;
        }
    }

    // ---------- 初始化视图与监听器 ----------

    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        startInput = findViewById(R.id.startInput);
        endInput = findViewById(R.id.endInput);
        swapBtn = findViewById(R.id.swapBtn);
        timeMinButton = findViewById(R.id.timeMinButton);
        transferMinButton = findViewById(R.id.transferMinButton);
        crowdMinButton = findViewById(R.id.crowdMinButton);
        summaryText = findViewById(R.id.summaryText);
        routeSegmentContainer = findViewById(R.id.routeSegmentContainer);
        showMapBtn = findViewById(R.id.showMapBtn);
        mapFileBtn = findViewById(R.id.mapFileBtn);
        btnSaveFavorite = findViewById(R.id.btnSaveFavorite);
        favoriteContainer = findViewById(R.id.favoriteContainer);
        summaryTable = findViewById(R.id.summaryTable);
        resultView = findViewById(R.id.resultView);
        btnShowPath = findViewById(R.id.btnShowPath);
        randomBtn = findViewById(R.id.randomBtn);
        shortestDistanceButton = findViewById(R.id.shortestDistanceButton);
        cheapRouteButton = findViewById(R.id.cheapRouteButton);
        customWeightButton = findViewById(R.id.customWeightButton);
        jdAssistantBtn = findViewById(R.id.jdAssistantBtn);
        tvTitle = findViewById(R.id.tvTitle);
        mainDrawer = findViewById(R.id.mainDrawer);
        // 设计稿：抽屉宽度 = 屏宽 82%
        View drawerRoot = findViewById(R.id.drawerRoot);
        if (drawerRoot != null) {
            DrawerLayout.LayoutParams drawerLp = (DrawerLayout.LayoutParams) drawerRoot.getLayoutParams();
            drawerLp.width = (int) (getResources().getDisplayMetrics().widthPixels * 0.82f);
            drawerRoot.setLayoutParams(drawerLp);
        }
        tvProfileName = findViewById(R.id.tvProfileName);
        imgTitleAvatar = findViewById(R.id.imgTitleAvatar);
        // 标题栏头像从左滑出菜单
        imgTitleAvatar.setOnClickListener(v -> toggleMenu());
        imgDrawerAvatar = findViewById(R.id.imgDrawerAvatar);
        checkInBtn = findViewById(R.id.checkInBtn);
        tripHistoryBtn = findViewById(R.id.tripHistoryBtn);
        favoriteBtn = findViewById(R.id.favoriteBtn);
        nearbyStationView = findViewById(R.id.nearbyStationView);
        nearbyStationContainer = findViewById(R.id.nearbyStationContainer);
        moreStrategyBtn = findViewById(R.id.moreStrategyBtn);
        strategyGridLayout = findViewById(R.id.strategyGridLayout);

        // 精简版隐藏地图编辑/实测相关入口，完整版保持可见。
        int editorVisibility = getResources().getBoolean(R.bool.show_editor_entries)
                ? View.VISIBLE : View.GONE;
        findViewById(R.id.coveragePreviewBtn).setVisibility(editorVisibility);
        findViewById(R.id.editMetroV2Btn).setVisibility(editorVisibility);
    }

    /**
     * 为视图绑定点击、长按、选择等事件监听。
     */
    private void setupListeners() {
        // 「选择地图」直接进地图管理 Activity，不再先弹城市列表对话框。
        setDrawerAction(mapFileBtn, v -> {
            hideKeyboard();
            mainDrawer.closeDrawers();
            startActivity(new Intent(MainActivity.this, MapManageActivity.class));
        });
        // 多端同步：两台手机互换打卡与行程，走局域网，不起服务器
        setDrawerAction(findViewById(R.id.syncBtn), v -> {
            hideKeyboard();
            mainDrawer.closeDrawers();
            startActivity(new Intent(MainActivity.this, SyncActivity.class));
        });
        setDrawerAction(findViewById(R.id.btnEditProfile),
                v -> startActivity(new Intent(MainActivity.this, EditProfileActivity.class)));

        // 底部三格：设置 / 关于（夜间模式已取消，只保留白天配色）
        setDrawerAction(findViewById(R.id.drawerFootSettings),
                v -> startActivity(new Intent(MainActivity.this, SettingActivity.class)));
        setDrawerAction(findViewById(R.id.drawerFootAbout), v -> showAboutAuthorDialog());
        setDrawerAction(findViewById(R.id.stationDetectorBtn),
                v -> startActivity(new Intent(MainActivity.this, StationDetectorActivity.class)));
        setDrawerAction(findViewById(R.id.coveragePreviewBtn), v -> metroTools.showCoverage());

        setDrawerAction(checkInBtn, v -> {
            hideKeyboard();
            startActivity(new Intent(MainActivity.this, CheckInActivity.class));
        });

        setDrawerAction(tripHistoryBtn, v -> {
            hideKeyboard();
            Intent intent = new Intent(MainActivity.this, TripHistoryActivity.class);
            startActivityForResult(intent, REQUEST_CODE_TRIP_HISTORY);
        });

        setDrawerAction(favoriteBtn, v -> startActivity(new Intent(MainActivity.this, FavoriteRoutesActivity.class)));

        setDrawerAction(showMapBtn, v -> {
            hideKeyboard();
            v.postDelayed(() -> {
                Intent intent = new Intent(MainActivity.this, MapViewActivity.class);
                String start = startInput.getText().toString().trim();
                String end = endInput.getText().toString().trim();
                if (!TextUtils.isEmpty(start)) intent.putExtra("start_station", start);
                if (!TextUtils.isEmpty(end)) intent.putExtra("end_station", end);
                if (searchPath != null && !searchPath.isEmpty()) {
                    ArrayList<String> stationNames = new ArrayList<>();
                    for (String node : searchPath) {
                        String[] parts = GraphKeyUtils.parseNode(node);
                        stationNames.add(parts[1]);
                    }
                    intent.putStringArrayListExtra("path_stations", stationNames);
                    // 完整节点（方向键|站名）：路线详情页的分段/时间计算依赖它，
                    // 只传站名会让 getRouteSegments 在 parseNode 时越界崩溃
                    intent.putStringArrayListExtra("path_nodes", new ArrayList<>(searchPath));
                }
                startActivityForResult(intent, REQUEST_CODE_MAP);
            }, 100);
        });

        swapBtn.setOnClickListener(v -> {
            hideKeyboard();
            String tmp = startInput.getText().toString();
            startInput.setText(endInput.getText().toString());
            endInput.setText(tmp);
            performSingleQuery(getEffectiveWeight());
        });

        timeMinButton.setOnClickListener(v -> {
            SearchWeight weight = new SearchWeight(0, 0, Double.POSITIVE_INFINITY, 1, 0);
            lastQueryMode = "最短时间";
            hideKeyboard();
            performSingleQuery(weight);
        });

        transferMinButton.setOnClickListener(v -> {
            SearchWeight weight = new SearchWeight(0.1, 1, Double.POSITIVE_INFINITY, 0, 0);
            lastQueryMode = "最少换乘";
            hideKeyboard();
            performSingleQuery(weight);
        });

        crowdMinButton.setOnClickListener(v -> {
            SearchWeight weight = new SearchWeight(0, 0.1, Double.POSITIVE_INFINITY, 0, 0, 1);
            lastQueryMode = "最不拥挤";
            hideKeyboard();
            performSingleQuery(weight);
        });

        btnSaveFavorite.setOnClickListener(v -> saveCurrentRoute());
        btnShowPath.setOnClickListener(v -> showStationsAlongSegment());

        randomBtn.setOnClickListener(v -> {
            lastQueryMode = "随机路线";
            hideKeyboard();
            performRandomQuery();
        });

        shortestDistanceButton.setOnClickListener(v -> {
            SearchWeight weight = SearchWeight.getShortestWeight();
            lastQueryMode = "最短距离";
            hideKeyboard();
            performSingleQuery(weight);
        });

        cheapRouteButton.setOnClickListener(v -> {
            lastQueryMode = "最长路线";
            hideKeyboard();
            performLongestQuery();
        });

        customWeightButton.setOnClickListener(v -> showCustomWeightDialog());
        setDrawerAction(jdAssistantBtn, v -> startActivity(new Intent(MainActivity.this, JdListActivity.class)));

        // 菜单统一从左侧滑出（见 AGENTS.md），其余按钮不负责开合菜单

        setDrawerAction(findViewById(R.id.editMetroV2Btn),
                v -> startActivity(new Intent(this, MetroV2Activity.class)));
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            /**
             * OnBackPressedDispatcher 回调：处理返回键的自定义逻辑。
             */
            @Override
            public void handleOnBackPressed() {
                if (mainDrawer.isDrawerVisible(Gravity.START)) {
                    mainDrawer.closeDrawer(Gravity.START);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });

        setDrawerAction(findViewById(R.id.toCityInfoBtn), v -> {
            Intent intent = new Intent(MainActivity.this, CityInfoActivity.class);
            String start = startInput.getText().toString().trim();
            String end = endInput.getText().toString().trim();
            if (!TextUtils.isEmpty(start)) intent.putExtra("start_station", start);
            if (!TextUtils.isEmpty(end)) intent.putExtra("end_station", end);
            startActivityForResult(intent, REQUEST_CODE_CITY_INFO);
        });

        setDrawerAction(findViewById(R.id.toStationInfoBtn), v -> {
            Intent intent = new Intent(MainActivity.this, StationInfoActivity.class);
            startActivityForResult(intent, REQUEST_CODE_CITY_INFO);
        });

        // 分段行的点击在填充时逐行挂，见 fillSegmentRows()

        moreStrategyBtn.setOnClickListener(v -> {
            if (strategyGridLayout.getVisibility() == View.GONE) {
                strategyGridLayout.setVisibility(View.VISIBLE);
                moreStrategyBtn.setText("收起选项");
            } else {
                strategyGridLayout.setVisibility(View.GONE);
                moreStrategyBtn.setText("更多选项");
            }
        });
    }

    /**
     * 显示区间详情对话框。
     *
     * @param segment 区间 参数
     */
    @SuppressLint("SetTextI18n")
    private void showSegmentDetailDialog(RouteSegment segment) {
        DataCache cache = DataCache.getInstance();
        Map<String, List<String>> dirStations = cache.getDirStations();
        if (dirStations == null || !dirStations.containsKey(segment.dirKey)) {
            Toast.makeText(this, "无法获取该分段站点数据", Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> allStations = dirStations.get(segment.dirKey);
        if (allStations == null || allStations.isEmpty()) {
            Toast.makeText(this, "站点数据为空", Toast.LENGTH_SHORT).show();
            return;
        }
        int startIdx = allStations.indexOf(segment.startStation);
        int endIdx = allStations.indexOf(segment.endStation);
        if (startIdx == -1 || endIdx == -1) {
            Toast.makeText(this, "无法定位起终点站点", Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> subStations;
        if (startIdx <= endIdx) {
            subStations = allStations.subList(startIdx, endIdx + 1);
        } else {
            subStations = allStations.subList(endIdx, startIdx + 1);
            Collections.reverse(subStations);
        }
        List<String> displayItems = new ArrayList<>();
        for (int i = 0; i < subStations.size(); i++) {
            displayItems.add((i + 1) + ". " + subStations.get(i));
        }

        MetroData metroData = cache.getMetroData();
        int lineColor = getResources().getColor(R.color.qq_muted);
        if (metroData != null && metroData.lines != null) {
            Line line = metroData.lines.get(segment.lineId);
            if (line != null && line.color != null) {
                String colorStr = line.color;
                if (!colorStr.startsWith("#")) colorStr = "#" + colorStr;
                try {
                    lineColor = Color.parseColor(colorStr);
                } catch (Exception ignored) {}
            }
        }

        String titleText = segment.lineName + " - " + segment.direction + "方向";
        SpannableString titleSpan = new SpannableString(titleText);
        titleSpan.setSpan(new ForegroundColorSpan(lineColor), 0, titleText.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(titleSpan);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dpToPx(16), dpToPx(16), dpToPx(16), dpToPx(16));

        ListView listView = new ListView(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, displayItems);
        listView.setAdapter(adapter);

        int maxHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.6);
        FrameLayout frameLayout = new FrameLayout(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxHeight
        );
        frameLayout.addView(listView, lp);
        layout.addView(frameLayout);

        builder.setView(layout);
        builder.setPositiveButton("关闭", null);
        builder.show();
    }

    // ---------- 数据构建 ----------

    /**
     * 从当前地图数据重建地铁图（含双时间轴与未开通站过滤）。
     */
    private void buildMetroGraph() {
        graphJson = DataCache.getInstance().getJsonData();
        // 地图切换后重新构建图和站点补全器，旧图不会继续参与新的查询。
        DataCache cache = DataCache.getInstance();
        String keyCity = cache.getKeyCity();
        metroGraph = new MetroGraph();
        Set<String> stationsFromGraph = new HashSet<>();
        try {
            MetroData metroData = cache.getMetroData();
            metroGraph.buildGraphs(metroData, keyCity);
        } catch (Exception ex) {
            Log.e(MainActivity.class.toString(), ex.getMessage());
            return;
        }
        allStations = StationUtils.getActiveStationList();
        Collections.sort(allStations);
        setupAutoComplete();
        updateFavoriteCards();
        graphFutureMode = FutureMode.isEnabled();
        graphVirtualTransfer = VirtualTransferMode.isEnabled();
    }

    /**
     * 配置站点名自动补全。
     */
    private void setupAutoComplete() {
        FuzzyStationAdapter adapter = new FuzzyStationAdapter(this, allStations);
        startInput.setAdapter(adapter);
        endInput.setAdapter(adapter);
        startInput.setThreshold(1);
        endInput.setThreshold(1);

        TextWatcher favoriteFilterWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updateFavoriteCards(); }
            @Override public void afterTextChanged(Editable s) {}
        };
        startInput.addTextChangedListener(favoriteFilterWatcher);
        endInput.addTextChangedListener(favoriteFilterWatcher);
    }

    // ---------- 查询逻辑 ----------

    /**
     * 路径finder。
     */
    private interface PathFinder {
        /**
         * 获取。
         *
         * @param graph 地铁图
         * @param start 起点站
         * @param end 终点站
         * @param weight 查询权重
         * @return PathResult 实例
         */
        PathResult find(MetroGraph graph, String start, String end, SearchWeight weight);
    }

    /**
     * 在后台线程执行路径规划并把结果切回主线程展示。
     *
     * @param finder finder 参数
     * @param showSuggestion 是否显示建议
     */
    private void performQueryAsync(PathFinder finder, boolean showSuggestion) {
        performQueryAsync(finder, showSuggestion, null);
    }

    /**
     * 在后台线程执行路径规划并把结果切回主线程展示。
     *
     * @param finder finder 参数
     * @param showSuggestion 是否显示建议
     * @param weightOverride 权重override 参数
     */
    @SuppressLint({"DefaultLocale", "SetTextI18n"})
    private void performQueryAsync(PathFinder finder, boolean showSuggestion, SearchWeight weightOverride) {
        // 输入校验和模糊匹配在主线程完成，耗时的图搜索及时间计算交给单线程执行器。
        TextView summarySuggestion = findViewById(R.id.summarySuggestion);
        summarySuggestion.setVisibility(View.GONE);
        Button btnNavigate = findViewById(R.id.btnNavigateAmap);
        btnNavigate.setVisibility(View.GONE);

        if (metroGraph == null) {
            summaryText.setText("请先加载数据");
            hideResultViews();
            return;
        }

        String start = startInput.getText().toString().trim();
        String end = endInput.getText().toString().trim();
        if (TextUtils.isEmpty(start) || TextUtils.isEmpty(end)) {
            summaryText.setText("请输入起点和终点");
            hideResultViews();
            return;
        }

        allStations = StationUtils.getActiveStationList();
        String matchedStart = TextMatchUtils.findBestMatch(start, allStations);
        String matchedEnd = TextMatchUtils.findBestMatch(end, allStations);
        if (matchedStart == null || matchedEnd == null) {
            summaryText.setText("站点不存在，请检查输入");
            hideResultViews();
            return;
        }

        if (!matchedStart.equals(start)) {
            startInput.setText(matchedStart);
            Toast.makeText(this, "自动匹配起点：" + matchedStart, Toast.LENGTH_SHORT).show();
            start = matchedStart;
        }
        if (!matchedEnd.equals(end)) {
            endInput.setText(matchedEnd);
            Toast.makeText(this, "自动匹配终点：" + matchedEnd, Toast.LENGTH_SHORT).show();
            end = matchedEnd;
        }

        if (start.equals(end)) {
            summaryText.setText("无需乘坐地铁");
            hideResultViews();
            return;
        }

        summaryText.setText("正在计算路线...");
        summaryTable.setVisibility(View.GONE);
        resultView.setVisibility(View.GONE);
        btnShowPath.setVisibility(View.GONE);
        routeSegmentContainer.removeAllViews();
        routeSegmentContainer.setVisibility(View.GONE);

        if (currentSingleTask != null && !currentSingleTask.isDone()) {
            currentSingleTask.cancel(true);
        }

        final String finalStart = start;
        final String finalEnd = end;
        final long thisQueryId = singleQueryId.incrementAndGet();

        // 每次查询递增 ID；旧任务即使晚返回，也不会覆盖最近一次结果。
        currentSingleTask = singleQueryExecutor.submit(() -> {
            try {
                SearchWeight weight = (weightOverride != null) ? weightOverride : SearchWeight.fromContext(MainActivity.this);
                PathResult result = finder.find(metroGraph, finalStart, finalEnd, weight);
                if (result == null || result.transfers == -1) {
                    mainHandler.post(() -> {
                        if (thisQueryId == singleQueryId.get()) {
                            summaryText.setText("无法规划路线，请确认线路是否脱网或站点未开通");
                            hideResultViews();
                        }
                    });
                    return;
                }

                double distance = metroGraph.computePathDistance(result.path);
                double time = TimeCalculator.computeTotalTime(result.path, metroGraph, weight, System.currentTimeMillis());
                int stationCount = metroGraph.getUniqueStationCount(result.path) - 1;
                List<RouteSegment> segments = metroGraph.getRouteSegments(result.path);
                String routeText = metroGraph.formatRouteWithDirection(result.path).replace("；", "\n");

                QueryResultData data = new QueryResultData(
                        result, distance, time / 60, stationCount, segments, routeText, weight,
                        finalStart, finalEnd, showSuggestion
                );

                // 计算完成后切回主线程，只更新与当前 queryId 相同的结果。
                mainHandler.post(() -> {
                    if (thisQueryId == singleQueryId.get()) {
                        applySingleResult(data);
                    }
                });
            } catch (RuntimeException error) {
                Log.e("MainActivity", "路线计算失败", error);
                mainHandler.post(() -> {
                    if (thisQueryId == singleQueryId.get()) {
                        summaryText.setText("路线计算失败，请检查当前地图数据");
                        hideResultViews();
                    }
                });
            }
        });
    }

    /**
     * 隐藏结果视图。
     */
    private void hideResultViews() {
        summaryTable.setVisibility(View.GONE);
        resultView.setVisibility(View.GONE);
        btnShowPath.setVisibility(View.GONE);
        if (routeSegmentContainer != null) {
            routeSegmentContainer.removeAllViews();
            routeSegmentContainer.setVisibility(View.GONE);
        }
    }

    /**
     * 应用single结果。
     *
     * @param data 数据
     */
    private void applySingleResult(QueryResultData data) {
        lastResult = data;
        renderResult(data);
        saveTripHistory(data);
    }

    /**
     * 恢复last结果。
     */
    private void restoreLastResult() {
        if (lastResult != null) {
            renderResult(lastResult);
        }
    }

    /**
     * 把乘车分段逐行铺进 {@code routeSegmentContainer}。
     * <p>
     * 之前用的是 ListView + 手动测量总高度，在 ScrollView 里很容易算矮一行
     * （最后一段的起终点被卡片边缘切掉）。改成 LinearLayout 逐行 addView 后，
     * 高度完全由内容决定，不再依赖测量时机。每一行点击进入分段详情。
     * </p>
     *
     * @param segments 乘车分段列表
     */
    private void fillSegmentRows(List<RouteSegment> segments) {
        routeSegmentContainer.removeAllViews();
        for (int i = 0; i < segments.size(); i++) {
            View row = RouteSegmentAdapter.inflateItem(this, routeSegmentContainer);
            RouteSegmentAdapter.bindItem(this, row, segments, i);
            final RouteSegment segment = segments.get(i);
            row.setOnClickListener(v -> showSegmentDetailDialog(segment));
            routeSegmentContainer.addView(row);
        }
    }

    /**
     * 把路径规划结果渲染到列表与地图上。
     *
     * @param data 数据
     */
    private void renderResult(QueryResultData data) {
        // 先刷新摘要统计，再铺开车段行，最后保存图节点供地图页复用。
        PathResult result = data.result;
        double distance = data.distance;
        double time = data.time;
        int stationCount = data.stationCount;
        List<RouteSegment> segments = data.segments;

        int hour = (int) ((time + 0.5f) / 60);
        int minute = (int) (time - hour * 60 + 0.5f);

        TextView tvTransfers = findViewById(R.id.tvTransfers);
        TextView tvDistance = findViewById(R.id.tvDistance);
        TextView tvFare = findViewById(R.id.tvFare);
        TextView tvTime = findViewById(R.id.tvTime);

        tvDistance.setText(String.format(Locale.US, "%.1f千米", distance));
        tvFare.setText(String.format(Locale.US, "%d元", Math.round(result.totalMoney)));
        if (hour > 0) tvTime.setText(String.format(Locale.US, "%d时%d分", hour, minute));
        else tvTime.setText(String.format(Locale.US, "%d分", minute));
        tvTransfers.setText(String.format(Locale.US, "%d次换乘", result.transfers));

        summaryText.setText("点击“路线详情”按钮可查看该分段沿途所有站点");
        summaryTable.setVisibility(View.VISIBLE);
        resultView.setVisibility(View.VISIBLE);
        btnShowPath.setVisibility(View.VISIBLE);

        if (segments != null && !segments.isEmpty()) {
            fillSegmentRows(segments);
            routeSegmentContainer.setVisibility(View.VISIBLE);
        } else {
            routeSegmentContainer.setVisibility(View.GONE);

            // 起终点正好是虚拟换乘的两头：全程只有出站步行，没有乘车段可列，
            // 这里明确写出来，而不是留一张空卡片。
            int walkSeconds = StationUtils.getVirtualTransferSeconds(data.start, data.end);
            if (walkSeconds >= 0) {
                summaryText.setText(String.format(Locale.US,
                        "出站步行约 %d 分钟即可到达，无需乘车",
                        Math.max(1, Math.round(walkSeconds / 60f))));
                // 没有乘车段，整块「乘车路线」都别留空壳
                resultView.setVisibility(View.GONE);
            }
        }

        searchPath = result.path;

        // 同步到跨页会话：地图页 / 路线详情页 / 查询页重建都从这里取数据
        RouteSession.get().syncQuery(data.start, data.end, data, result.path);

        // 全程只有出站步行时，上面已经写了「步行约 X 分钟即可到达」，
        // 再弹一条「比地铁快」的建议既重复又自相矛盾，跳过。
        boolean walkOnly = segments == null || segments.isEmpty();
        if (!walkOnly && data.showSuggestion) addWalkingSuggestion(data.start, data.end, time);
    }

    /**
     * 恢复行程结果。
     *
     * @param trip 行程 参数
     */
    private void restoreTripResult(TripHistory trip) {
        PathResult result = new PathResult(trip.transfers, 0, new ArrayList<>(trip.pathNodes));
        result.totalMoney = trip.fare;
        result.specialMoney = trip.specialMoney;
        QueryResultData data = new QueryResultData(
                result,
                trip.distanceKm,
                trip.timeMinutes,
                trip.stationCount,
                new ArrayList<>(trip.segments),
                "",
                createWeightForMode(trip.mode),
                trip.startStation,
                trip.endStation,
                trip.walkSuggestion
        );
        lastResult = data;
        renderResult(data);
    }

    /**
     * 保存行程历史。
     *
     * @param data 数据
     */
    private void saveTripHistory(QueryResultData data) {
        if (tripHistoryManager == null) return;
        try {
            // 行程同时保存人类可读站名和图节点，详情页可直接恢复原始方向信息。
            TripHistory record = new TripHistory(data.start, data.end, System.currentTimeMillis());
            record.city = DataCache.getInstance().getKeyCity();
            record.distanceKm = data.distance;
            record.transfers = data.result.transfers;
            record.fare = data.result.totalMoney;
            record.timeMinutes = data.time;
            record.mode = lastQueryMode;

            List<String> stationNames = new ArrayList<>();
            if (data.result.path != null) {
                for (String node : data.result.path) {
                    String[] parts = GraphKeyUtils.parseNode(node);
                    if (parts.length >= 2) stationNames.add(parts[1]);
                }
            }
            record.stations = stationNames;
            record.pathNodes = new ArrayList<>(data.result.path);
            record.segments = new ArrayList<>(data.segments);
            record.specialMoney = data.result.specialMoney;
            record.stationCount = data.stationCount;
            record.walkSuggestion = data.showSuggestion;

            tripHistoryManager.addRecord(record);
        } catch (Exception e) {
            Log.e("MainActivity", "保存行程记录失败", e);
        }
    }

    /**
     * 执行single查询。
     *
     * @param weight 查询权重
     */
    @SuppressLint("SetTextI18n")
    private void performSingleQuery(SearchWeight weight) {
        final SearchWeight finalWeight = (weight != null) ? weight : getEffectiveWeight();
        performQueryAsync(MetroGraph::findTransferPath, true, finalWeight);
    }

    /**
     * 创建权重为模式。
     *
     * @param mode 模式
     * @return SearchWeight 实例
     */
    private SearchWeight createWeightForMode(String mode) {
        if ("最短时间".equals(mode)) {
            return new SearchWeight(0, 0, Double.POSITIVE_INFINITY, 1, 0);
        }
        if ("最少换乘".equals(mode)) {
            return new SearchWeight(0.1, 1, Double.POSITIVE_INFINITY, 0, 0);
        }
        if ("最不拥挤".equals(mode)) {
            return new SearchWeight(0, 0.1, Double.POSITIVE_INFINITY, 0, 0, 1);
        }
        if ("最短距离".equals(mode)) {
            return SearchWeight.getShortestWeight();
        }
        if ("最长路线".equals(mode) || "氪金路线".equals(mode)) {
            return new SearchWeight(0, 0, 0, 1, 0, 0);
        }
        return SearchWeight.fromContext(this);
    }

    /**
     * 显示custom权重对话框。
     */
    @SuppressLint("SetTextI18n")
    private void showCustomWeightDialog() {
        // 滑块只修改内存中的当前权重；用户确认或停止拖动时才持久化并重新查询。
        SearchWeight baseWeight = getEffectiveWeight();
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dpToPx(20), dpToPx(16), dpToPx(20), dpToPx(8));

        double[] values = {
                baseWeight.distanceWeight, baseWeight.transferWeight, baseWeight.moneyWeight,
                baseWeight.timeWeight, baseWeight.stationWeight, baseWeight.crowdWeight
        };
        String[] labels = {"距离权重", "换乘权重", "票价权重", "时间权重", "站点数权重", "拥挤度权重"};
        SeekBar[] bars = new SeekBar[labels.length];
        TextView[] valueTexts = new TextView[labels.length];

        for (int i = 0; i < labels.length; i++) {
            TextView label = new TextView(this);
            label.setText(labels[i]);
            label.setTextColor(getResources().getColor(R.color.qq_text));
            layout.addView(label);

            SeekBar bar = new SeekBar(this);
            bar.setMax(100);
            bar.setProgress((int) Math.round(values[i] * 100));
            bars[i] = bar;
            layout.addView(bar);

            TextView value = new TextView(this);
            value.setText(String.format(Locale.US, "%.2f", values[i]));
            value.setTextColor(getResources().getColor(R.color.qq_muted));
            valueTexts[i] = value;
            layout.addView(value);
        }

        final SearchWeight[] current = {baseWeight};
        for (int i = 0; i < bars.length; i++) {
            final int index = i;
            bars[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    double v = progress / 100.0;
                    valueTexts[index].setText(String.format(Locale.US, "%.2f", v));
                    values[index] = v;
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {
                    current[0] = new SearchWeight(values[0], values[1], values[2], values[3], values[4], values[5]);
                    lastQueryMode = "自定义";
                    current[0].saveToContext(MainActivity.this);
                    if (!TextUtils.isEmpty(startInput.getText().toString().trim())
                            && !TextUtils.isEmpty(endInput.getText().toString().trim())) {
                        performSingleQuery(current[0]);
                    }
                }
            });
        }

        new AlertDialog.Builder(this)
                .setTitle("自定义路线权重")
                .setView(layout)
                .setPositiveButton("查询", (dialog, which) -> {
                    current[0] = new SearchWeight(values[0], values[1], values[2], values[3], values[4], values[5]);
                    lastQueryMode = "自定义";
                    current[0].saveToContext(this);
                    performSingleQuery(current[0]);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 获取effective权重。
     *
     * @return SearchWeight 实例
     */
    private SearchWeight getEffectiveWeight() {
        return lastResult != null ? lastResult.weight : SearchWeight.fromContext(this);
    }

    /**
     * 执行随机查询。
     */
    @SuppressLint("SetTextI18n")
    private void performRandomQuery() {
        performQueryAsync((graph, s, e, w) -> graph.findRandomPath(s, e, w, 20), false);
    }

    /**
     * 执行longest查询。
     */
    @SuppressLint("SetTextI18n")
    private void performLongestQuery() {
        performQueryAsync((graph, s, e, w) -> graph.findLongestPath(s, e, w, 20), false);
    }

    /**
     * 添加walkingsuggestion。
     *
     * @param start 起点站
     * @param end 终点站
     * @param time 时间 参数
     */
    @SuppressLint("SetTextI18n")
    private void addWalkingSuggestion(String start, String end, double time) {
        // 用局部平面距离估算两站步行时间，仅在明显快于地铁且距离较短时提示。
        DataCache cache = DataCache.getInstance();
        Map<String, double[]> coords = cache.getStationCoords();
        if (coords == null || !coords.containsKey(start) || !coords.containsKey(end)) return;

        TextView summarySuggestion = findViewById(R.id.summarySuggestion);
        Button btnNavigate = findViewById(R.id.btnNavigateAmap);
        double[] startCoord = coords.get(start);
        double[] endCoord = coords.get(end);

        double latDiff = (startCoord[1] - endCoord[1]) * 111320;
        double lonDiff = (startCoord[0] - endCoord[0]) * 111320 * Math.cos(Math.toRadians((startCoord[1] + endCoord[1]) / 2));
        double walkDistance = Math.abs(latDiff) + Math.abs(lonDiff);
        double walkTimeMin = walkDistance * 1.2 / 1.35 / 60.0;
        double metroTimeMin = time;

        if (walkTimeMin < metroTimeMin) {
            String suggestion = String.format(Locale.CHINA, "温馨建议：步行约%.0f分钟(约%.0f米)，比地铁快约%.0f分钟",
                    walkTimeMin, walkDistance, metroTimeMin - walkTimeMin);
            summarySuggestion.setVisibility(View.VISIBLE);
            summarySuggestion.setText(suggestion);
            btnNavigate.setVisibility(View.VISIBLE);
            btnNavigate.setOnClickListener(v -> navigateToAmap(start, end));
        } else {
            summarySuggestion.setVisibility(View.GONE);
            btnNavigate.setVisibility(View.GONE);
        }
    }

    /**
     * navigate转为amap。
     *
     * @param start 起点站
     * @param end 终点站
     */
    @SuppressLint("QueryPermissionsNeeded")
    private void navigateToAmap(String start, String end) {
        DataCache cache = DataCache.getInstance();
        Map<String, double[]> coords = cache.getStationCoords();
        if (coords == null || !coords.containsKey(start) || !coords.containsKey(end)) {
            Toast.makeText(this, "无法获取坐标", Toast.LENGTH_SHORT).show();
            return;
        }

        double[] startCoord = coords.get(start);
        double[] endCoord = coords.get(end);
        double[] startGcj = CoordinateUtils.toGcj02IfInChina(startCoord[0], startCoord[1]);
        double[] endGcj = CoordinateUtils.toGcj02IfInChina(endCoord[0], endCoord[1]);

        double startLon = startGcj[0];
        double startLat = startGcj[1];
        double endLon = endGcj[0];
        double endLat = endGcj[1];

        String uri = "androidamap://route?sourceApplication=" + getPackageName()
                + "&sname=" + Uri.encode(start) + "(地铁站)"
                + "&slat=" + startLat
                + "&slon=" + startLon
                + "&dname=" + Uri.encode(end) + "(地铁站)"
                + "&dlat=" + endLat
                + "&dlon=" + endLon
                + "&dev=0"
                + "&m=0"
                + "&t=4";

        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
        intent.setPackage("com.autonavi.minimap");
        try {
            startActivity(intent);
            Log.d("Amap", "唤起高德步行导航: " + uri);
        } catch (Exception e) {
            Log.e("Amap", "唤起高德失败", e);
            String webUri = "https://uri.amap.com/navigation?from=" + startLon + "," + startLat + "," + Uri.encode(start)
                    + "&to=" + endLon + "," + endLat + "," + Uri.encode(end)
                    + "&mode=walk";
            Intent webIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(webUri));
            if (webIntent.resolveActivity(getPackageManager()) != null) {
                startActivity(webIntent);
            } else {
                Toast.makeText(this, "请安装高德地图或使用浏览器", Toast.LENGTH_LONG).show();
            }
        }
    }

    // ---------- 清空路径 ----------

    /**
     * 清除地图上的高亮路径。
     */
    private void clearPath() {
        startInput.setText("");
        endInput.setText("");
        routeSegmentContainer.removeAllViews();
        routeSegmentContainer.setVisibility(View.GONE);
        if (summaryTable != null) {
            summaryTable.setVisibility(View.GONE);
            resultView.setVisibility(View.GONE);
            btnShowPath.setVisibility(View.GONE);
        }
        summaryText.setText("请输入起点和终点进行查询");
        summaryText.setVisibility(View.VISIBLE);
        startInput.clearFocus();
        endInput.clearFocus();

        TextView summarySuggestion = findViewById(R.id.summarySuggestion);
        Button btnNavigate = findViewById(R.id.btnNavigateAmap);
        summarySuggestion.setVisibility(View.GONE);
        btnNavigate.setVisibility(View.GONE);

        GraphicsViewUtils.hideKeyboard(this, getCurrentFocus());
    }

    // ---------- 收藏路线 ----------

    /**
     * 保存当前路线。
     */
    @SuppressLint("SetTextI18n")
    private void saveCurrentRoute() {
        String start = startInput.getText().toString().trim();
        String end = endInput.getText().toString().trim();
        if (TextUtils.isEmpty(start) || TextUtils.isEmpty(end)) {
            Toast.makeText(this, "请先输入起点和终点", Toast.LENGTH_SHORT).show();
            return;
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("保存常用路线");

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dpToPx(16), dpToPx(16), dpToPx(16), dpToPx(8));

        TextView hint = new TextView(this);
        hint.setText("保存路线：" + start + " → " + end);
        hint.setTextSize(14);
        hint.setTextColor(getResources().getColor(R.color.qq_muted));
        hint.setPadding(0, 0, 0, dpToPx(12));
        layout.addView(hint);

        LinearLayout labelRow = createLabeledInput("标签", "");
        layout.addView(labelRow);

        builder.setView(layout);
        builder.setPositiveButton("保存", (dialog, which) -> {
            EditText etLabel = (EditText) labelRow.getChildAt(1);
            String label = etLabel.getText().toString().trim();
            if (label.isEmpty()) label = start + "→" + end;

            String city = DataCache.getInstance().getKeyCity();
            List<FavoriteRoute> all = favoriteManager.loadRoutes();
            for (FavoriteRoute r : all) {
                if (r.keyCity.equals(city) && r.label.equalsIgnoreCase(label)) {
                    Toast.makeText(MainActivity.this, "标签 \"" + label + "\" 已存在，请更换名称", Toast.LENGTH_SHORT).show();
                    return;
                }
            }

            FavoriteRoute route = new FavoriteRoute(city, start, end, label);
            favoriteManager.addRoute(route);
            updateFavoriteCards();
            Toast.makeText(MainActivity.this, "已保存", Toast.LENGTH_SHORT).show();
            GraphicsViewUtils.hideKeyboard(MainActivity.this, getCurrentFocus());
            startInput.clearFocus();
            endInput.clearFocus();
        });
        builder.setNegativeButton("取消", null);
        builder.show();
    }

    // ---------- 附近站点（快速输入） ----------

    /**
     * 加载 5km 范围内的最近地铁站，以标签形式显示在起终点输入框下方。
     * <p>
     * 该方法加入了并发控制（{@link #isFetchingLocation}），
     * 防止在上一次定位未完成时重复发起请求。
     */
    private void loadNearbyStations() {
        // 定位回调可能多次触发，isFetchingLocation 防止并发请求重复刷新卡片。
        // 如果已有定位请求正在进行，则跳过本次，避免并发冲突
        if (isFetchingLocation) {
            return;
        }

        if (!LocationHelper.hasLocationPermission(this)) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQUEST_LOCATION_PERMISSION);
            return;
        }

        if (!DataCache.getInstance().isCacheValid()) {
            nearbyStationView.setVisibility(View.GONE);
            return;
        }

        // 标记开始请求
        isFetchingLocation = true;

        LocationHelper.getCurrentLocation(this, LocationHelper.LOCATION_TIMEOUT_MS,
                new LocationHelper.OnLocationResult() {
                    /**
                     * 定位成功回调：经纬度为 WGS-84 坐标。
                     *
                     * @param longitude 经度（WGS-84）
                     * @param latitude 纬度（WGS-84）
                     */
                    @Override
                    public void onLocation(double longitude, double latitude) {
                        runOnUiThread(() -> {
                            showNearbyStations(longitude, latitude);
                            isFetchingLocation = false;   // 请求结束
                        });
                    }

                    /**
                     * 错误回调：记录原因并向用户提示。
                     *
                     * @param reason 原因
                     */
                    @Override
                    public void onError(String reason) {
                        runOnUiThread(() -> {
                            nearbyStationView.setVisibility(View.GONE);
                            Toast.makeText(MainActivity.this, reason, Toast.LENGTH_SHORT).show();
                            isFetchingLocation = false;   // 请求结束
                        });
                    }
                });
    }

    /**
     * 在主线程渲染附近站点标签列表。
     *
     * @param longitude 当前经度（WGS-84）
     * @param latitude  当前纬度（WGS-84）
     */
    @SuppressLint("SetTextI18n")
    private void showNearbyStations(double longitude, double latitude) {
        List<LocationHelper.NearbyStation> nearby =
                LocationHelper.findNearbyStations(longitude, latitude,
                        LocationHelper.DEFAULT_RADIUS_METERS, 2);
        nearbyStationContainer.removeAllViews();

        if (nearby.isEmpty()) {
            nearbyStationView.setVisibility(View.GONE);
            return;
        }

        for (LocationHelper.NearbyStation station : nearby) {
            View card = getLayoutInflater().inflate(R.layout.item_near_favorite_route, favoriteContainer, false);
            // 附近站点的气泡用浅灰底；收藏路线另有 item_favorite_chip（浅主题色 + 星标），两者不共用。
            card.setBackgroundResource(R.drawable.bg_card_gray);
            TextView tvInfo = card.findViewById(R.id.tvFavoriteInfo);
            tvInfo.setText(station.name + " (" + station.getDistanceText() + ")");

            card.setOnClickListener(v -> {
                startInput.setText(station.name);
                startInput.setSelection(station.name.length());
                Toast.makeText(this, "已填入起点：" + station.name, Toast.LENGTH_SHORT).show();
            });
            tvInfo.setOnClickListener(v -> {
                startInput.setText(station.name);
                startInput.setSelection(station.name.length());
                Toast.makeText(this, "已填入起点：" + station.name, Toast.LENGTH_SHORT).show();
            });

            card.setOnLongClickListener(v -> {
                endInput.setText(station.name);
                endInput.setSelection(station.name.length());
                Toast.makeText(this, "已填入终点：" + station.name, Toast.LENGTH_SHORT).show();
                return true;
            });
            tvInfo.setOnLongClickListener(v -> {
                endInput.setText(station.name);
                endInput.setSelection(station.name.length());
                Toast.makeText(this, "已填入终点：" + station.name, Toast.LENGTH_SHORT).show();
                return true;
            });

            nearbyStationContainer.addView(card);
        }
        nearbyStationView.setVisibility(View.VISIBLE);
    }

    /**
     * 定位权限请求结果回调 — 授权成功后自动加载附近站点。
     * 若权限被拒绝，则停止定时刷新或仅提示一次（这里选择隐藏视图）。
     */
    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_LOCATION_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0]
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                loadNearbyStations();
            } else {
                Toast.makeText(this, "未授予定位权限，无法显示附近站点", Toast.LENGTH_SHORT).show();
                nearbyStationView.setVisibility(View.GONE);
                // 如果权限被拒绝，可以选择停止定时刷新以节省资源，但这里保持定时继续，
                // 但每次调用 loadNearbyStations 时会检测权限并再次请求，可能导致频繁弹窗，
                // 因此建议在权限被拒绝时取消定时任务。
                if (mHandler != null && mRefreshNearbyRunnable != null) {
                    mHandler.removeCallbacks(mRefreshNearbyRunnable);
                }
            }
        }
    }

    // ---------- 收藏卡片更新 ----------

    /**
     * 更新favoritecards。
     */
    private void updateFavoriteCards() {
        favoriteContainer.removeAllViews();
        View favoriteView = findViewById(R.id.favoriteView);
        String currentCity = DataCache.getInstance().getKeyCity();
        if (TextUtils.isEmpty(currentCity)) {
            favoriteView.setVisibility(View.GONE);
            return;
        }

        String startQuery = startInput.getText().toString().trim().toLowerCase(Locale.getDefault());
        String endQuery = endInput.getText().toString().trim().toLowerCase(Locale.getDefault());

        List<FavoriteRoute> routes = favoriteManager.loadRoutes();
        int totalMatches = 0;
        int shown = 0;

        for (FavoriteRoute route : routes) {
            if (!route.keyCity.equals(currentCity)) continue;
            if (!TextUtils.isEmpty(startQuery)
                    && (route.start == null || !route.start.toLowerCase(Locale.getDefault()).contains(startQuery))) continue;
            if (!TextUtils.isEmpty(endQuery)
                    && (route.end == null || !route.end.toLowerCase(Locale.getDefault()).contains(endQuery))) continue;

            totalMatches++;
            if (shown >= 3) continue;
            shown++;

            // 收藏用浅主题色星标胶囊，和下面「附近站点」的灰块区分开：
            // 这两个区块语义不同（自己存的常用路线 vs 定位给的候选项），长得一样容易点错。
            View card = getLayoutInflater().inflate(R.layout.item_favorite_chip, favoriteContainer, false);
            TextView tvInfo = card.findViewById(R.id.tvFavoriteInfo);
            String display = TextUtils.isEmpty(route.label)
                    ? (route.start + " → " + route.end)
                    : route.label + "（" + route.start + " → " + route.end + "）";
            tvInfo.setText(display);

            card.setOnClickListener(v -> {
                startInput.setText(route.start);
                endInput.setText(route.end);
                performSingleQuery(getEffectiveWeight());
            });
            tvInfo.setOnClickListener(v -> {
                startInput.setText(route.start);
                endInput.setText(route.end);
                performSingleQuery(getEffectiveWeight());
            });

            View.OnLongClickListener longClick = (v -> {
                String[] options = {"修改路线", "删除路线"};
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("操作")
                        .setItems(options, (dialog, which) -> {
                            if (which == 0) showEditRouteDialog(route);
                            else {
                                new AlertDialog.Builder(MainActivity.this)
                                        .setTitle("删除常用路线")
                                        .setMessage("确定删除 \"" + display + "\" 吗？")
                                        .setPositiveButton("删除", (d, w) -> {
                                            List<FavoriteRoute> all = favoriteManager.loadRoutes();
                                            all.removeIf(r -> r.start.equals(route.start) && r.end.equals(route.end) && r.keyCity.equals(route.keyCity));
                                            favoriteManager.saveRoutes(all);
                                            updateFavoriteCards();
                                            Toast.makeText(MainActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                                        })
                                        .setNegativeButton("取消", null)
                                        .show();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            });
            card.setOnLongClickListener(longClick);
            tvInfo.setOnLongClickListener(longClick);

            favoriteContainer.addView(card);
        }

        favoriteView.setVisibility(totalMatches > 0 ? View.VISIBLE : View.GONE);
    }

    /**
     * 显示编辑路线对话框。
     *
     * @param route 路线 参数
     */
    @SuppressLint("SetTextI18n")
    private void showEditRouteDialog(FavoriteRoute route) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dpToPx(16), dpToPx(16), dpToPx(16), dpToPx(16));

        TextView hint = new TextView(this);
        hint.setText("修改路线：" + route.start + " → " + route.end);
        hint.setTextSize(14);
        hint.setTextColor(getResources().getColor(R.color.qq_muted));
        hint.setPadding(0, 0, 0, dpToPx(12));
        layout.addView(hint);

        if (!TextUtils.isEmpty(route.label)) {
            TextView labelHint = new TextView(this);
            labelHint.setText("当前标签：" + route.label);
            labelHint.setTextSize(12);
            labelHint.setTextColor(getResources().getColor(R.color.qq_muted));
            labelHint.setPadding(0, 0, 0, dpToPx(8));
            layout.addView(labelHint);
        }

        LinearLayout startLayout = createLabeledInput("起点", route.start);
        layout.addView(startLayout);

        LinearLayout endLayout = createLabeledInput("终点", route.end);
        layout.addView(endLayout);

        LinearLayout labelLayout = createLabeledInput("标签", route.label);
        layout.addView(labelLayout);

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("修改常用路线");
        builder.setView(layout);
        builder.setPositiveButton("保存", (dialog, which) -> {
            EditText etStart = (EditText) startLayout.getChildAt(1);
            EditText etEnd = (EditText) endLayout.getChildAt(1);
            EditText etLabel = (EditText) labelLayout.getChildAt(1);
            String newStart = etStart.getText().toString().trim();
            String newEnd = etEnd.getText().toString().trim();
            String newLabel = etLabel.getText().toString().trim();

            if (newStart.isEmpty() || newEnd.isEmpty()) {
                Toast.makeText(MainActivity.this, "起点和终点不能为空", Toast.LENGTH_SHORT).show();
                return;
            }
            if (newLabel.isEmpty()) {
                newLabel = newStart + "→" + newEnd;
            }

            List<FavoriteRoute> all = favoriteManager.loadRoutes();
            for (FavoriteRoute r : all) {
                if (!r.start.equals(route.start) || !r.end.equals(route.end) || !r.keyCity.equals(route.keyCity)) {
                    if (r.keyCity.equals(route.keyCity) && r.label.equalsIgnoreCase(newLabel)) {
                        Toast.makeText(MainActivity.this, "标签 \"" + newLabel + "\" 已存在，请更换", Toast.LENGTH_SHORT).show();
                        return;
                    }
                }
            }

            FavoriteRoute updated = new FavoriteRoute(route.keyCity, newStart, newEnd, newLabel);
            all.removeIf(r -> r.start.equals(route.start) && r.end.equals(route.end) && r.keyCity.equals(route.keyCity));
            all.add(updated);
            favoriteManager.saveRoutes(all);
            updateFavoriteCards();
            Toast.makeText(MainActivity.this, "已更新", Toast.LENGTH_SHORT).show();
        });
        builder.setNegativeButton("取消", null);
        builder.show();
    }

    /**
     * 创建labeled输入。
     *
     * @param labelText 标签文本 参数
     * @param defaultValue 默认value 参数
     * @return LinearLayout 实例
     */
    @SuppressLint("SetTextI18n")
    private LinearLayout createLabeledInput(String labelText, String defaultValue) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dpToPx(4), 0, dpToPx(4));
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText(labelText + "：");
        label.setTextSize(14);
        label.setTextColor(getResources().getColor(R.color.qq_text));
        label.setWidth(dpToPx(60));
        label.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        label.setPadding(0, 0, dpToPx(8), 0);
        row.addView(label);

        EditText editText = new EditText(this);
        editText.setText(defaultValue != null ? defaultValue : "");
        editText.setHint("请输入" + labelText);
        editText.setSingleLine(true);
        editText.setLayoutParams(new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1.0f
        ));
        row.addView(editText);

        return row;
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param dp dp 值
     * @return 计算得到的整数值
     */
    private int dpToPx(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------- 地图文件选择 ----------

    /**
     * 显示地图文件菜单。
     */
    @SuppressLint("SetTextI18n")
    private void showMapFileMenu() {
        showFileChooserDialog();
    }

    /** 关于作者：已改成独立页面 AboutActivity，外链逻辑也一并搬过去。 */
    private void showAboutAuthorDialog() {
        hideKeyboard();
        startActivity(new Intent(this, AboutActivity.class));
    }

    /**
     * 显示文件chooser对话框。
     */
    private void showFileChooserDialog() {
        List<MapFileInfo> allMaps = DataLoader.getAvailableMaps(this);
        if (allMaps.isEmpty()) {
            Toast.makeText(this, "没有可用地图，请导入外部文件", Toast.LENGTH_SHORT).show();
            openExternalFilePicker();
            return;
        }

        clearPath();

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("选择地铁地图");
        String[] displayItems = new String[allMaps.size()];
        for (int i = 0; i < allMaps.size(); i++) {
            MapFileInfo info = allMaps.get(i);
            String source = info.isInternal ? "已保存" : "内置";
            displayItems[i] = "[" + source + "] " + info.fileName.replace(".json", "");
        }

        builder.setItems(displayItems, (dialog, which) -> {
            String fileName = allMaps.get(which).fileName;
            boolean success = DataLoader.loadMapByName(this, fileName);
            if (success) {
                DataCache cache = DataCache.getInstance();
                clearResults();
                loadNearbyStations();
                buildMetroGraph();
                Toast.makeText(this, "已加载" + cache.getKeyCity() + "地铁，共" + allStations.size() + "个站点", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "地铁数据加载失败", Toast.LENGTH_LONG).show();
            }
        });

        builder.setNegativeButton("管理文件", (dialog, which) -> startActivity(new Intent(MainActivity.this, MapManageActivity.class)));
        builder.setPositiveButton("取消", null);
        builder.show();
    }

    /**
     * 打开external文件picker。
     */
    private void openExternalFilePicker() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "application/octet-stream"});
        try {
            startActivityForResult(intent, REQUEST_CODE_OPEN_FILE);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "未找到文件管理器", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- 工具方法 ----------

    /**
     * 统一启用或禁用交互控件，避免数据未就绪时误操作。
     *
     * @param enabled 是否启用
     */
    private void enableUI(boolean enabled) {
        startInput.setEnabled(enabled);
        endInput.setEnabled(enabled);
        swapBtn.setEnabled(enabled);
        timeMinButton.setEnabled(enabled);
        transferMinButton.setEnabled(enabled);
        crowdMinButton.setEnabled(enabled);
        showMapBtn.setEnabled(enabled);
        shortestDistanceButton.setEnabled(enabled);
        cheapRouteButton.setEnabled(enabled);
        customWeightButton.setEnabled(enabled);
        randomBtn.setEnabled(enabled);
    }

    /**
     * 清空查询结果与相关 UI。
     */
    private void clearResults() {
        startInput.setText("");
        endInput.setText("");
        summaryText.setText("数据已加载，请选择站点查询。");
        if (routeSegmentContainer != null) {
            routeSegmentContainer.removeAllViews();
            routeSegmentContainer.setVisibility(View.GONE);
        }
    }

    /**
     * 隐藏软键盘。
     */
    private void hideKeyboard() {
        GraphicsViewUtils.hideKeyboard(this, getCurrentFocus());
        startInput.clearFocus();
        endInput.clearFocus();
    }

    /**
     * 显示站点along区间。
     */
    private void showStationsAlongSegment() {
        Intent intent = new Intent(this, RouteDetailActivity.class);
        String start = startInput.getText().toString().trim();
        String end = endInput.getText().toString().trim();
        if (!TextUtils.isEmpty(start)) intent.putExtra("start_station", start);
        if (!TextUtils.isEmpty(end)) intent.putExtra("end_station", end);
        intent.putStringArrayListExtra(RouteDetailActivity.EXTRA_PATH, new ArrayList<>(searchPath));
        startActivity(intent);
    }

    // ---------- 内部数据类 ----------

    /**
     * 查询结果数据。
     */
    public static class QueryResultData {
        final PathResult result;
        final double distance;
        final double time;
        final int stationCount;
        final List<RouteSegment> segments;
        final String routeText;
        final SearchWeight weight;
        final String start;
        final String end;
        final boolean showSuggestion;

        public QueryResultData(PathResult result, double distance, double time, int stationCount,
                        List<RouteSegment> segments, String routeText, SearchWeight weight,
                        String start, String end, boolean showSuggestion) {
            this.result = result;
            this.distance = distance;
            this.time = time;
            this.stationCount = stationCount;
            this.segments = segments;
            this.routeText = routeText;
            this.weight = weight;
            this.start = start;
            this.end = end;
            this.showSuggestion = showSuggestion;
        }
    }
}
