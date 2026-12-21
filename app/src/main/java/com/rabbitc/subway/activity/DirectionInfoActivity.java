package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.rabbitc.subway.R;
import com.rabbitc.subway.data.parse.CrowdRule;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DisplayItem;
import com.rabbitc.subway.data.LineDirection;
import com.rabbitc.subway.data.parse.OpenTimeRule;
import com.rabbitc.subway.data.parse.SpeedLimit;
import com.rabbitc.subway.data.TransferLineInfo;
import com.rabbitc.subway.data.parse.HeadwayRule;
import com.rabbitc.subway.data.parse.VirtualTransfer;
import com.rabbitc.subway.data.json.Direction;
import com.rabbitc.subway.data.json.DirectionStation;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.data.json.Station;
import com.rabbitc.subway.data.json.StationLine;
import com.rabbitc.subway.listener.OnStationActionListener;
import com.rabbitc.subway.utils.FutureMode;
import com.rabbitc.subway.utils.DayOfWeekUtils;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.GraphicsViewUtils;
import com.rabbitc.subway.utils.LineTagUtils;
import com.rabbitc.subway.utils.StationUtils;
import com.rabbitc.subway.utils.TextMatchUtils;
import com.rabbitc.subway.utils.WidgetUtils;
import com.rabbitc.subway.view.LineMapView;
import com.rabbitc.subway.widget.DragTipView;
import com.rabbitc.subway.widget.FlowLayout;
import com.rabbitc.subway.widget.StartEndBar;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 展示某条线路的详细信息，包括基本信息、标签、站点列表及换乘信息，
 * 并内置线路示意图（LineMapView）。
 */
public class DirectionInfoActivity extends BaseActivity {

    // ---------- 常量 ----------
    public static final String EXTRA_LINE_ID = "line_id";
    private static final int REQUEST_LINE_DETAIL = 200;

    // ---------- 视图控件 ----------
    private TextView tvLineName, tvCity, tvFormation, tvOpenYear, tvMaxSpeed, tvOpenTimes,
            tvPower, tvBrake, tvSpeedLimits, tvVirtualTransfer, tvCurrentCrowd, tvMaxCrowd, tvMinCrowd,
            tvCurrentHeadway, tvMaxHeadway, tvMinHeadway, tvShortTurnCount;
    private TextView tvCurrentLength, tvFutureLength;
    private TextView tvCurrentDirection, tvDirectionStationCount, tvStationSampleCount;
    private ListView listViewStations;
    private FrameLayout mapContainer;
    private ViewGroup lineTagsContainer;
    private LinearLayout tvLink;
    private View directionSelectorCard;
    private FlowLayout directionChipContainer;
    private int selectedDirectionIndex = 0;

    // ---------- 数据 ----------
    private String selectedLineId;
    private String selectedLineDisplayName;
    private String startStation;
    private String endStation;
    private final Set<String> fastStations = new HashSet<>();
    private int mLineColor; // 存放线路颜色，供后台线程计算使用
    /** 环线基准方向：反方向展示时直接反转它的站序，避免有些线路数据没反转。 */
    private String mLoopBaseDirId;
    private List<DirectionStation> mLoopBaseStations;
    private LineMapView lineMapView;
    private StartEndBar startEndBar;
    private DragTipView tipBubble;

    /** 站名 → 当前时间轴下停靠该站的线路 ID；换乘标签用它做时间轴过滤。 */
    private Map<String, Set<String>> stationVisibleLines;
    /** 上面那张索引是按哪个时间轴算的，模式切换后要重建。 */
    private boolean stationVisibleLinesFutureMode;

    // ---------- 生命周期 ----------

