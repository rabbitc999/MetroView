package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AutoCompleteTextView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.FuzzyStationAdapter;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.CheckInRecord;
import com.rabbitc.subway.data.FavoriteRoute;
import com.rabbitc.subway.data.json.Station;
import com.rabbitc.subway.data.json.StationFacilities;
import com.rabbitc.subway.data.json.StationFacilityItem;
import com.rabbitc.subway.data.parse.VirtualTransfer;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.utils.CheckInManager;
import com.rabbitc.subway.utils.FavoriteRouteManager;
import com.rabbitc.subway.utils.FutureMode;
import com.rabbitc.subway.utils.GraphicsViewUtils;
import com.rabbitc.subway.utils.LineTagUtils;
import com.rabbitc.subway.utils.StationUtils;
import com.rabbitc.subway.utils.TextMatchUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 站点详情页，提供站点信息查询功能。
 *
 * <p>用户可通过输入框输入站点名称（支持模糊匹配），查询该站点的基本信息，包括：
 * 经纬度坐标、所属线路、换乘线路、站点运营状态、虚拟换乘信息和无障碍设施等。
 * 查询结果以标签形式展示各线路的颜色和名称，支持去重显示换乘线路对。
 *
 * <p>本页面继承自 {@link BaseActivity}，通过 {@link #onDataReady(Bundle)}
 * 回调确保在数据缓存有效后执行初始化。
 *
 * @see BaseActivity
 * @see DataCache
 * @see FuzzyStationAdapter
 */
public class StationInfoActivity extends BaseActivity {

    private AutoCompleteTextView stationInput;
    private Button queryBtn, backBtn;
    private TextView stationName, stationCoord, stationStatus, stationMode, emptyHint;
    private TextView tvVirtualTransfer, tvFacilities, tvFavoriteInfo, tvCheckInTitle;
    private LinearLayout stationCheckInContainer;
    private LinearLayout stationLinkCard, stationLinkContainer;
    private ViewGroup stationLinesContainer, stationTransfersContainer;
    private LinearLayout infoContainer;

    private List<String> allStations;
    private String currentMatchedStation;

    /** 站名 → 当前时间轴下停靠该站的线路 ID；所属线路与换乘线路都按它过滤。 */
    private Map<String, Set<String>> stationVisibleLines;
    /** 索引是按哪个时间轴算的，模式切换后要重建。 */
    private boolean stationVisibleLinesFutureMode;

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

    /**
     * 数据就绪后的初始化回调。
     *
     * <p>加载数据、初始化视图和监听器，设置自动完成适配器，
     * 并显示初始空状态提示界面。
     *
     * @param savedInstanceState 保存的实例状态
     */
    @Override
    protected void onDataReady(Bundle savedInstanceState) {
        setContentView(R.layout.activity_station_info);

        // BaseActivity 已保证地图就绪，这里不重复加载。
        allStations = StationUtils.getStationList();
        initViews();
        setupListeners();
        setupAutoComplete();
        showEmptyHint();

        displayStationInfo("");
        emptyHint.setVisibility(View.VISIBLE);
    }

    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        stationInput = findViewById(R.id.stationInput);
        queryBtn = findViewById(R.id.queryBtn);
        backBtn = findViewById(R.id.backToMainBtn);
        stationName = findViewById(R.id.stationName);
        stationCoord = findViewById(R.id.stationCoord);
        stationLinesContainer = findViewById(R.id.stationLinesContainer);
        stationTransfersContainer = findViewById(R.id.stationTransfersContainer);
        stationStatus = findViewById(R.id.stationStatus);
        stationMode = findViewById(R.id.stationMode);
        emptyHint = findViewById(R.id.emptyHint);
        infoContainer = findViewById(R.id.infoContainer);
        tvVirtualTransfer = findViewById(R.id.tvVirtualTransfer);
        tvFacilities = findViewById(R.id.tvFacilities);
        tvFavoriteInfo = findViewById(R.id.tvFavoriteInfo);
        tvCheckInTitle = findViewById(R.id.tvCheckInTitle);
        stationCheckInContainer = findViewById(R.id.stationCheckInContainer);
        stationLinkCard = findViewById(R.id.stationLinkCard);
        stationLinkContainer = findViewById(R.id.stationLinkContainer);
    }

    /**
     * 为视图绑定点击、长按、选择等事件监听。
     */
    private void setupListeners() {
        backBtn.setOnClickListener(v -> finish());
        queryBtn.setOnClickListener(v -> performQuery());
    }

    /**
     * 配置站点名自动补全。
     */
    private void setupAutoComplete() {
        FuzzyStationAdapter adapter = new FuzzyStationAdapter(this, allStations);
        stationInput.setAdapter(adapter);
        stationInput.setThreshold(1);
    }

    /**
     * 执行查询。
     */
    @SuppressLint("SetTextI18n")
    private void performQuery() {
        String input = stationInput.getText().toString().trim();
        if (TextUtils.isEmpty(input)) {
            Toast.makeText(this, "请输入站点名", Toast.LENGTH_SHORT).show();
            return;
        }

        GraphicsViewUtils.hideKeyboard(this, getCurrentFocus());

        allStations = StationUtils.getActiveStationList();
        String matched = TextMatchUtils.findBestMatch(input, allStations);
        if (matched == null) {
            Toast.makeText(this, "未找到匹配站点", Toast.LENGTH_SHORT).show();
            showEmptyHint();
            return;
        }

        if (!matched.equals(input)) {
            stationInput.setText(matched);
            Toast.makeText(this, "已自动匹配：" + matched, Toast.LENGTH_SHORT).show();
        }

        currentMatchedStation = matched;
        displayStationInfo(matched);
    }

    /**
     * 展示站点信息。
     *
     * @param station 站点名
     */
    @SuppressLint("SetTextI18n")
    private void displayStationInfo(String station) {
        DataCache cache = DataCache.getInstance();

        // ========== 核心修改：用 MetroData 替换 parsedMap ==========
        MetroData metroData = cache.getMetroData();
        Map<String, Line> linesObj = (metroData != null) ? metroData.lines : null;
        // v3：无障碍设施内联在站点条目上，通过站名索引获取
        Map<String, Station> stationIndex = cache.getStationIndex();
        // ===========================================================

        // 坐标
        Map<String, double[]> coords = cache.getStationCoords();
        if (coords != null && coords.containsKey(station)) {
            double[] lonLat = coords.get(station);
            stationCoord.setText(String.format("经度：%.6f  纬度：%.6f", lonLat[0], lonLat[1]));
        } else {
            stationCoord.setText("经度：无  纬度：无");
        }

        // -------- 当前时间轴下本站真正属于哪些线路 --------
        // 广州/北京/上海 的 stations[].lines 是空数组，只靠 stationLineStatusMap 会显示「无」，
        // 所以以「可见方向」索引为主：现在模式不列未来才通的线路（广州 10 号线现在只到杨箕东，
        // 石牌桥不该挂 10 号线），未来模式不列已撤销的方向（3 号线支线撤销后石牌桥不再属 3 号线）。
        Map<String, Map<String, String>> stationLineStatusMap = cache.getStationLineStatusMap();
        Map<String, Set<String>> visibleLines = stationVisibleLines();
        Set<String> stationLines = new LinkedHashSet<>();
        Set<String> visibleLineIds = visibleLines == null ? null : visibleLines.get(station);
        if (visibleLineIds != null) {
            stationLines.addAll(visibleLineIds);
        } else {
            // 索引里没有这个站时回退：先看方向站点（兼容旧版地图），再看站点自身的 lines
            Map<String, List<String>> dirStations = cache.getDirStations();
            if (dirStations != null) {
                for (Map.Entry<String, List<String>> entry : dirStations.entrySet()) {
                    List<String> stations = entry.getValue();
                    if (stations != null && stations.contains(station)) {
                        // dirKey 格式：lineId|start|end
                        stationLines.add(entry.getKey().split("\\|")[0]);
                    }
                }
            }
            if (stationLines.isEmpty() && stationLineStatusMap != null
                    && stationLineStatusMap.containsKey(station)) {
                stationLines.addAll(stationLineStatusMap.get(station).keySet());
            }
        }
        // 按线路名排序，标签顺序稳定
        List<String> lineList = new ArrayList<>(stationLines);
        lineList.sort((a, b) -> TextMatchUtils.compareLineName(
                getLineDisplayName(a, linesObj, cache.getKeyCity()),
                getLineDisplayName(b, linesObj, cache.getKeyCity())));

        // -------- 所属线路（使用标签） --------
        stationLinesContainer.removeAllViews();
        Map<String, String> lineStatusMap = stationLineStatusMap == null ? null
                : stationLineStatusMap.get(station);
        for (String lineId : lineList) {
            if (lineId == null) continue;
            String status = lineStatusMap == null ? "operating"
                    : lineStatusMap.getOrDefault(lineId, "operating");
            String lineName = getLineDisplayName(lineId, linesObj, cache.getKeyCity());
            int color = getLineColor(lineId, linesObj);
            TextView tag = createLineTag(color, lineName);
            if (!"operating".equals(status)) {
                tag.setText(lineName + "(" + translateStatus(status) + ")");
                tag.setBackground(createRoundedBackground(getResources().getColor(R.color.qq_muted)));
                tag.setTextColor(getResources().getColor(R.color.white));
            }
            stationLinesContainer.addView(tag);
        }
        if (stationLinesContainer.getChildCount() == 0) {
            TextView noTag = new TextView(this);
            noTag.setText("无");
            noTag.setTextColor(getResources().getColor(R.color.qq_muted));
            stationLinesContainer.addView(noTag);
        }

        // -------- 换乘线路（独立卡片，并去重） --------
        stationTransfersContainer.removeAllViews();

        // 生成所有线路对（无序，去重）
        Set<String> transferPairs = new HashSet<>();
        for (int i = 0; i < lineList.size(); i++) {
            for (int j = i + 1; j < lineList.size(); j++) {
                String lineA = lineList.get(i);
                String lineB = lineList.get(j);
                // 排序保证一致性
                String pairKey = lineA.compareTo(lineB) < 0 ? lineA + "|" + lineB : lineB + "|" + lineA;
                transferPairs.add(pairKey);
            }
        }

        // 显示每对换乘
        for (String pairKey : transferPairs) {
            String[] parts = pairKey.split("\\|");
            String lineA = parts[0];
            String lineB = parts[1];

            String nameA = getLineDisplayName(lineA, linesObj, cache.getKeyCity());
            String nameB = getLineDisplayName(lineB, linesObj, cache.getKeyCity());
            int colorA = getLineColor(lineA, linesObj);
            int colorB = getLineColor(lineB, linesObj);

            // 判断换乘状态：如果某条线路在此站状态非 operating，则整体标记为暂缓
            String statusA = "operating";
            String statusB = "operating";
            if (stationLineStatusMap != null && stationLineStatusMap.containsKey(station)) {
                Map<String, String> lineStatus = stationLineStatusMap.get(station);
                statusA = lineStatus.getOrDefault(lineA, "operating");
                statusB = lineStatus.getOrDefault(lineB, "operating");
            }
            boolean isPending = !"operating".equals(statusA) || !"operating".equals(statusB);

            // 创建水平容器
            LinearLayout pairLayout = new LinearLayout(this);
            pairLayout.setOrientation(LinearLayout.HORIZONTAL);
            pairLayout.setGravity(android.view.Gravity.CENTER_VERTICAL);
            pairLayout.setPadding(0, 4, 0, 4);

            TextView tagA = createLineTag(colorA, nameA);
            if (isPending) {
                tagA.setText(nameA + "(暂缓)");
                tagA.setBackground(createRoundedBackground(getResources().getColor(R.color.qq_muted)));
                tagA.setTextColor(getResources().getColor(R.color.white));
            }
            pairLayout.addView(tagA);

            TextView arrow = new TextView(this);
            arrow.setText("↔");
            arrow.setTextSize(14);
            arrow.setTextColor(getResources().getColor(R.color.qq_muted));
            arrow.setPadding(4, 0, 4, 0);
            pairLayout.addView(arrow);

            TextView tagB = createLineTag(colorB, nameB);
            if (isPending) {
                tagB.setText(nameB + "(暂缓)");
                tagB.setBackground(createRoundedBackground(getResources().getColor(R.color.qq_muted)));
                tagB.setTextColor(getResources().getColor(R.color.white));
            }
            pairLayout.addView(tagB);

            ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            int marginRight = (int) (getResources().getDisplayMetrics().density * 8);
            lp.setMargins(0, 0, marginRight, 0);
            pairLayout.setLayoutParams(lp);

            stationTransfersContainer.addView(pairLayout);
        }

        if (stationTransfersContainer.getChildCount() == 0) {
            TextView noTag = new TextView(this);
            noTag.setText("无");
            noTag.setTextColor(getResources().getColor(R.color.qq_muted));
            stationTransfersContainer.addView(noTag);
        }

        // 站点状态
        if (stationLineStatusMap != null && stationLineStatusMap.containsKey(station)) {
            Map<String, String> statusMap = stationLineStatusMap.get(station);
            long operatingCount = statusMap.values().stream().filter("operating"::equals).count();
            long total = statusMap.size();

            if (total == 0 || operatingCount == total) {
                stationStatus.setText("正常运营");
            } else if (operatingCount == 0) {
                stationStatus.setText("暂缓开通");
            } else {
                stationStatus.setText("部分线路暂缓开通");
            }
        } else {
            stationStatus.setText("无");
        }

        // ========== 虚拟换乘 ==========
        tvVirtualTransfer.setText("无");
        List<VirtualTransfer> virtualTransfers = cache.getVirtualTransfers();
        if (virtualTransfers != null) {
            StringBuilder vtBuilder = new StringBuilder();
            for (VirtualTransfer vt : virtualTransfers) {
                if (station.equals(vt.stationA)) {
                    vtBuilder.append("出站换乘至 ").append(vt.stationB)
                            .append("，步行 ").append(vt.timeMinutes).append(" 分钟")
                            .append(vt.securityCheck ? "（需安检）" : "").append("；");
                } else if (station.equals(vt.stationB)) {
                    vtBuilder.append("出站换乘自 ").append(vt.stationA)
                            .append("，步行 ").append(vt.timeMinutes).append(" 分钟")
                            .append(vt.securityCheck ? "（需安检）" : "").append("；");
                }
            }
            if (vtBuilder.length() > 0) {
                tvVirtualTransfer.setText("" + vtBuilder.toString());
            }
        }

        // ========== 无障碍设施 ==========
        // 按「类别 · 区域 · 线路/位置」逐条列出。以前这里每个站都硬凑一句
        // 「卫生间」——因为那时候压根没有设施数据；现在有就照实列，没有就说没有。
        StationFacilities fac = (stationIndex != null && stationIndex.containsKey(station))
                ? stationIndex.get(station).accessibility : null;
        if (fac == null || fac.isEmpty()) {
            tvFacilities.setText("暂无收录\n"
                    + "该站设施位置未收录，可询问车站客服中心或查看站内导向标识");
        } else {
            StringBuilder sb = new StringBuilder();
            appendFacilityGroup(sb, "卫生间", fac.toilets, "normal");
            appendFacilityGroup(sb, "无障碍卫生间", fac.toilets, "accessible");
            appendFacilityGroup(sb, "第三卫生间", fac.toilets, "third");
            appendFacilityGroup(sb, "母婴室", fac.nursing, null);
            appendFacilityGroup(sb, "无障碍电梯", fac.elevators, null);
            appendFacilityGroup(sb, "坡道", fac.ramps, null);
            appendFacilityGroup(sb, "招援/求助", fac.helpPoints, null);
            appendFacilityGroup(sb, "其他设施", fac.extras, null);

            if ("available".equals(fac.tactilePaving)) {
                sb.append("盲道｜全站公共区域铺设\n");
            } else if ("partial".equals(fac.tactilePaving)) {
                sb.append("盲道｜仅部分区域铺设\n");
            }

            if (fac.source != null && !fac.source.isEmpty()) {
                sb.append("— 数据来源：").append(fac.source);
                if (fac.updated != null && !fac.updated.isEmpty()) {
                    sb.append("（").append(fac.updated).append("）");
                }
            } else {
                int last = sb.length() - 1;
                if (last >= 0 && sb.charAt(last) == '\n') {
                    sb.setLength(last);
                }
            }
            tvFacilities.setText(sb.toString());
        }

        // ========== 收藏信息 ==========
        FavoriteRouteManager favoriteRouteManager = new FavoriteRouteManager(this);
        List<FavoriteRoute> favoriteRoutes = favoriteRouteManager.loadRoutes();
        int asStart = 0;
        int asEnd = 0;
        StringBuilder favLabels = new StringBuilder();
        String currentCity = cache.getKeyCity();
        for (FavoriteRoute route : favoriteRoutes) {
            if (!currentCity.equals(route.keyCity)) continue;
            if (station.equals(route.start)) {
                asStart++;
                if (favLabels.length() > 0) favLabels.append("；");
                favLabels.append(route.start).append(" → ").append(route.end);
            }
            if (station.equals(route.end)) {
                asEnd++;
                if (favLabels.length() > 0) favLabels.append("；");
                favLabels.append(route.start).append(" → ").append(route.end);
            }
        }
        if (asStart > 0 || asEnd > 0) {
            tvFavoriteInfo.setText("作为起点 " + asStart + " 次，作为终点 " + asEnd + " 次"
                    + (favLabels.length() > 0 ? "（" + favLabels + "）" : ""));
        } else {
            tvFavoriteInfo.setText("无");
        }

        // ========== 打卡信息 ==========
        CheckInManager checkInManager = new CheckInManager(this);
        List<CheckInRecord> allCheckIns = checkInManager.loadRecords();
        List<CheckInRecord> stationCheckIns = new ArrayList<>();
        for (CheckInRecord record : allCheckIns) {
            String recordCity = TextUtils.isEmpty(record.city) ? currentCity : record.city;
            if (recordCity.equals(currentCity) && station.equals(record.station)) {
                stationCheckIns.add(record);
            }
        }
        stationCheckInContainer.removeAllViews();
        if (stationCheckIns.isEmpty()) {
            tvCheckInTitle.setText("无");
        } else {
            tvCheckInTitle.setText("" + stationCheckIns.size() + " 条");
            LayoutInflater inflater = LayoutInflater.from(this);
            for (CheckInRecord record : stationCheckIns) {
                View item = inflater.inflate(R.layout.item_checkin_record, stationCheckInContainer, false);

                TextView tvCity = item.findViewById(R.id.tvCheckInCity);
                TextView tvName = item.findViewById(R.id.tvStationName);
                TextView tvTime = item.findViewById(R.id.tvCheckInTime);
                TextView tvDate = item.findViewById(R.id.tvCheckInDate);
                TextView tvNote = item.findViewById(R.id.tvCheckInNote);
                ImageView ivImage = item.findViewById(R.id.ivCheckInImage);
                TextView btnEdit = item.findViewById(R.id.btnEdit);
                TextView btnDelete = item.findViewById(R.id.btnDelete);

                String city = TextUtils.isEmpty(record.city) ? currentCity : record.city;
                tvCity.setText("" + city);
                tvName.setText(record.station);
                tvTime.setText(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                        .format(new java.util.Date(record.timestamp)));

                if (!TextUtils.isEmpty(record.date)) {
                    tvDate.setVisibility(View.VISIBLE);
                    tvDate.setText("" + record.date);
                } else {
                    tvDate.setVisibility(View.GONE);
                }
                if (!TextUtils.isEmpty(record.note)) {
                    tvNote.setVisibility(View.VISIBLE);
                    String shortNote = record.note.length() > 15 ? record.note.substring(0, 15) + "..." : record.note;
                    tvNote.setText("" + shortNote);
                } else {
                    tvNote.setVisibility(View.GONE);
                }

                if (record.images != null && !record.images.isEmpty()) {
                    android.graphics.Bitmap bitmap = com.rabbitc.subway.utils.ImageUtils.decodeBase64(record.images.get(0));
                    if (bitmap != null) {
                        ivImage.setImageBitmap(bitmap);
                        ivImage.setVisibility(View.VISIBLE);
                    }
                } else {
                    ivImage.setVisibility(View.GONE);
                }

                btnEdit.setVisibility(View.GONE);
                btnDelete.setVisibility(View.GONE);
                stationCheckInContainer.addView(item);
            }
        }

        // 站点模式（暂未实现，隐藏）
        stationMode.setVisibility(View.GONE);

        // 站点名称
        if (station.isEmpty())
        {
            stationName.setText("请输入站点名称");
        }
        else
        {
            stationName.setText(station);
        }

        setupStationLinks(station, cache);

        emptyHint.setVisibility(View.GONE);
        infoContainer.setVisibility(View.VISIBLE);
    }

    // ---------- 辅助方法 ----------
    // ========== 参数类型修改为 Map<String, Line> ==========
    /**
     * 获取线路显示名（跨城带城市前缀）。
     *
     * @param lineId 线路id 参数
     * @param linesObj 线路obj 参数
     * @param keyCity 键城市 参数
     * @return 结果字符串
     */
    private String getLineDisplayName(String lineId, Map<String, Line> linesObj, String keyCity) {
        if (linesObj == null) return lineId;
        Line line = linesObj.get(lineId);
        if (line == null) return lineId;
        String city = line.city != null ? line.city : keyCity;
        String name = line.name != null ? line.name : lineId;
        String display = (city.equals(keyCity) || name.startsWith(city)) ? name : city + name;
        return display;
    }

    // ========== 参数类型修改为 Map<String, Line> ==========
    /**
     * 获取线路颜色（引用 QQ 色板资源）。
     *
     * @param lineId 线路id 参数
     * @param linesObj 线路obj 参数
     * @return 计算得到的整数值
     */
    private int getLineColor(String lineId, Map<String, Line> linesObj) {
        if (linesObj == null) return getResources().getColor(R.color.qq_muted);
        Line line = linesObj.get(lineId);
        if (line == null) return getResources().getColor(R.color.qq_muted);
        String colorStr = line.color != null ? line.color : "#999999";
        if (!colorStr.startsWith("#")) colorStr = "#" + colorStr;
        try {
            return Color.parseColor(colorStr);
        } catch (Exception e) {
            /**
             * 获取resources。
             *
             * @return 处理结果
             */
            return getResources().getColor(R.color.qq_muted);
        }
    }

    /**
     * 翻译状态。
     *
     * @param status 状态 参数
     * @return 结果字符串
     */
    private String translateStatus(String status) {
        if (status == null) return "未知";
        switch (status) {
            case "operating": return "运营中";
            case "pending": return "暂缓";
            case "out_station": return "出站换乘";
            default: return status;
        }
    }

    /**
     * 创建线路标签。
     *
     * @param color 颜色
     * @param text 文本
     * @return TextView 实例
     */
    private TextView createLineTag(int color, String text) {
        TextView tag = new TextView(this);
        tag.setText(text);
        tag.setTextColor(isColorBright(color) ? getResources().getColor(R.color.qq_text) : getResources().getColor(R.color.white));
        tag.setTextSize(12);
        tag.setPadding(16, 4, 16, 4);
        tag.setBackground(createRoundedBackground(color));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(8);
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
        drawable.setCornerRadius(8);
        drawable.setColor(color);
        return drawable;
    }

    /**
     * 判断颜色bright是否成立。
     *
     * @param color 颜色
     * @return 是否满足条件
     */
    private boolean isColorBright(int color) {
        double brightness = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255;
        return brightness > 0.5;
    }

    /** 站点资料链接：优先展示数据里的百科词条，没有时用城市+站名搜索页兜底。 */
    private void setupStationLinks(String station, DataCache cache) {
        stationLinkContainer.removeAllViews();
        if (TextUtils.isEmpty(station)) {
            stationLinkCard.setVisibility(View.GONE);
            return;
        }

        Map<String, Station> stationIndex = cache.getStationIndex();
        Station info = stationIndex != null ? stationIndex.get(station) : null;
        List<String> sources = new ArrayList<>();
        if (info != null && info.link != null) {
            sources.addAll(info.link);
        }

        String city = info != null && !TextUtils.isEmpty(info.city) ? info.city : cache.getKeyCity();
        String fullName = station.endsWith("站") ? station : station + "站";
        String query = TextUtils.isEmpty(city) || fullName.startsWith(city)
                ? fullName : city + fullName;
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

        addStationLink("维基百科 · 站点资料", wikiArticle != null ? wikiArticle : wikipedia);
        addStationLink("百度百科 · 站点资料", baiduArticle != null ? baiduArticle : baidu);
        for (Uri uri : others) addStationLink(uri.getHost(), uri);
        stationLinkCard.setVisibility(View.VISIBLE);
    }

    /**
     * 添加站点link。
     *
     * @param label 标签 参数
     * @param uri 地址
     */
    private void addStationLink(String label, Uri uri) {
        View link = getLayoutInflater()
                .inflate(R.layout.item_direction_resource_link, stationLinkContainer, false);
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
        stationLinkContainer.addView(link);
    }

    /**
     * 显示为空提示。
     */
    private void showEmptyHint() {
        stationName.setText("站点名称");
        stationCoord.setText("经度：无  纬度：无");
        stationLinesContainer.removeAllViews();
        stationTransfersContainer.removeAllViews();
        stationStatus.setText("无");
        tvVirtualTransfer.setText("无");
        tvFacilities.setText("无");
        tvFavoriteInfo.setText("无");
        tvCheckInTitle.setText("无");
        stationCheckInContainer.removeAllViews();
        stationLinkContainer.removeAllViews();
        stationLinkCard.setVisibility(View.GONE);
        stationMode.setVisibility(View.GONE);
        emptyHint.setVisibility(View.VISIBLE);
        infoContainer.setVisibility(View.VISIBLE);
    }

    // ========== 无障碍设施渲染辅助 ==========

    /**
     * 输出一类设施，一条一行：{@code 类别｜区域｜线路 位置}。
     *
     * @param kindFilter 非空时只输出 {@code kind} 匹配的条目（卫生间分普通/无障碍/第三）
     */
    private void appendFacilityGroup(StringBuilder sb, String label,
                                     List<StationFacilityItem> items, String kindFilter) {
        if (items == null || items.isEmpty()) {
            return;
        }
        boolean printedHeader = false;
        for (StationFacilityItem item : items) {
            if (kindFilter != null && !kindFilter.equals(item.kind)) {
                continue;
            }
            if (!printedHeader) {
                sb.append(label);
                printedHeader = true;
            }
            sb.append('\n').append("　· ");
            String area = areaLabel(item.area);
            if (area != null) {
                sb.append(area).append("　");
            }
            String where = buildWhere(item);
            sb.append(where);
            if (item.note != null && !item.note.isEmpty()) {
                sb.append("（").append(item.note).append("）");
            }
        }
        if (printedHeader) {
            sb.append('\n');
        }
    }

    /** 把「线路 + 位置」拼成一句；电梯补上「起点↔终点」。 */
    private String buildWhere(StationFacilityItem item) {
        StringBuilder sb = new StringBuilder();
        if (item.line != null && !item.line.isEmpty()) {
            sb.append(item.line).append(' ');
        }
        if (item.name != null && !item.name.isEmpty()) {
            sb.append(item.name).append(' ');
        }
        if (item.where != null) {
            sb.append(item.where);
        }
        // 官网原文里已经写了「（自助）」「站厅-站台」的，别再补一遍
        String raw = item.where == null ? "" : item.where;
        boolean rawHasDirection = raw.contains("↔") || raw.contains("-") || raw.contains("—")
                || raw.contains("至") || raw.contains("到");
        String from = scopeLabel(item.from);
        String to = scopeLabel(item.to);
        if (!rawHasDirection && from != null && to != null) {
            sb.append("（").append(from).append("↔").append(to).append("）");
        } else if (!rawHasDirection && item.scope != null) {
            sb.append("（").append(scopeLabelOf(item.scope)).append("）");
        }
        if (!raw.contains("自助")) {
            if (Boolean.TRUE.equals(item.selfService)) {
                sb.append(" 自助");
            } else if (Boolean.FALSE.equals(item.selfService)) {
                sb.append(" 需联系站务");
            }
        }
        return sb.toString().trim();
    }

    /**
     * area标签。
     *
     * @param area area 参数
     * @return 结果字符串
     */
    private String areaLabel(String area) {
        if (area == null) {
            return null;
        }
        switch (area) {
            case "paid":
                return "付费区内";
            case "unpaid":
                return "付费区外";
            case "outside":
                return "车站外";
            case "mixed":
                return "付费区内外";
            default:
                return null;
        }
    }

    /**
     * scope标签。
     *
     * @param scope scope 参数
     * @return 结果字符串
     */
    private String scopeLabel(String scope) {
        if (scope == null) {
            return null;
        }
        switch (scope) {
            case "street":
                return "地面";
            case "concourse":
                return "站厅";
            case "platform":
                return "站台";
            case "entrance":
                return "出入口";
            default:
                return null;
        }
    }

    /**
     * scope标签的。
     *
     * @param scope scope 参数
     * @return 结果字符串
     */
    private String scopeLabelOf(String scope) {
        String label = scopeLabel(scope);
        return label != null ? label : scope;
    }
}