    /**
     * 数据就绪后加载并展示线路详细信息。
     *
     * <p>依次执行以下步骤：
     * <ol>
     *   <li>初始化视图和起终点显示</li>
     *   <li>在主线程极速渲染线路头部基本信息（名称、城市、编组、开通时间等）</li>
     *   <li>后台计算复杂的站点列表、运营时间、发车间隔、拥挤度、技术参数、限速区间和虚拟换乘</li>
     *   <li>根据计算结果刷新 UI 并绘制线路示意图</li>
     * </ol>
     *
     * @param savedInstanceState 保存的实例状态
     */
    @Override
    protected void onDataReady(Bundle savedInstanceState) {
        setContentView(R.layout.activity_direction_info);

        startStation = getIntent().getStringExtra("start_station");
        endStation = getIntent().getStringExtra("end_station");

        initViews();
        updateStartEndDisplay();

        selectedLineId = getIntent().getStringExtra(EXTRA_LINE_ID);
        if (selectedLineId == null) {
            Toast.makeText(this, "未指定线路", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        DataCache cache = DataCache.getInstance();
        if (!cache.isCacheValid()) {
            Toast.makeText(this, "数据未加载", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        try {
            // 1. 主线程极速渲染头部信息
            loadBasicLineInfo();

            // 2. 执行复杂的列表构建与规则计算
            LoadResult result = buildComplexDisplayListInBackground();
            applyResultToUI(result);
            setupMap();
        } catch (Exception e) {
            Log.e("ERROR", "加载地铁数据失败", e);
            Toast.makeText(this, "数据加载失败，请检查文件格式", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    // ---------- 初始化视图 ----------
    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        tvLineName = findViewById(R.id.tvLineName);
        tvCity = findViewById(R.id.tvCity);
        tvFormation = findViewById(R.id.tvFormation);
        tvOpenYear = findViewById(R.id.tvOpenYear);
        tvLink = findViewById(R.id.tvLink);
        tvFutureLength = findViewById(R.id.tvFutureLength);
        tvCurrentLength = findViewById(R.id.tvCurrentLength);
        listViewStations = findViewById(R.id.listViewStations);
        tvMaxSpeed = findViewById(R.id.tvMaxSpeed);
        tvShortTurnCount = findViewById(R.id.tvShortTurnCount);
        mapContainer = findViewById(R.id.mapContainer);
        lineTagsContainer = findViewById(R.id.lineTagsContainer);
        tvOpenTimes = findViewById(R.id.tvOpenTimes);
        tvPower = findViewById(R.id.tvPower);
        tvBrake = findViewById(R.id.tvBrake);
        tvSpeedLimits = findViewById(R.id.tvSpeedLimits);
        tvVirtualTransfer = findViewById(R.id.tvVirtualTransfer);
        tvCurrentCrowd = findViewById(R.id.tvCurrentCrowd);
        tvMaxCrowd = findViewById(R.id.tvMaxCrowd);
        tvMinCrowd = findViewById(R.id.tvMinCrowd);
        tvCurrentHeadway = findViewById(R.id.tvCurrentHeadway);
        tvMaxHeadway = findViewById(R.id.tvMaxHeadway);
        tvMinHeadway = findViewById(R.id.tvMinHeadway);
        startEndBar = findViewById(R.id.startEndBar);
        startEndBar.setOnStartEndClickListener(this::finish);
        // 起终点行取消，改为可拖动的悬浮 Tip；点击浮球时 Toast 提示起终点
        tipBubble = findViewById(R.id.tipBubble);
        tipBubble.setOnTipClickListener(this::showStartEndTip);
        directionSelectorCard = findViewById(R.id.directionSelectorCard);
        directionChipContainer = findViewById(R.id.directionChipContainer);

        // 设计稿 09 新增：方向级信息与瓷片容器
        tvCurrentDirection = findViewById(R.id.tvCurrentDirection);
        tvDirectionStationCount = findViewById(R.id.tvDirectionStationCount);
        tvStationSampleCount = findViewById(R.id.tvStationSampleCount);
    }

    /**
     * 更新路线起终点显示。
     */
    private void updateStartEndDisplay() {
        // 起终点不再占标题栏下面一整行，只由可拖动的悬浮 Tip 承载：
        // 两端都没设置时连悬浮球也不显示；设置了任一端才浮出来。
        boolean hasAny = startStation != null || endStation != null;
        tipBubble.setVisibility(hasAny ? View.VISIBLE : View.GONE);
    }

    /** 点击悬浮球时的 Toast：起点 / 终点（哪端没设置就不提哪端）。 */
    private void showStartEndTip() {
        String message;
        if (startStation != null && endStation != null) {
            message = startStation + " → " + endStation;
        } else if (startStation != null) {
            message = "起点：" + startStation;
        } else if (endStation != null) {
            message = "终点：" + endStation;
        } else {
            message = "尚未设置起终点";
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    // ========== 1. 仅做基础信息展示（在主线程执行） ==========
    /**
     * 加载basic线路信息。
     */
    @SuppressLint({"SetTextI18n", "DefaultLocale"})
    private void loadBasicLineInfo() {
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        if (metroData == null) return;
        Map<String, Line> linesObj = metroData.lines;
        if (linesObj == null || !linesObj.containsKey(selectedLineId)) return;

        Line lineInfo = linesObj.get(selectedLineId);
        String keyCity = cache.getKeyCity();

        String baseName = TextMatchUtils.cleanLineDisplayName(
                lineInfo.name != null ? lineInfo.name : selectedLineId);
        // ⚠️ 默认城市的线路 city 字段是空串（不是 null），必须把空串也回退到 keyCity，
        // 否则「所属城市」瓷片显示空白、线路名也看不出归属（用户反馈：广州地铁本城线路不显示城市）
        String city = (lineInfo.city != null && !lineInfo.city.isEmpty())
                ? lineInfo.city : keyCity;
        String formation = lineInfo.formation != null && !lineInfo.formation.isEmpty()
                ? String.join(" / ", lineInfo.formation) : "未知";
        int openYearInt = lineInfo.openYear;
        String openYear = openYearInt > 0 ? String.valueOf(openYearInt) : "未知";
        int maxSpeed = lineInfo.maxspeed;

        // 线路名一律带城市前缀：默认城市线路也要能看出归属（如「上海2号线」「佛山广佛线」），
        // 只有 city.equals(keyCity) 时才不加前缀的老写法会让本城线路看起来没有所属城市
        String displayBase = baseName;
        if (city != null && !city.isEmpty() && !baseName.contains(city)) {
            displayBase = city + baseName;
        }
        selectedLineDisplayName = displayBase;
        String colorStr = lineInfo.color != null ? lineInfo.color : "#999999";
        if (!colorStr.startsWith("#")) colorStr = "#" + colorStr;
        mLineColor = Color.parseColor(colorStr);

        // 设计稿 09 的瓷片只显示「值」，标签由 XML 定义，Java 不再拼「标签：」前缀
        tvLineName.setText(selectedLineDisplayName);
        tvCity.setText(city);
        tvFormation.setText(formation);
        tvOpenYear.setText(openYear);
        tvMaxSpeed.setText(maxSpeed > 0 ? maxSpeed + " km/h" : "未知");

        // 计算小交路数量：按当前时间轴可见的方向统计（未来模式下支线撤销的线路不再算交路）
        Set<Set<String>> shortTurnSets = LineTagUtils.shortTurnStationSets(
                LineTagUtils.visibleDirections(lineInfo));
        tvShortTurnCount.setText(shortTurnSets.size() > 0 ? shortTurnSets.size() + " 条" : "无");

        setupTagsAndLink(lineInfo, cache, baseName);

        Double curLen = cache.getLineTotalLengthMapWithoutFuture().get(selectedLineId);
        Double futureLen = cache.getLineTotalLengthMap() != null
                ? cache.getLineTotalLengthMap().get(selectedLineId) : null;
        boolean futureMode = FutureMode.isEnabled();

        // 「线路总长度」永远跟随当前时间轴：现在模式给现在的里程，未来模式给未来（含撤销）的里程。
        double shownLen = futureMode
                ? (futureLen != null ? futureLen : 0.0)
                : (curLen != null ? curLen : 0.0);
        tvCurrentLength.setText(shownLen > 1e-3
                ? String.format(Locale.getDefault(), "%.1f km", shownLen) : "—");

        // 「未来长度」：未来口径和现在口径不同才有意义。变长、变短都算变化
        // （广州 3 号线支线撤销后是变短），完全一致才写「暂无规划」。
        boolean lengthChanged = curLen != null && futureLen != null
                && Math.abs(futureLen - curLen) > 1e-3;
        if (lengthChanged) {
            // 「未来长度」瓷片始终占位，保持 2 列网格完整
            tvFutureLength.setText(String.format(Locale.getDefault(), "%.1f km", futureLen));
        } else {
            tvFutureLength.setText("暂无规划");
        }
    }


    // ==================== 2. 结果包装类 ====================
    /**
     * 加载结果。
     */
    private static class LoadResult {
        List<DisplayItem> displayList;
        /** 每个方向单独渲染好的站点列表（已附加换乘信息），供方向选择器切换。 */
        List<List<DisplayItem>> directionDisplayLists;
        /** 方向标签，用于方向选择胶囊；终点相同时用起点区分。 */
        List<String> directionLabels;
        /** 简短方向名（如「开往 番禺广场」），用于方向信息卡的「当前方向」瓷片。 */
        List<String> directionCurrentLabels;
        String openTimeStr;
        String currentHeadwayStr, maxHeadwayStr, minHeadwayStr;
        String currentCrowdStr, maxCrowdStr, minCrowdStr;
        String powerStr, brakeStr, speedLimitsStr, virtualTransferStr;
    }

    // ==================== 3. 后台复杂计算 ====================
    /**
     * 构建complex展示列表在background。
     *
     * @return LoadResult 实例
     */
    private LoadResult buildComplexDisplayListInBackground() {
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        Map<String, Line> linesObj = metroData.lines;
        String keyCity = cache.getKeyCity();
        Line lineInfo = linesObj.get(selectedLineId);
        List<Direction> directions = lineInfo.direction != null ? lineInfo.direction : Collections.emptyList();
        boolean isLoop = Boolean.TRUE.equals(cache.getHasLoopMap().get(selectedLineId));

        // 收集快车站
        fastStations.clear();
        for (Direction dir : directions) {
            if (dir.isFast && dir.station != null) {
                for (DirectionStation ds : dir.station) {
                    if (ds.name != null) fastStations.add(ds.name);
                }
            }
        }

        List<Direction> mainDirs = filterDirections(directions, isLoop);
        // 方向胶囊要展示每一个实际方向（如「开往 罗湖」「开往 机场东」），
        // 不再把逆序/同站集方向视为重复而删掉。总览列表仍用上面的 mainDirs，
        // 避免同一批站点在总览里重复出现两次。
        List<Direction> chipDirs = new ArrayList<>();
        boolean futureMode = FutureMode.isEnabled();
        for (Direction dir : directions) {
            if (dir.isFast) continue;
            // 未来模式下不显示将撤销的方向（如广州 3 号线支线/天河客运站）；
            // 现在模式下方向正常显示。
            if (dir.isFutureRemoved && futureMode) continue;
            // 现在模式不显示未来方向（规划方向只属于未来时间轴）。
            if (dir.isFuture && !futureMode) continue;
            chipDirs.add(dir);
        }
        // 整条线都还是规划线路时，filterDirections 会兜底返回规划方向，这里保持一致。
        if (chipDirs.isEmpty()) chipDirs = mainDirs;

        LoadResult result = new LoadResult();
        result.displayList = buildDisplayList(mainDirs, mLineColor);
        attachTransferInfo(result.displayList, cache.getStationIndex(), linesObj, keyCity);

        // 环线基准方向：取第一个可见环线方向，另一个方向展示时反转它
        mLoopBaseDirId = null;
        mLoopBaseStations = null;
        for (Direction d : mainDirs) {
            if (Boolean.TRUE.equals(d.isLoop) && !d.isFuture && d.station != null) {
                mLoopBaseDirId = d.id;
                mLoopBaseStations = d.station;
                break;
            }
        }

        // 每个方向单独渲染一份站点列表，供方向选择器切换（含规划方向）
        result.directionDisplayLists = new ArrayList<>();
        result.directionLabels = new ArrayList<>();
        result.directionCurrentLabels = new ArrayList<>();
        List<String> shortLabels = new ArrayList<>();
        List<String> origins = new ArrayList<>();
        List<Boolean> futureFlags = new ArrayList<>();
        for (Direction dir : chipDirs) {
            List<DisplayItem> perDir = buildDisplayList(Collections.singletonList(dir), mLineColor);
            attachTransferInfo(perDir, cache.getStationIndex(), linesObj, keyCity);
            result.directionDisplayLists.add(perDir);
            String terminal = effectiveDirectionTerminal(dir, selectedLineId);
            String origin = dir.start != null ? dir.start : "";
            String shortLabel;
            if (Boolean.TRUE.equals(dir.isLoop)) {
                boolean cw = mLoopBaseStations != null
                        ? isLoopClockwise(mLoopBaseStations)
                        : isLoopClockwise(dir.station);
                if (mLoopBaseDirId != null && !mLoopBaseDirId.equals(dir.id)) cw = !cw;
                shortLabel = cw ? "内环" : "外环";
            } else {
                shortLabel = "开往 " + terminal;
            }
            shortLabels.add(shortLabel);
            origins.add(origin);
            futureFlags.add(Boolean.TRUE.equals(dir.isFuture));
            result.directionCurrentLabels.add(shortLabel);
        }
        // 设计稿的「主线 · 开往 X / 支线 · 开往 Y」：终点相同的方向用起点前缀区分
        for (int i = 0; i < shortLabels.size(); i++) {
            String label = shortLabels.get(i);
            int sameTerminal = 0;
            for (String other : shortLabels) if (other.equals(label)) sameTerminal++;
            if (sameTerminal > 1 && !origins.get(i).isEmpty()) {
                label = "经 " + origins.get(i) + " · " + label;
            }
            result.directionLabels.add(label);
        }

        // ====== 计算时间、发车间隔、拥挤度、基础参数 ======
        String currentTime = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        int currentDay = DayOfWeekUtils.today();

        // 1. 运营时间
        //    线路专属记录优先，其次才用 line_id 为空的全局兜底记录。
        //    （原实现按数组顺序遍历、命中即 break，全局记录排在前时会把线路自己的时间盖掉）
        List<OpenTimeRule> openTimes = cache.getOpenTimes();
        String openTimeStr = "未知";
        String opStart = null, opEnd = null;
        OpenTimeRule lineRule = null;
        OpenTimeRule globalRule = null;
        if (openTimes != null) {
            for (OpenTimeRule rule : openTimes) {
                if (rule.lineId != null && rule.lineId.equals(selectedLineId)) {
                    lineRule = rule;
                    break;
                }
                if (rule.lineId == null && globalRule == null) {
                    globalRule = rule;
                }
            }
        }
        OpenTimeRule chosen = lineRule != null ? lineRule : globalRule;
        if (chosen != null) {
            openTimeStr = chosen.startTime + " - " + chosen.endTime;
            opStart = chosen.startTime;
            opEnd = chosen.endTime;
        }
        // 瓷片只显示值；标签已在 XML 中定义
        result.openTimeStr = openTimeStr;

        // 2. 发车间隔
        List<HeadwayRule> headwayRules = cache.getHeadwayRules();
        int currentMinInterval = -1, currentMaxInterval = -1;
        int globalMinInterval = -1, globalMaxInterval = -1;

        if (headwayRules != null) {
            List<HeadwayRule> lineRules = new ArrayList<>();
            for (HeadwayRule rule : headwayRules) {
                if (rule.lineId != null && rule.lineId.equals(selectedLineId)) {
                    if (opStart != null && opEnd != null) {
                        // 取「与运营时段有重叠」的规则，而不是「完全落在运营时段内」。
                        // 后者会把跨运营窗口的规则整条丢掉：磁浮线首班 06:45，而它的
                        // 发车间隔规则从 06:00 开始，用包含判断过滤后一条都不剩，界面就显示「无数据」。
                        if (rule.startTime != null && rule.endTime != null
                                && rule.endTime.compareTo(opStart) >= 0
                                && rule.startTime.compareTo(opEnd) <= 0) {
                            lineRules.add(rule);
                        }
                    } else {
                        lineRules.add(rule);
                    }
                }
            }

            if (!lineRules.isEmpty()) {
                globalMinInterval = Collections.min(lineRules, Comparator.comparingInt(r -> r.intervalSeconds)).intervalSeconds;
                globalMaxInterval = Collections.max(lineRules, Comparator.comparingInt(r -> r.intervalSeconds)).intervalSeconds;

                boolean inOperation = false;
                if (opStart != null && opEnd != null) {
                    inOperation = isTimeInRange(currentTime, opStart, opEnd);
                } else {
                    inOperation = true;
                }

                if (inOperation) {
                    for (HeadwayRule rule : lineRules) {
                        if (DayOfWeekUtils.matches(rule.days, currentDay) &&
                                isTimeInRange(currentTime, rule.startTime, rule.endTime)) {
                            if (currentMinInterval == -1 || rule.intervalSeconds < currentMinInterval)
                                currentMinInterval = rule.intervalSeconds;
                            if (currentMaxInterval == -1 || rule.intervalSeconds > currentMaxInterval)
                                currentMaxInterval = rule.intervalSeconds;
                        }
                    }
                    if (currentMinInterval == -1) {
                        currentMinInterval = globalMinInterval;
                        currentMaxInterval = globalMaxInterval;
                    }
                } else {
                    currentMinInterval = -1;
                    currentMaxInterval = -1;
                }
            }
        }

        // 发车间隔按设计稿显示为「X 分 Y 秒」
        result.currentHeadwayStr = formatInterval(currentMinInterval);
        result.maxHeadwayStr = formatInterval(globalMaxInterval);
        result.minHeadwayStr = formatInterval(globalMinInterval);

        // 拥挤规则提供行程时间修正系数。线路级页面取当前命中方向中的最高值。
        boolean inOperation = opStart == null || opEnd == null
                || isTimeInRange(currentTime, opStart, opEnd);
        List<CrowdRule> crowdRules = cache.getCrowdRules();
        double currentFactor = -1;
        double maxFactor = -1;
        double minFactor = Double.POSITIVE_INFINITY;
        if (crowdRules != null) {
            String directionPrefix = selectedLineId + "|";
            for (CrowdRule rule : crowdRules) {
                if (rule.directionKey == null || !rule.directionKey.startsWith(directionPrefix)
                        || !Double.isFinite(rule.factor) || rule.factor <= 0) {
                    continue;
                }
                maxFactor = Math.max(maxFactor, rule.factor);
                minFactor = Math.min(minFactor, rule.factor);
                if (inOperation && DayOfWeekUtils.matches(rule.days, currentDay)
                        && isTimeInRange(currentTime, rule.startTime, rule.endTime)) {
                    currentFactor = Math.max(currentFactor, rule.factor);
                }
            }
        }

        result.currentCrowdStr = !inOperation ? "非运营时段" : formatCrowdFactor(currentFactor);
        result.maxCrowdStr = formatCrowdFactor(maxFactor);
        result.minCrowdStr = formatCrowdFactor(minFactor);

        // 4. 技术参数
        Double power = cache.getLinePowerKwMap().get(selectedLineId);
        Double brake = cache.getLineBrakeMap().get(selectedLineId);
        int powerVal = (power != null && power > 0) ? power.intValue() : 2000;
        double brakeVal = (brake != null && brake > 0) ? brake : 0.85;
        result.powerStr = String.format(Locale.getDefault(), "%,d kW", powerVal);
        result.brakeStr = String.format(Locale.getDefault(), "%.1f m/s²", brakeVal);

        // 5. 限速区间
        List<SpeedLimit> speedLimits = cache.getSpeedLimits();
        StringBuilder limitsSb = new StringBuilder();
        if (speedLimits != null) {
            for (SpeedLimit sl : speedLimits) {
                if (sl.directionKey != null && sl.directionKey.startsWith(selectedLineId + "|")) {
                    limitsSb.append(sl.fromStation).append(" → ").append(sl.toStation)
                            .append(" ").append(sl.speedKmh).append(" km/h；");
                }
            }
        }
        result.speedLimitsStr = limitsSb.length() > 0 ? limitsSb.toString() : "无";

        // 6. 虚拟换乘
        //    只看当前模式下真正展示的方向的站点：原来把全网络所有方向的站点都塞进 lineStations，
        //    于是任何一条虚拟换乘都会挂在每条线路上——广州 22 号线会显示「建设六马路 ↔ 淘金」，
        //    而这两个站都不在 22 号线上。现在直接用 mainDirs（已按现/未来模式过滤），
        //    屏幕上画出来的线路和这里统计的站点就是同一批。
        List<VirtualTransfer> virtualTransfers = cache.getVirtualTransfers();
        StringBuilder virtualSb = new StringBuilder();
        if (virtualTransfers != null) {
            Set<String> lineStations = new HashSet<>();
            for (Direction dir : mainDirs) {
                if (dir.station == null) continue;
                for (DirectionStation ds : dir.station) {
                    if (ds.name != null) lineStations.add(ds.name);
                }
            }
            for (VirtualTransfer vt : virtualTransfers) {
                if (lineStations.contains(vt.stationA) || lineStations.contains(vt.stationB)) {
                    virtualSb.append(vt.stationA).append(" ↔ ").append(vt.stationB)
                            .append(" (").append(vt.timeMinutes).append("分钟)");
                    if (vt.securityCheck) virtualSb.append(" 需安检");
                    virtualSb.append("; ");
                }
            }
        }
        result.virtualTransferStr = virtualSb.length() > 0 ? virtualSb.toString() : "无";

        return result;
    }

    /** 把秒数格式化为设计稿的「X 分 Y 秒」。 */
    private String formatInterval(int seconds) {
        if (seconds < 0) return "无数据";
        return String.format(Locale.getDefault(), "%d 分 %d 秒", seconds / 60, seconds % 60);
    }

    /** dp 转 px，供代码生成的换乘标签使用。 */
    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    // ==================== 4. 切回主线程刷新全量 UI ====================
    /**
     * 把后台加载结果应用到界面。
     *
     * @param result 结果
     */
    private void applyResultToUI(LoadResult result) {
        tvOpenTimes.setText(result.openTimeStr);
        if (tvCurrentHeadway != null) {
            tvCurrentHeadway.setText(result.currentHeadwayStr);
            tvMaxHeadway.setText(result.maxHeadwayStr);
            tvMinHeadway.setText(result.minHeadwayStr);
        }
        if (tvCurrentCrowd != null) {
            tvCurrentCrowd.setText(result.currentCrowdStr);
            tvMaxCrowd.setText(result.maxCrowdStr);
            tvMinCrowd.setText(result.minCrowdStr);
        }
        tvPower.setText(result.powerStr);
        tvBrake.setText(result.brakeStr);
        tvSpeedLimits.setText(result.speedLimitsStr);
        tvVirtualTransfer.setText(result.virtualTransferStr);

        setupDirectionChips(result);
        renderStationListForDirection(result, selectedDirectionIndex);
    }

    /** 方向选择器：多于一个方向时显示胶囊切换行。 */
    private void setupDirectionChips(LoadResult result) {
        if (directionChipContainer == null) return;
        directionChipContainer.removeAllViews();
        List<String> labels = result.directionLabels;
        if (labels == null || labels.isEmpty()) {
            directionSelectorCard.setVisibility(View.GONE);
            return;
        }
        directionSelectorCard.setVisibility(View.VISIBLE);
        for (int i = 0; i < labels.size(); i++) {
            final int index = i;
            TextView chip = (TextView) getLayoutInflater()
                    .inflate(R.layout.item_direction_chip, directionChipContainer, false);
            chip.setText(labels.get(i));
            chip.setOnClickListener(v -> {
                if (selectedDirectionIndex == index) return;
                selectedDirectionIndex = index;
                refreshDirectionChips();
                renderStationListForDirection(result, index);
            });
            directionChipContainer.addView(chip);
        }
        refreshDirectionChips();
    }

    /**
     * 刷新方向切换标签。
     */
    private void refreshDirectionChips() {
        for (int i = 0; i < directionChipContainer.getChildCount(); i++) {
            View child = directionChipContainer.getChildAt(i);
            boolean selected = i == selectedDirectionIndex;
            child.setSelected(selected);
            if (child instanceof TextView) {
                ((TextView) child).setTextColor(selected
                        ? getColor(R.color.qq_blue_dark) : getColor(R.color.qq_muted));
            }
        }
    }

    /**
     * 按方向渲染站点列表。
     *
     * @param result 结果
     * @param index 索引
     */
    private void renderStationListForDirection(LoadResult result, int index) {
        List<DisplayItem> items = (result.directionDisplayLists != null
                && index >= 0 && index < result.directionDisplayLists.size())
                ? result.directionDisplayLists.get(index)
                : result.displayList;

        // 设计稿站点列表为纯紧凑行，不再插入方向标题行（线路名已在顶部卡片展示）
        List<DisplayItem> stationItems = new ArrayList<>();
        for (DisplayItem item : items) {
            if (item.type == 1) stationItems.add(item);
        }

        // 方向信息卡联动：当前方向 / 方向站点数 / 站点总数
        if (tvCurrentDirection != null) {
            List<String> shortLabels = result.directionCurrentLabels;
            List<String> labels = result.directionLabels;
            String directionText;
            if (shortLabels != null && index >= 0 && index < shortLabels.size()) {
                directionText = shortLabels.get(index);
            } else if (labels != null && index >= 0 && index < labels.size()) {
                directionText = labels.get(index);
            } else {
                directionText = "全线";
            }
            tvCurrentDirection.setText(directionText);
            tvDirectionStationCount.setText(stationItems.size() + " 个");
            tvStationSampleCount.setText(stationItems.size() + " 站");
        }

        StationLineAdapter adapter = new StationLineAdapter(stationItems, mLineColor,
                /**
                 * 响应站点action监听器。
                 *
                 * @return 处理结果
                 */
                new OnStationActionListener() {
                    /**
                     * 站点点击回调：打开站点详情。
                     *
                     * @param stationName 站点名
                     */
                    @Override
                    public void onStationClick(String stationName) {
                        if (lineMapView != null) {
                            lineMapView.highlightStation(stationName);
                        }
                    }

                    /**
                     * 站点长按回调：设置起终点。
                     *
                     * @param stationName 站点名
                     */
                    @Override
                    public void onStationLongClick(String stationName) {
                        showSetEndpointDialog(stationName);
                    }
                });
        listViewStations.setAdapter(adapter);
        // 方向切换后站点数变化，需重新撑开嵌套在 ScrollView 中的 ListView
        WidgetUtils.setListViewHeightBasedOnChildren(listViewStations);
    }

    /**
     * 格式化crowdfactor。
     *
     * @param factor factor 参数
     * @return 结果字符串
     */
    private String formatCrowdFactor(double factor) {
        if (!Double.isFinite(factor) || factor <= 0) {
            return "无数据";
        }
        return String.format(Locale.getDefault(), "%.2f×", factor);
    }

    // 辅助方法：判断当前时间是否在区间内
    /**
     * 判断时间在range是否成立。
     *
     * @param current 当前 参数
     * @param start 起点站
     * @param end 终点站
     * @return 是否满足条件
     */
    private boolean isTimeInRange(String current, String start, String end) {
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("HH:mm", Locale.getDefault());
            Date now = sdf.parse(current);
            Date s = sdf.parse(start);
            Date e = sdf.parse(end);
            return !now.before(s) && now.before(e);
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- 辅助方法：收集快车站 ----------
    /**
     * 收集快车停靠站。
     *
     * @param directions directions 参数
     */
    private void collectFastStations(List<Direction> directions) {
        fastStations.clear();
        for (Direction dir : directions) {
            if (dir.isFast) {
                if (dir.station != null) {
                    for (DirectionStation ds : dir.station) {
                        if (ds.name != null) fastStations.add(ds.name);
                    }
                }
            }
        }
    }

    // ---------- 辅助方法：设置标签和链接 ----------
    /**
     * 配置线路标签与来源链接。
     *
     * @param lineInfo 线路信息 参数
     * @param cache 缓存 参数
     * @param lineName 线路名称 参数
     */
    private void setupTagsAndLink(Line lineInfo, DataCache cache, String lineName) {
        lineTagsContainer.removeAllViews();
        List<String> tags = new ArrayList<>();

        if (Boolean.TRUE.equals(cache.getHasFutureMap().get(selectedLineId))) tags.add("含规划建设");
        if (Boolean.TRUE.equals(cache.getHasLoopMap().get(selectedLineId))) tags.add("环线");
        if (Boolean.TRUE.equals(cache.getLineHasFastMap().get(selectedLineId))) tags.add("有快车");
        if (Boolean.TRUE.equals(cache.getLineSpecialMap().get(selectedLineId))) tags.add("单独计费");

        // 「分段运营 / 有交路」必须按当前时间轴重算：数据层缓存的 lineSegmentedMap 只按「现在」的方向算，
        // 未来模式下拿它会误判（广州 12 号线未来已贯通、3 号线未来支线撤销，都不该再挂这两个标签）。
        List<Direction> visibleDirs = LineTagUtils.visibleDirections(lineInfo);
        if (LineTagUtils.isSegmented(visibleDirs)) tags.add("分段运营");
        if (LineTagUtils.hasShortTurn(visibleDirs)) tags.add("有交路");

        // 为每个标签 inflate 设计稿 .tag 软蓝胶囊（不再用代码画 GradientDrawable / 硬编码色）
        for (String tagText : tags) {
            TextView tagView = (TextView) getLayoutInflater()
                    .inflate(R.layout.item_line_tag, lineTagsContainer, false);
            tagView.setText(tagText);
            lineTagsContainer.addView(tagView);
        }

        // 没有标签就整块隐藏，不要留一个「无」占位胶囊
        lineTagsContainer.setVisibility(tags.isEmpty() ? View.GONE : View.VISIBLE);

        tvLink.removeAllViews();
        String city = TextUtils.isEmpty(lineInfo.city) ? cache.getKeyCity() : lineInfo.city;
        String query = TextUtils.isEmpty(city) || lineName.startsWith(city)
                ? lineName : city + "地铁" + lineName.replaceFirst("^地铁", "");
        List<String> sources = new ArrayList<>();
        if (lineInfo.link != null) sources.addAll(lineInfo.link);
        Uri wikipedia = Uri.parse("https://zh.wikipedia.org/w/index.php").buildUpon()
                .appendQueryParameter("search", query).build();
        Uri baidu = Uri.parse("https://baike.baidu.com/search/word").buildUpon()
                .appendQueryParameter("word", query).build();
        Uri wikiArticle = null;
        Uri baiduArticle = null;
        List<Uri> others = new ArrayList<>();
        for (String source : sources) {
            Uri uri = Uri.parse(source);
            String host = uri.getHost();
            if (host == null || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) continue;
            if (host.equals("wikipedia.org") || host.endsWith(".wikipedia.org")) {
                if (wikiArticle == null) wikiArticle = uri;
            } else if (host.equals("baike.baidu.com")) {
                if (baiduArticle == null) baiduArticle = uri;
            } else if (!others.contains(uri)) {
                others.add(uri);
            }
        }
        addResourceLink("维基百科 · 线路沿革与站序", wikiArticle != null ? wikiArticle : wikipedia);
        addResourceLink("百度百科 · 线路概况与运营资料", baiduArticle != null ? baiduArticle : baidu);
        for (Uri uri : others) addResourceLink(uri.getHost(), uri);
    }

    /**
     * 添加resourcelink。
     *
     * @param label 标签 参数
     * @param uri 地址
     */
    private void addResourceLink(String label, Uri uri) {
        View link = getLayoutInflater()
                .inflate(R.layout.item_direction_resource_link, tvLink, false);
        TextView title = link.findViewById(R.id.tvLinkTitle);
        TextView sub = link.findViewById(R.id.tvLinkSub);
        String[] parts = label.split(" · ", 2);
        title.setText(parts[0]);
        sub.setText(parts.length > 1 ? parts[1] : "点击打开资料来源");
        link.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, "找不到可打开链接的浏览器", Toast.LENGTH_SHORT).show();
            }
        });
        tvLink.addView(link);
    }

    // ---------- 辅助方法：过滤方向列表 ----------
    /**
     * 按双时间轴口径过滤方向。
     *
     * @param directions directions 参数
     * @param isLoop 是否是否环线
     * @return 结果列表
     */
    private List<Direction> filterDirections(List<Direction> directions, boolean isLoop) {
        List<Direction> raw = new ArrayList<>();
        // 未来模式下排除将撤销的方向，使总览列表与方向选择器保持一致。
        boolean futureMode = FutureMode.isEnabled();
        for (Direction dir : directions) {
            if (dir.isFast) continue;
            if (dir.isFutureRemoved && futureMode) continue;
            // 现在模式不展示、也不预览未来方向：规划方向只属于未来时间轴。
            if (dir.isFuture && !futureMode) continue;
            raw.add(dir);
        }
        // 兜底：整条线都还没开通（如广州 24 号线、北京 22 号线）时，
        // 现在模式下按定义没有任何运营方向，此时退回展示规划方向，避免详情页整页空白。
        if (raw.isEmpty()) {
            for (Direction dir : directions) {
                if (!dir.isFast) raw.add(dir);
            }
        }
        // 去除重复方向（同序、逆序、站点集合相同、子集关系）
        // 仅在同类别（运营 / 未来）内去重，避免误删跨类别方向
        List<Direction> filtered = new ArrayList<>();
        for (Direction dir : raw) {
            List<String> stationNames = extractStationNames(dir);
            boolean isDuplicate = false;
            for (Direction existing : filtered) {
                if (dir.isFuture != existing.isFuture) continue;
                List<String> existingNames = extractStationNames(existing);
                if (GraphKeyUtils.isDuplicateDirection(stationNames, existingNames, isLoop)) {
                    isDuplicate = true;
                    break;
                }
            }
            if (!isDuplicate) {
                filtered.add(dir);
            }
        }
        return filtered;
    }

    /**
     * extract站点names。
     *
     * @param dir 方向 参数
     * @return 结果列表
     */
    private List<String> extractStationNames(Direction dir) {
        List<String> names = new ArrayList<>();
        if (dir.station != null) {
            for (DirectionStation ds : dir.station) {
                if (ds.name != null) names.add(ds.name);
            }
        }
        return names;
    }

    // ---------- 构建显示列表 ----------
    /** 环线站序是否顺时针（按经纬度 shoelace，x=lon、y=lat）。 */
    private boolean isLoopClockwise(List<DirectionStation> stations) {
        if (stations == null || stations.size() < 3) return true;
        Map<String, double[]> coords = DataCache.getInstance().getStationCoords();
        double area = 0;
        for (int i = 0; i + 1 < stations.size(); i++) {
            double[] a = coords.get(stations.get(i).name);
            double[] b = coords.get(stations.get(i + 1).name);
            if (a == null || b == null) continue;
            area += a[0] * b[1] - b[0] * a[1];
        }
        return area < 0;
    }

    /**
     * 构建展示条目列表。
     *
     * @param mainDirs maindirs 参数
     * @param lineColor 线路颜色 参数
     * @return 结果列表
     */
    private List<DisplayItem> buildDisplayList(List<Direction> mainDirs, int lineColor) {
        List<DisplayItem> displayList = new ArrayList<>();

        // 获取站点坐标（用于纬度比较）
        DataCache cache = DataCache.getInstance();
        Map<String, double[]> coords = cache.getStationCoords();

        // ---- 运营中方向 ----
        int mainIndex = 1;
        int mainCount = 0;
        for (Direction dir : mainDirs) {
            if (dir.isFuture) continue;
            mainCount++;
        }
        for (Direction dir : mainDirs) {
            if (dir.station == null || dir.station.isEmpty()) continue;
            boolean isLoop = Boolean.TRUE.equals(dir.isLoop);
            boolean isFuture = dir.isFuture;
            if (isFuture) continue;
            // 未来会撤销的方向只在现在模式展示
            if (FutureMode.isEnabled() && Boolean.TRUE.equals(dir.isFutureRemoved)) continue;

            String title = buildTitle(isLoop, mainCount, mainIndex, isFuture);
            String tag = buildLineTag();
            displayList.add(new DisplayItem(title, lineColor));

            // ---- 有些线路两个方向的数据没有反转：列表起点不是 dir.start 就翻过来 ----
            boolean reverse = false;
            if (dir.station != null && !dir.station.isEmpty() && dir.start != null) {
                String first = dir.station.get(0).name;
                String last = dir.station.get(dir.station.size() - 1).name;
                reverse = !dir.start.equals(first) && dir.start.equals(last);
            }

            List<DirectionStation> orderedStations;
            if (isLoop && mLoopBaseStations != null) {
                orderedStations = new ArrayList<>(mLoopBaseStations);
                if (mLoopBaseDirId != null && !mLoopBaseDirId.equals(dir.id)) {
                    Collections.reverse(orderedStations);
                }
            } else {
                orderedStations = new ArrayList<>(dir.station);
                if (reverse) {
                    Collections.reverse(orderedStations);
                }
            }

            int index = 1;
            for (DirectionStation ds : orderedStations) {
                String name = ds.name;
                if (name == null) continue;
                displayList.add(new DisplayItem(name, "main", index++, tag));
            }
            mainIndex++;
        }

        // ---- 未来（规划）线路 ----
        int futureIndex = 1;
        int futureCount = mainDirs.size() - mainCount;
        for (Direction dir : mainDirs) {
            if (dir.station == null || dir.station.isEmpty()) continue;
            boolean isLoop = Boolean.TRUE.equals(dir.isLoop);
            boolean isFuture = dir.isFuture;
            if (!isFuture) continue;
            // 规划/在建方向只在未来模式展示，否则现在模式也会列出丽泽→机场这类方向
            if (!FutureMode.isEnabled()) continue;

            String title = buildTitle(isLoop, futureCount, futureIndex, isFuture);
            String tag = buildLineTag();
            displayList.add(new DisplayItem(title, lineColor));

            // ---- 有些线路两个方向的数据没有反转：列表起点不是 dir.start 就翻过来 ----
            boolean reverse = false;
            if (dir.station != null && !dir.station.isEmpty() && dir.start != null) {
                String first = dir.station.get(0).name;
                String last = dir.station.get(dir.station.size() - 1).name;
                reverse = !dir.start.equals(first) && dir.start.equals(last);
            }

            List<DirectionStation> orderedStations = new ArrayList<>(dir.station);
            if (reverse) {
                Collections.reverse(orderedStations);
            }

            int index = 1;
            for (DirectionStation ds : orderedStations) {
                String name = ds.name;
                if (name == null) continue;
                displayList.add(new DisplayItem(name, "main", index++, tag));
            }
            futureIndex++;
        }

        return displayList;
    }

    /**
     * 构建标题文本。
     *
     * @param isLoop 是否是否环线
     * @param total total 参数
     * @param index 索引
     * @param isFuture 是否处于未来模式
     * @return 结果字符串
     */
    private String buildTitle(boolean isLoop, int total, int index, boolean isFuture) {
        String prefix = isFuture ? "规划建设线路" : "线路";
        if (isLoop) {
            return total > 1 ? prefix + index + "（环线）" : prefix + "站点（环线）";
        } else {
            return total > 1 ? prefix + index : prefix + "站点";
        }
    }

    /**
     * 构建线路标签。
     *
     * @return 结果字符串
     */
    private String buildLineTag() {
        return selectedLineDisplayName;
    }

    /**
     * 方向页「开往 X」使用最后一个可运营站。
     * 例如深圳 13 号线数据终点是东角头，但东角头/歌剧院暂缓开通，
     * 实际应显示开往深圳湾口岸。
     */
    private String effectiveDirectionTerminal(Direction dir, String lineId) {
        if (dir == null) return null;
        List<String> names = new ArrayList<>();
        if (dir.station != null) {
            for (DirectionStation ds : dir.station) {
                if (ds != null && ds.name != null) names.add(ds.name);
            }
        }
        String rawEnd = dir.end != null ? dir.end
                : (names.isEmpty() ? null : names.get(names.size() - 1));
        for (int i = names.size() - 1; i >= 0; i--) {
            String name = names.get(i);
            String status = StationUtils.getStationLineStatus(name, lineId);
            // 这里只看原始运营状态：未来模式只是允许规划未开通区间，
            // 不应把「开往 X」改成仍未开通的数据终点。
            if (!StationUtils.isUnavailableStatus(status)) {
                return name;
            }
        }
        return rawEnd;
    }

    // ---------- 附加换乘信息 ----------
    /**
     * 取「站点 → 当前时间轴下停靠本站的线路」索引，模式变化或首次调用时重建。
     *
     * @return 站名到线路 ID 集合的映射；数据缺失时返回空表（此时不做过滤）
     */
    private Map<String, Set<String>> stationVisibleLines() {
        boolean futureMode = FutureMode.isEnabled();
        if (stationVisibleLines != null && stationVisibleLinesFutureMode == futureMode) {
            return stationVisibleLines;
        }
        stationVisibleLines = LineTagUtils.visibleLineIdsByStation(
                DataCache.getInstance().getMetroData());
        stationVisibleLinesFutureMode = futureMode;
        return stationVisibleLines;
    }

    private void attachTransferInfo(List<DisplayItem> displayList,
                                    Map<String, Station> stationsObj,
                                    Map<String, Line> linesObj,
                                    String keyCity) {
        if (stationsObj == null) return;

        // 换乘标签按当前时间轴算：现在模式不列未来才通的线路，未来模式不列已撤销的方向。
        Map<String, Set<String>> visibleLines = stationVisibleLines();

        // 为每个站点构建换乘列表
        for (DisplayItem item : displayList) {
            if (item.type != 1) continue;
            String station = item.stationName;
            Station stInfo = stationsObj.get(station);
            Map<String, TransferLineInfo> unique = new LinkedHashMap<>();
            Set<String> lineIds = new LinkedHashSet<>();
            if (stInfo != null && stInfo.lines != null) {
                for (StationLine lineEntry : stInfo.lines) {
                    if (lineEntry.id != null) lineIds.add(lineEntry.id);
                }
            }
            // 兼容旧版内置地图：站点 lines 可能为空，方向站点列表仍包含完整线路索引。
            Map<String, List<String>> directionStations = DataCache.getInstance().getDirStations();
            if (directionStations != null) {
                for (Map.Entry<String, List<String>> entry : directionStations.entrySet()) {
                    if (entry.getValue().contains(station)) {
                        lineIds.add(GraphKeyUtils.getLineIdFromDirKey(entry.getKey()));
                    }
                }
            }
            for (String lid : lineIds) {
                if (lid == null) continue;
                // 站点列表只展示可换乘的其他线路，不重复展示当前线路自身。
                // 深圳 2/8 共线这类「另一条线」仍会保留，供共线信息展示。
                if (lid.equals(selectedLineId)) continue;
                // 时间轴过滤：该线路在当前模式下必须真的停靠本站。
                // 否则广州 10 号线现在只到杨箕东，石牌桥却挂着「10号线」；
                // 未来 3 号线支线撤销后，石牌桥又反过来挂着「3号线」。
                if (!LineTagUtils.servesStation(visibleLines, station, lid)) continue;

                // 获取线路显示名和颜色
                String display = getLineDisplayName(lid, linesObj, keyCity);
                int color = getLineColor(lid, linesObj);

                String transferStatus = StationUtils.getTransferStatusForStation(station, selectedLineId, lid);
                String key = lid + "|" + display;
                if (!unique.containsKey(key)) {
                    unique.put(key, new TransferLineInfo(lid, display, color, transferStatus));
                }
            }

            List<TransferLineInfo> temp = new ArrayList<>(unique.values());
            temp.sort((a, b) -> TextMatchUtils.compareLineName(a.displayName, b.displayName));

            List<TransferLineInfo> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (TransferLineInfo info : temp) {
                if (seen.add(info.displayName)) { // add返回true表示之前没出现过
                    result.add(info);
                }
            }
            item.transfers = result;
        }
    }

    /**
     * 获取线路显示名（跨城带城市前缀）。
     *
     * @param lineId 线路id 参数
     * @param linesObj 线路obj 参数
     * @param keyCity 键城市 参数
     * @return 结果字符串
     */
    private String getLineDisplayName(String lineId, Map<String, Line> linesObj, String keyCity) {
        Line line = linesObj.get(lineId);
        if (line == null) return lineId;
        String city = line.city != null ? line.city : keyCity;
        String name = TextMatchUtils.cleanLineDisplayName(
                line.name != null ? line.name : lineId);
        String display = (city.equals(keyCity) || name.startsWith(city)) ? name : city + name;
        return display;
    }

    /**
     * 获取线路颜色（引用 QQ 色板资源）。
     *
     * @param lineId 线路id 参数
     * @param linesObj 线路obj 参数
     * @return 计算得到的整数值
     */
    private int getLineColor(String lineId, Map<String, Line> linesObj) {
        Line line = linesObj.get(lineId);
        String colorStr = line.color != null ? line.color : "#999999";
        if (!colorStr.startsWith("#")) colorStr = "#" + colorStr;
        return Color.parseColor(colorStr);
    }

    // ---------- 地图绘制 ----------
    /**
     * 初始化地图视图。
     */
    private void setupMap() {
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        if (metroData == null) return;
        Map<String, double[]> baseCoords = cache.getStationCoords();
        if (baseCoords == null) return;
        // 多线共站：本线如果登记了站台坐标（stations[].platform_coords），
        // 概览图优先用它——站点落在本线线位上，也不用为了对齐站点去拽轨道。
        Map<String, double[]> stationCoords = new HashMap<>(baseCoords);
        if (metroData.stations != null) {
            for (Station st : metroData.stations) {
                if (st == null || st.name == null) continue;
                double[] pc = null;
                if (st.platformCoords != null) {
                    pc = st.platformCoords.get(selectedLineId);
                }
                // 兼容 metro-lang 旧写法（lines[].platform_coord）
                if (pc == null && st.lines != null) {
                    for (StationLine sl : st.lines) {
                        if (sl != null && selectedLineId.equals(sl.id) && sl.platformCoord != null) {
                            pc = new double[]{sl.platformCoord.lon, sl.platformCoord.lat};
                            break;
                        }
                    }
                }
                if (pc != null && pc.length >= 2) {
                    stationCoords.put(st.name, new double[]{pc[0], pc[1]});
                }
            }
        }

        Map<String, Line> linesObj = metroData.lines;
        if (linesObj == null) return;
        Line lineInfo = linesObj.get(selectedLineId);
        if (lineInfo == null) return;

        String colorStr = lineInfo.color != null ? lineInfo.color : "#999999";
        if (!colorStr.startsWith("#")) colorStr = "#" + colorStr;
        int lineColor = Color.parseColor(colorStr);

        List<Direction> directions = lineInfo.direction;
        if (directions == null) return;

        boolean isLoop = Boolean.TRUE.equals(cache.getHasLoopMap().get(selectedLineId));
        List<Direction> mainDirs = filterDirections(directions, isLoop);

        List<LineDirection> dirs = new ArrayList<>();
        for (Direction dir : mainDirs) {
            String start = dir.start;
            String end = dir.end;
            boolean isFuture = dir.isFuture;
            List<DirectionStation> stationList = dir.station;
            if (stationList == null) continue;
            List<String> stations = new ArrayList<>();
            for (DirectionStation ds : stationList) {
                String name = ds.name;
                if (name != null) stations.add(name);
            }
            LineDirection ld = new LineDirection(selectedLineId, start, end, stations, isFuture,
                    dir.segmentTypes);
            // 方向上的 geometry 只表示「绘图模式」（字符串 "polyline"）；
            // 线级轨道图是对象，单独传给 LineMapView（见 LineMapView 的 5 参构造）。
            ld.geometry = (lineInfo.geometry != null && lineInfo.geometry.polyline)
                    ? "polyline" : null;
            dirs.add(ld);
        }

        lineMapView = new LineMapView(this, dirs, stationCoords, lineColor, lineInfo.geometry);
        mapContainer.removeAllViews();
        mapContainer.addView(lineMapView);
    }

    // ---------- 设置起点/终点对话框 ----------
    /**
     * 显示设置endpoint对话框。
     *
     * @param stationName 站点名
     */
    private void showSetEndpointDialog(final String stationName) {
        String status = StationUtils.getStationLineStatus(stationName, selectedLineId);
        if (!"operating".equals(status)) {
            Toast.makeText(this, getStatusMessage(status), Toast.LENGTH_LONG).show();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle("设置站点")
                .setMessage("将 \"" + stationName + "\" 设为起点还是终点？")
                .setNegativeButton("起点", (dialog, which) -> {
                    startStation = stationName;
                    updateStartEndDisplay();
                })
                .setPositiveButton("终点", (dialog, which) -> {
                    endStation = stationName;
                    updateStartEndDisplay();
                })
                .setNeutralButton("取消", null)
                .show();
    }

    /**
     * 把状态码转换为提示文案。
     *
     * @param status 状态 参数
     * @return 结果字符串
     */
    @NonNull
    private String getStatusMessage(String status) {
        return "该站点在" + selectedLineDisplayName + "暂缓开通，不可设置为起终点。";
    }

    // ---------- Activity 结果回调 ----------

    /**
     * 处理从子页面返回的结果。
     *
     * <p>当从线路详情页（自身的嵌套跳转）返回时，获取用户设置的
     * 起终点站点信息并更新显示，同时将结果回传给上级页面。
     *
     * @param requestCode 请求码
     * @param resultCode  结果码
     * @param data        返回的 Intent 数据
     */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_LINE_DETAIL && resultCode == RESULT_OK && data != null) {
            String newStart = data.getStringExtra("start_station");
            String newEnd = data.getStringExtra("end_station");
            if (newStart != null) startStation = newStart;
            if (newEnd != null) endStation = newEnd;
            updateStartEndDisplay();

            Intent resultIntent = new Intent();
            if (startStation != null) resultIntent.putExtra("start_station", startStation);
            if (endStation != null) resultIntent.putExtra("end_station", endStation);
            setResult(RESULT_OK, resultIntent);
        }
    }

    /**
     * 退出当前页面时将起终点信息回传给上级 Activity。
     *
     * <p>将 {@code startStation} 和 {@code endStation} 封装到结果 Intent 中，
     * 通过 {@link #setResult(int, Intent)} 传递给发起方。
     */
    @Override
    public void finish() {
        Intent resultIntent = new Intent();
        if (startStation != null) resultIntent.putExtra("start_station", startStation);
        if (endStation != null) resultIntent.putExtra("end_station", endStation);
        setResult(RESULT_OK, resultIntent);
        super.finish();
    }

    // ---------- 内部适配器 ----------
    /**
     * 列表适配器：StationLineAdapter。
     */
    private class StationLineAdapter extends BaseAdapter {
        private final List<DisplayItem> data;
        private final LayoutInflater inflater;
        private final OnStationActionListener listener;
        private final int lineColor;

        StationLineAdapter(List<DisplayItem> data, int lineColor, OnStationActionListener listener) {
            this.data = data;
            this.listener = listener;
            this.lineColor = lineColor;
            this.inflater = LayoutInflater.from(DirectionInfoActivity.this);
        }

        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int position) { return data.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) { return data.get(position).type; }

        /**
         * Adapter 回调：按位置复用/创建列表项视图。
         *
         * @param position 列表位置
         * @param convertView 可复用的旧视图
         * @param parent 父容器
         * @return 视图对象
         */
        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            DisplayItem item = data.get(position);
            if (item.type == 0) {
                /**
                 * 构建分组表头视图。
                 *
                 * @param convertView 可复用的旧视图
                 * @param item 列表项
                 * @return 处理结果
                 */
                return getHeaderView(convertView, item);
            } else {
                /**
                 * 构建站点列表行视图。
                 *
                 * @param position 列表位置
                 * @param convertView 可复用的旧视图
                 * @param parent 父容器
                 * @param item 列表项
                 * @return 处理结果
                 */
                return getStationView(position, convertView, parent, item);
            }
        }

        // 标题行（横线 + 居中文字）
        /**
         * 构建分组表头视图。
         *
         * @param convertView 可复用的旧视图
         * @param item 列表项
         * @return 视图对象
         */
        private View getHeaderView(View convertView, DisplayItem item) {
            if (!(convertView instanceof FrameLayout)) {
                FrameLayout container = new FrameLayout(DirectionInfoActivity.this);
                container.setPadding(16, 16, 16, 16);

                View line = new View(DirectionInfoActivity.this);
                line.setBackgroundColor(getResources().getColor(R.color.qq_line));
                FrameLayout.LayoutParams lineParams = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, 2);
                lineParams.gravity = Gravity.CENTER_VERTICAL;
                line.setLayoutParams(lineParams);
                container.addView(line);

                LinearLayout horizontalLayout = new LinearLayout(DirectionInfoActivity.this);
                horizontalLayout.setOrientation(LinearLayout.HORIZONTAL);
                horizontalLayout.setGravity(Gravity.CENTER_VERTICAL);
                horizontalLayout.setBackgroundColor(getResources().getColor(R.color.white));
                horizontalLayout.setPadding(16, 8, 16, 8);

                View colorBlock = new View(DirectionInfoActivity.this);
                LinearLayout.LayoutParams blockParams = new LinearLayout.LayoutParams(48, 48);
                blockParams.setMargins(0, 0, 16, 0);
                colorBlock.setLayoutParams(blockParams);
                horizontalLayout.addView(colorBlock);

                TextView textView = new TextView(DirectionInfoActivity.this);
                textView.setTextSize(18);
                textView.setTypeface(null, android.graphics.Typeface.BOLD);
                textView.setTextColor(getResources().getColor(R.color.qq_text));
                textView.setBackgroundColor(getResources().getColor(R.color.white));
                horizontalLayout.addView(textView);

                FrameLayout.LayoutParams layoutParams = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
                layoutParams.gravity = Gravity.CENTER;
                container.addView(horizontalLayout, layoutParams);

                convertView = container;
                convertView.setTag(new Object[]{colorBlock, textView});
            }
            Object[] tag = (Object[]) convertView.getTag();
            ((View) tag[0]).setBackgroundColor(item.headerColor);
            ((TextView) tag[1]).setText(item.headerTitle);
            return convertView;
        }

        // 站点行
        /**
         * 获取站点视图。
         *
         * @param position 列表位置
         * @param convertView 可复用的旧视图
         * @param parent 父容器
         * @param item 列表项
         * @return 视图对象
         */
        @SuppressLint("SetTextI18n")
        private View getStationView(int position, View convertView, ViewGroup parent, DisplayItem item) {
            if (convertView == null || convertView.findViewById(R.id.contentLayout) == null) {
                convertView = inflater.inflate(R.layout.item_station_line, parent, false);
            }

            LinearLayout content = convertView.findViewById(R.id.contentLayout);
            TextView tvIndex = convertView.findViewById(R.id.tvIndex);
            TextView tvStationName = convertView.findViewById(R.id.tvStationName);
            LinearLayout llStatus = convertView.findViewById(R.id.llStatus);
            LinearLayout llTransferLines = convertView.findViewById(R.id.llTransferLines);

            // 序号：软蓝圆角块 + 深蓝数字（设计稿 .compact-index）
            GradientDrawable tvIndexDrawable = new GradientDrawable();
            tvIndexDrawable.setShape(GradientDrawable.RECTANGLE);
            tvIndexDrawable.setCornerRadius(dp(6));
            tvIndexDrawable.setColor(getResources().getColor(R.color.qq_blue_soft));
            tvIndex.setTextColor(getResources().getColor(R.color.qq_blue_dark));
            tvIndex.setText(String.format(Locale.getDefault(), "%02d", item.index));
            tvIndex.setBackground(tvIndexDrawable);

            tvStationName.setText(item.stationName);
            tvStationName.setTextColor(getResources().getColor(R.color.qq_text));
            llTransferLines.removeAllViews();
            llStatus.removeAllViews();
            llStatus.setVisibility(View.GONE);

            // 当前查询的起点 / 终点：紧贴站名标一个胶囊，方便在长列表里定位
            TextView endpointTag = createEndpointTag(item.stationName);
            if (endpointTag != null) {
                llTransferLines.addView(endpointTag);
            }

            // 未开通状态：参考历史版本，在站点行追加一张状态卡提示。
            // 未来模式下所有线路与换乘均视为可用，不再显示「未开通」字样。
            // 注意 llStatus 在 XML 中默认 gone，这里必须显式改回 visible，否则标签会被隐藏。
            boolean futureMode = FutureMode.isEnabled();
            String status = StationUtils.getStationLineStatus(item.stationName, selectedLineId);
            if (!futureMode && ("pending".equals(status) || "closed".equals(status))) {
                TextView statusTag = createTagTextView(
                        getResources().getColor(R.color.qq_danger), "未开通");
                llStatus.addView(statusTag);
                llStatus.setVisibility(View.VISIBLE);
            }

            // 换乘线路标签：未来模式下直接允许所有换乘，不再区分暂缓开通。
            List<TransferLineInfo> transfers = item.transfers;
            boolean transferEnable = futureMode || "operating".equals(status);
            if (transfers != null && !transfers.isEmpty()) {
                Set<String> shownNames = new HashSet<>();   // 记录已显示的 displayName
                for (TransferLineInfo info : transfers) {
                    // === 去重核心：如果 name 已经出现过，直接跳过 ===
                    // 1. 过滤掉与当前线路相同的换乘
                    if (Objects.equals(item.lineTag, info.displayName)) {
                        continue;
                    }
                    // 2. 按 displayName 去重（利用 Set.add 返回值）
                    if (!shownNames.add(info.displayName)) {
                        continue;
                    }

                    TextView tag = createTagTextView(info.color, info.displayName);
                    // 未来模式下所有换乘都直接可用，不显示灰底 + 下划线的「不可换乘」样式。
                    boolean isClosed = !futureMode && StationUtils.isClosed(info.status);
                    boolean cannotTransfer = isClosed || !transferEnable;
                    tag.setPaintFlags(tag.getPaintFlags()
                            & ~Paint.STRIKE_THRU_TEXT_FLAG & ~Paint.UNDERLINE_TEXT_FLAG);
                    if (cannotTransfer) {
                        // 参考历史版本的灰底不可换乘标签；按用户要求用下划线提示。
                        tag.setBackground(createRoundedBackground(getResources().getColor(R.color.qq_line)));
                        tag.setTextColor(getResources().getColor(R.color.qq_muted));
                        tag.setPaintFlags(tag.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
                    } else if (StationUtils.isOutStation(info.status)) {
                        tag.setText(info.displayName + "(出站)");
                    }

                    final String lineId = info.lineId;
                    tag.setOnClickListener(v -> {
                        Intent intent = new Intent(DirectionInfoActivity.this, DirectionInfoActivity.class);
                        intent.putExtra(EXTRA_LINE_ID, lineId);
                        if (isClosed || !transferEnable) {
                            Toast.makeText(DirectionInfoActivity.this, "该换乘暂缓开通", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (startStation != null) intent.putExtra("start_station", startStation);
                        if (endStation != null) intent.putExtra("end_station", endStation);
                        startActivityForResult(intent, REQUEST_LINE_DETAIL);
                    });
                    tag.setClickable(true);
                    tag.setFocusable(true);
                    llTransferLines.addView(tag);
                }
            }

            // 整行点击与长按
            content.setOnClickListener(v -> {
                if (item.type == 1 && listener != null) {
                    listener.onStationClick(item.stationName);
                }
            });
            content.setOnLongClickListener(v -> {
                if (item.type == 1 && listener != null) {
                    listener.onStationLongClick(item.stationName);
                    return true;
                }
                return false;
            });

            // 确保 contentLayout 可点击（默认 true，但显式设置更安全）
            content.setClickable(true);
            content.setFocusable(true);

            return convertView;
        }

        /**
         * 创建标签文本视图。
         *
         * @param color 颜色
         * @param text 文本
         * @return TextView 实例
         */
        private TextView createTagTextView(int color, String text) {
            TextView tag = new TextView(DirectionInfoActivity.this);
            tag.setText(text);
            tag.setTextColor(GraphicsViewUtils.isColorBright(color)
                    ? getResources().getColor(R.color.qq_text)
                    : getResources().getColor(R.color.white));
            tag.setTextSize(10);
            tag.setGravity(Gravity.CENTER);
            tag.setMinWidth((int) dp(26));
            tag.setMinHeight((int) dp(18));
            tag.setPadding((int) dp(5), (int) dp(2), (int) dp(5), (int) dp(2));
            tag.setBackground(createRoundedBackground(color));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginStart((int) dp(8));
            tag.setLayoutParams(params);
            return tag;
        }

        /** 站点是当前起点 / 终点时返回对应的胶囊标签，否则返回 null。 */
        private TextView createEndpointTag(String stationName) {
            String label;
            if (stationName == null) {
                return null;
            } else if (stationName.equals(startStation)) {
                label = "起点";
            } else if (stationName.equals(endStation)) {
                label = "终点";
            } else {
                return null;
            }
            TextView tag = new TextView(DirectionInfoActivity.this);
            tag.setText(label);
            tag.setTextColor(getResources().getColor(R.color.qq_blue_dark));
            tag.setTextSize(10);
            tag.setGravity(Gravity.CENTER);
            tag.setMinWidth((int) dp(26));
            tag.setMinHeight((int) dp(18));
            tag.setPadding((int) dp(5), (int) dp(2), (int) dp(5), (int) dp(2));
            tag.setBackground(createRoundedBackground(getResources().getColor(R.color.qq_blue_soft)));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginStart((int) dp(8));
            tag.setLayoutParams(params);
            return tag;
        }

        /**
         * 创建roundedbackground。
         *
         * @param color 颜色
         * @return GradientDrawable 实例
         */
        private GradientDrawable createRoundedBackground(int color) {
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.RECTANGLE);
            drawable.setCornerRadius(dp(6));
            drawable.setColor(color);
            return drawable;
        }
    }
}
