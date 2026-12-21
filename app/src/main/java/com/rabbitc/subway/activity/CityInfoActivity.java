package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.LineLegendAdapter;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.NetworkMileage;
import com.rabbitc.subway.data.LineLegendItem;
import com.rabbitc.subway.data.parse.FareSystemRule;
import com.rabbitc.subway.data.parse.SpecialLineRule;
import com.rabbitc.subway.data.parse.Surcharge;
import com.rabbitc.subway.data.parse.FareSegment;
import com.rabbitc.subway.data.parse.LinearExtension;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.data.json.OperatorCompany;
import com.rabbitc.subway.utils.AppDrawer;
import com.rabbitc.subway.utils.BottomNavHelper;
import com.rabbitc.subway.utils.LegendBuilder;
import com.rabbitc.subway.utils.WidgetUtils;
import com.rabbitc.subway.widget.LegendListView;
import com.rabbitc.subway.widget.DragTipView;
import com.rabbitc.subway.widget.StartEndBar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 城市信息页面：展示城市基本信息、票价表、线路列表（图例）。
 */
public class CityInfoActivity extends BaseActivity {

    // ---------- 常量 ----------
    private static final int REQUEST_LINE_DETAIL = 100;

    /**
     * 从底栏进入（顶层页）的标记。
     * <p>
     * 作为底栏第三个 tab 时，本页没有「上一页」可回，标题栏不该出现返回箭头；
     * 从主界面抽屉（城市信息）进来时仍是二级页，保留返回箭头。
     * </p>
     */
    public static final String EXTRA_AS_TAB = "extra_as_tab";

    // ---------- 视图 ----------
    private TextView tvCityName, tvVersion, tvUpdateDate, tvTotalMileage, tvFutureMileage, tvOperators;
    private TextView tvCurrentLineSummary, tvFutureLineSummary;
    private View cityFutureRow, futureLineSection;
    private LinearLayout priceTable;
    private LegendListView lineListView, futureLineListView;

    // ---------- 数据 ----------
    private final List<LineLegendItem> legendItems = new ArrayList<>();
    private final List<LineLegendItem> futureLegendItems = new ArrayList<>();
    private LineLegendAdapter legendAdapter, futureLegendAdapter;
    private String startStation;
    private String endStation;
    private StartEndBar startEndBar;
    /** 有路线时浮在页面上的 Tip 球；点击提示本次查询的起终点。 */
    private DragTipView tipBubble;

    // ---------- 生命周期 ----------

    /**
     * 数据就绪后加载并展示城市综合信息。
     *
     * <p>依次执行以下展示：
     * <ol>
     *   <li><b>基本信息</b>：城市名称、文件版本、更新日期、现在与未来两套总里程</li>
     *   <li><b>票价表</b>：分段计价规则、线性扩展规则和特殊线路计价规则</li>
     *   <li><b>线路列表</b>：按时间轴拆成「现有线路」和「规划线路」两段，支持点击跳转到 {@link DirectionInfoActivity}</li>
     * </ol>
     *
     * @param savedInstanceState 保存的实例状态
     */
    @Override
    protected void onDataReady(Bundle savedInstanceState) {
        setContentView(R.layout.activity_city_info);

        // 右滑抽屉与查询页共用同一份 include_drawer_panel 布局与绑定逻辑
        AppDrawer.bind(this);

        initViews();
        restoreIntentState();
        displayCityInfo();
        displayPriceTable();
        displayLineList();
    }

    /** 页面恢复时刷新抽屉资料卡（头像/昵称可能在编辑资料页被改过）。 */
    @Override
    protected void onResume() {
        super.onResume();
        AppDrawer.refreshProfile(this);
    }

    /**
     * 处理从线路详情页返回的结果。
     *
     * <p>当用户在 {@link DirectionInfoActivity} 中设置了新的起终点后，
     * 回传结果更新当前页面的起终点显示。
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

    // ---------- 初始化 ----------
    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        tvCityName = findViewById(R.id.cityName);
        tvVersion = findViewById(R.id.cityVersion);
        tvUpdateDate = findViewById(R.id.cityUpdateDate);
        tvTotalMileage = findViewById(R.id.cityTotalMileage);
        priceTable = findViewById(R.id.cityPriceTable);
        lineListView = findViewById(R.id.legendListView);
        tvFutureMileage = findViewById(R.id.cityFutureMileage);
        cityFutureRow = findViewById(R.id.cityFutureRow);
        tvOperators = findViewById(R.id.cityOperators);
        tvCurrentLineSummary = findViewById(R.id.currentLineSummary);
        tvFutureLineSummary = findViewById(R.id.futureLineSummary);
        futureLineSection = findViewById(R.id.futureLineSection);
        futureLineListView = findViewById(R.id.futureLegendListView);
        legendAdapter = new LineLegendAdapter(this, legendItems);
        lineListView.setAdapter(legendAdapter);
        futureLegendAdapter = new LineLegendAdapter(this, futureLegendItems);
        futureLineListView.setAdapter(futureLegendAdapter);
        startEndBar = findViewById(R.id.startEndBar);
        startEndBar.setOnStartEndClickListener(this::finish);
        // 起终点行取消，改为可拖动的悬浮 Tip（与线路详情页一致）：
        // 起终点行只在 StartEndBar 内部显示，这里从不写值，所以它始终是隐藏的
        tipBubble = findViewById(R.id.tipBubble);
        tipBubble.setOnTipClickListener(this::showStartEndTip);

        // 底栏第三个 tab 就是本页；作为顶层页进来时去掉标题栏的返回箭头
        BottomNavHelper.attach(this, R.id.nav_city);
        if (getIntent().getBooleanExtra(EXTRA_AS_TAB, false)) {
            startEndBar.showBackButton(false);
        }
    }

    /**
     * 从 Intent 恢复表单状态。
     */
    private void restoreIntentState() {
        startStation = getIntent().getStringExtra("start_station");
        endStation = getIntent().getStringExtra("end_station");
        updateStartEndDisplay();
    }

    // ---------- 显示城市基本信息 ----------
    /**
     * 展示城市信息。
     */
    @SuppressLint("SetTextI18n")
    private void displayCityInfo() {
        DataCache cache = DataCache.getInstance();
        String city = cache.getKeyCity();
        String version = cache.getVersion();
        String updateDate = cache.getUpdateDate();

        // 同一物理区间在城市路网里程中只计一次。
        double totalFuture = NetworkMileage.total(cache.getMetroData(), true);
        double totalCurrent = NetworkMileage.total(cache.getMetroData(), false);

        // 未来里程无法统计时（数据缺失为 0，或与当前里程一致）不显示该瓷片
        boolean hasFuture = totalFuture > 0 && Math.abs(totalFuture - totalCurrent) > 1e-3;

        String mileageFutureStr = String.format(Locale.CHINA, "%.1f km", totalFuture);
        String mileageStr = String.format(Locale.CHINA, "%.1f km", totalCurrent);

        tvCityName.setText("" + (TextUtils.isEmpty(city) ? "未知" : city));
        tvVersion.setText("" + (TextUtils.isEmpty(version) ? "未知" : version));
        tvUpdateDate.setText("" + (TextUtils.isEmpty(updateDate) ? "未知" : updateDate));
        MetroData metroData = cache.getMetroData();
        if (metroData != null && metroData.operatorCompanies != null && !metroData.operatorCompanies.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (OperatorCompany company : metroData.operatorCompanies) {
                if (!TextUtils.isEmpty(company.Name)) names.add(company.Name);
            }
            tvOperators.setText("" + (names.isEmpty() ? "暂无数据" : TextUtils.join("、", names)));
        } else {
            tvOperators.setText("暂无数据");
        }

        tvTotalMileage.setText("" + mileageStr);
        if (hasFuture) {
            cityFutureRow.setVisibility(View.VISIBLE);
            tvFutureMileage.setText("" + mileageFutureStr);
        } else {
            // 整行隐藏：只隐藏值会留下「未来总里程」空瓷片和一行空白
            cityFutureRow.setVisibility(View.GONE);
        }
    }

    // ---------- 显示票价表 ----------
    /**
     * 渲染票价表。
     *
     * <p>行用 {@link LinearLayout} 而不是 {@code TableLayout}：表里既有「里程区间 → 票价」
     * 这种短值，也有「0~6 km 3 元 · 6~12 km 4 元 …」这种整句长值。TableLayout 的
     * {@code stretchColumns} 遇到长文本不会收缩，会把值列顶出卡片外；换成横向 LinearLayout、
     * 值列 weight=1 后，长值只在右列内换行，标签列永远保持自然宽度。</p>
     */
    private void displayPriceTable() {
        if (priceTable == null) return;
        priceTable.removeAllViews();

        DataCache cache = DataCache.getInstance();

        addSectionTitle("分段计价");
        addHeaderRow("里程区间(km)", "票价(元)");

        // ========== 分段规则 ==========
        List<FareSegment> segments = cache.getFareSegments();
        boolean hasData = false;
        int rowIndex = 0;

        if (segments != null && !segments.isEmpty()) {
            for (FareSegment fs : segments) {
                String range = String.format(Locale.US, "%.0f ~ %.0f", fs.rangeStart, fs.rangeEnd);
                String fare = String.format(Locale.US, "%.1f 元", fs.fare);
                addRuleRow(range, fare, rowIndex++ % 2 == 0);
                hasData = true;
            }
        }

        // ========== 线性扩展 ==========
        LinearExtension le = cache.getLinearExtension();
        if (le != null && le.threshold > 0) {
            addRuleRow("> " + (int) le.threshold + " km",
                    String.format(Locale.US, "附加部分每公里 %.2f 元", le.ratePerKm),
                    rowIndex++ % 2 == 0);
            hasData = true;
        }

        if (!hasData) {
            addRuleRow("暂无分段规则", "\u2014", true);
        }

        // ========== 特殊线路 ==========
        List<SpecialLineRule> specials = cache.getSpecialLineRules();
        if (specials != null && !specials.isEmpty()) {

            addSectionTitle("特殊线路");
            addHeaderRow("线路名称", "计价规则");

            Map<String, String> lineNameMap = cache.getLineNameMap();
            // 同一条线路可能有多条规则（分段加价、双向各一条），表格里按线路合并成一行，
            // 否则北京大兴机场线会出现 3 行一模一样的「大兴机场线」。
            Map<String, List<SpecialLineRule>> byLine = new LinkedHashMap<>();
            for (SpecialLineRule r : specials) {
                byLine.computeIfAbsent(r.lineId, k -> new ArrayList<>()).add(r);
            }
            int specialIndex = 0;
            for (Map.Entry<String, List<SpecialLineRule>> entry : byLine.entrySet()) {
                String displayName = lineNameMap != null ? lineNameMap.get(entry.getKey()) : entry.getKey();
                if (TextUtils.isEmpty(displayName)) displayName = entry.getKey();
                addRuleRow(displayName, getFareInfo(entry.getValue()), specialIndex++ % 2 == 0);
            }
        }

        // ========== 计价系统 ==========
        appendFareSystems(cache);
    }

    /**
     * 追加「计价系统」区块。
     *
     * <p>1.1.0 起一个城市里可以并存多套互不相通的票价体系：城市轨道按里程阶梯、
     * 市郊铁路用另一张低价表、城际按「起步价 + 每公里」、有轨电车一票制。
     * 上面那张表只讲根级 {@code price.segments}（地铁那套），这里把
     * {@code price.systems[]} 逐套摊开：计价方式、参数、阶梯、取整、是否合并，
     * 以及哪些线路归它管（{@code lines[].fare_system} 反查）。</p>
     */
    private void appendFareSystems(DataCache cache) {
        Map<String, FareSystemRule> systems = cache.getFareSystems();
        if (systems == null || systems.isEmpty()) return;

        List<FareSystemRule> others = new ArrayList<>();
        for (FareSystemRule s : systems.values()) {
            if (s != null && !"metro".equals(s.id)) others.add(s);
        }
        // 只有地铁一套阶梯时，上面的分段计价表已经说完了，不用再开一节
        if (others.isEmpty()) return;

        Map<String, String> lineNameMap = cache.getLineNameMap();
        Map<String, String> sysByLine = cache.getLineFareSystemMap();

        // 反查「系统 → 线路名」，顺带统计没写 fare_system 的线路（它们都算地铁）
        Map<String, List<String>> linesBySystem = new LinkedHashMap<>();
        int assigned = 0;
        if (sysByLine != null) {
            for (Map.Entry<String, String> e : sysByLine.entrySet()) {
                String sid = TextUtils.isEmpty(e.getValue()) ? "metro" : e.getValue();
                if (!systems.containsKey(sid)) sid = "metro";   // 引用了不存在的系统，按地铁兜底
                String nm = lineNameMap != null ? lineNameMap.get(e.getKey()) : null;
                if (TextUtils.isEmpty(nm)) nm = e.getKey();
                linesBySystem.computeIfAbsent(sid, k -> new ArrayList<>()).add(nm);
                assigned++;
            }
        }
        int totalLines = lineNameMap != null ? lineNameMap.size() : assigned;
        int metroExtra = Math.max(0, totalLines - assigned);

        addSectionTitle("计价系统");
        addHeaderRow("项目", "规则");

        // 地铁那套就是上面的分段计价表，这里只说明它管哪些线路
        FareSystemRule metro = systems.get("metro");
        addSubTitleRow(metro != null && !TextUtils.isEmpty(metro.name) ? metro.name : "城市轨道交通");
        int i = 0;
        addRuleRow("计价方式", "里程阶梯（见上方分段计价）", i++ % 2 == 0);
        addRuleRow("合并计价", "全网合并计费", i++ % 2 == 0);
        List<String> metroLines = linesBySystem.get("metro");
        int metroCount = (metroLines != null ? metroLines.size() : 0) + metroExtra;
        addRuleRow("适用线路", "其余 " + metroCount + " 条线路", i++ % 2 == 0);

        for (FareSystemRule s : others) {
            addSubTitleRow(TextUtils.isEmpty(s.name) ? s.id : s.name);
            i = 0;
            String mode = s.mode == null ? "ladder" : s.mode;
            if ("perKm".equals(mode)) {
                addRuleRow("计价方式", "起步价 + 每公里单价", i++ % 2 == 0);
                addRuleRow("起步价", s.baseFare != null && s.baseFare > 0
                        ? numStr(s.baseFare) + " 元" : "无", i++ % 2 == 0);
                addRuleRow("每公里", numStr(s.ratePerKm) + " 元", i++ % 2 == 0);
                if (s.minFare != null) {
                    addRuleRow("最低票价", numStr(s.minFare) + " 元", i++ % 2 == 0);
                }
            } else if ("flat".equals(mode)) {
                addRuleRow("计价方式", "一票制（不分里程）", i++ % 2 == 0);
                addRuleRow("单程票价", numStr(s.baseFare) + " 元", i++ % 2 == 0);
            } else {
                addRuleRow("计价方式", "里程阶梯", i++ % 2 == 0);
                String seg = segmentSummary(s.segments);
                addRuleRow("里程阶梯", seg != null ? seg : "沿用城市轨道的分段计价表", i++ % 2 == 0);
                if (s.linearExtension != null && s.linearExtension.threshold > 0) {
                    addRuleRow("阶梯延伸", numStr(s.linearExtension.threshold) + " km 以上每公里 "
                            + numStr(s.linearExtension.ratePerKm) + " 元", i++ % 2 == 0);
                }
                if (s.minFare != null) {
                    addRuleRow("最低票价", numStr(s.minFare) + " 元", i++ % 2 == 0);
                }
            }
            if (s.roundTo != null) {
                addRuleRow("取整", s.roundTo == 0 ? "按元取整" : "保留 " + s.roundTo + " 位小数",
                        i++ % 2 == 0);
            }
            addRuleRow("合并计价", s.combine ? "同系统内连续乘车合并" : "按线路单独计费",
                    i++ % 2 == 0);
            List<String> names = linesBySystem.get(s.id);
            addRuleRow("适用线路",
                    (names == null || names.isEmpty()) ? "暂无线路使用" : TextUtils.join("、", names),
                    i++ % 2 == 0);
            if (!TextUtils.isEmpty(s.note)) {
                addRuleRow("说明", s.note, i++ % 2 == 0);
            }
        }

        addRuleRow("跨系统", cache.isMergeAcrossSystems()
                ? "合并计费，跨系统里程连续累计"
                : "不合并，每换一套系统重新收一次起步价", true);
    }

    // ========== 表格行构造 ==========

    /** 区块标题：16sp 加粗 */
    private void addSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(16);
        tv.setTextColor(ContextCompat.getColor(this, R.color.qq_text));
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(16), 0, dp(8));
        priceTable.addView(tv);
    }

    /** 二级标题：某个计价系统的名字 */
    private void addSubTitleRow(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTextColor(ContextCompat.getColor(this, R.color.qq_blue_dark));
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(14), 0, dp(4));
        priceTable.addView(tv);
    }

    /** 表头行：蓝底，左标签右数值 */
    private void addHeaderRow(String col1, String col2) {
        addTwoColRow(col1, col2, ContextCompat.getColor(this, R.color.qq_blue_soft), true);
    }

    /** 数据行：斑马纹，短的价格值加粗 */
    private void addRuleRow(String label, String value, boolean isEven) {
        int bg = isEven ? ContextCompat.getColor(this, R.color.qq_field)
                : ContextCompat.getColor(this, R.color.white);
        addTwoColRow(label, value, bg, false);
    }

    /**
     * 两列行：标签左对齐、值右对齐。
     *
     * <p>值列 {@code weight=1}（宽度 0dp）吃掉剩余宽度，因此长值只在右列内换行，
     * 标签列始终是自然宽度，不会被压成一列单字。</p>
     */
    private void addTwoColRow(String label, String value, int bgColor, boolean header) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.setBackgroundColor(bgColor);

        TextView tv1 = new TextView(this);
        tv1.setText(label);
        tv1.setTextSize(14);
        tv1.setTextColor(ContextCompat.getColor(this,
                header ? R.color.qq_blue_dark : R.color.qq_muted));
        tv1.setPadding(dp(16), dp(10), dp(8), dp(10));
        tv1.setGravity(Gravity.START);
        row.addView(tv1);

        TextView tv2 = new TextView(this);
        tv2.setText(value);
        tv2.setTextSize(14);
        tv2.setTextColor(ContextCompat.getColor(this,
                header ? R.color.qq_blue_dark : R.color.qq_text));
        tv2.setPadding(dp(8), dp(10), dp(16), dp(10));
        tv2.setGravity(Gravity.END);
        tv2.setLineSpacing(dp(3), 1f);
        // 均衡断行：右对齐的长句不会被拆出「价」这种一两个字的末行
        tv2.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        // 只给短的价格值加粗，长句（阶梯串、说明）加粗会糊成一片
        if (!header && value != null && value.length() <= 10
                && (value.contains("元") || value.contains("+"))) {
            tv2.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(tv2, lp);

        priceTable.addView(row);
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param v v 参数
     * @return 计算得到的整数值
     */
    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 票价数字去掉无意义的小数位：3.0 → 3，0.66 → 0.66 */
    @NonNull
    private static String numStr(Double v) {
        if (v == null) return "\u2014";
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    /** 把一套阶梯压成一行：「0~6 km 3 元 · 6~12 km 4 元」，尾端 999 视为「以上」 */
    @NonNull
    private static String segmentSummary(List<FareSegment> segs) {
        if (segs == null || segs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (FareSegment s : segs) {
            if (sb.length() > 0) sb.append(" · ");
            if (s.rangeEnd >= 900) {
                sb.append(numStr(s.rangeStart)).append(" km 以上 ")
                        .append(numStr(s.fare)).append(" 元");
            } else {
                sb.append(numStr(s.rangeStart)).append("~").append(numStr(s.rangeEnd))
                        .append(" km ").append(numStr(s.fare)).append(" 元");
            }
        }
        return sb.toString();
    }

    /**
     * 获取票价信息。
     *
     * @param rules 规则 参数
     * @return 结果字符串
     */
    @NonNull
    private static String getFareInfo(List<SpecialLineRule> rules) {
        Double wholeLine = null;
        double maxSurcharge = 0;
        boolean hasSurcharge = false;
        for (SpecialLineRule r : rules) {
            if (r.all != null) {
                wholeLine = wholeLine == null ? r.all : Math.max(wholeLine, r.all);
            }
            if (r.surcharge != null) {
                for (Surcharge sur : r.surcharge) {
                    hasSurcharge = true;
                    if (sur.price > maxSurcharge) maxSurcharge = sur.price;
                }
            }
        }
        if (wholeLine != null) {
            return "全程 " + wholeLine + "元";
        }
        if (hasSurcharge) {
            return "基础+附加费(最高" + maxSurcharge + "元)";
        }
        return "未知";
    }

    // ---------- 显示线路列表（图例） ----------
    /**
     * 线路列表按时间轴拆成两段：现有线路用「不含未来方向」的里程，规划线路用
     * 「未来仍存在」的里程。两段都不跟随设置页的全局未来模式，避免同一页面
     * 里的总里程瓷片与线路列表口径不一致。
     */
    private void displayLineList() {
        DataCache cache = DataCache.getInstance();

        legendItems.clear();
        legendItems.addAll(LegendBuilder.buildLegendItems(cache, false, false));
        markFutureChanges(cache, legendItems);
        legendAdapter.notifyDataSetChanged();
        bindLegendClicks(lineListView, legendItems);
        tvCurrentLineSummary.setText("共 " + legendItems.size() + " 条");

        futureLegendItems.clear();
        futureLegendItems.addAll(LegendBuilder.buildLegendItems(cache, false, true));
        // 未来时间轴包含所有尚未撤销的线路，这里只留现在完全没有里程的纯规划线路；
        // 「未来会延长/缩短」的现有线路留在上一段，用标签说明变化。
        futureLegendItems.removeIf(item -> LegendBuilder.hasCurrentLength(cache, item.lineId));
        futureLegendAdapter.notifyDataSetChanged();
        bindLegendClicks(futureLineListView, futureLegendItems);
        boolean hasFuture = !futureLegendItems.isEmpty();
        futureLineSection.setVisibility(hasFuture ? View.VISIBLE : View.GONE);
        tvFutureLineSummary.setText("共 " + futureLegendItems.size() + " 条");

        // 关键：强制重新测量 ListView 高度，使其完全展开
        WidgetUtils.setListViewHeightBasedOnChildren(lineListView);
        if (hasFuture) WidgetUtils.setListViewHeightBasedOnChildren(futureLineListView);
    }

    /** 两个列表共用同一套点击/长按跳转线路详情的行为。 */
    private void bindLegendClicks(LegendListView view, List<LineLegendItem> items) {
        view.setItems(items);
        view.setOnItemSelectedListener(this::openStationLineDetailActivity);
        view.setOnItemLongClickListener(this::openStationLineDetailActivity);
    }

    /**
     * 现有线路里给会在未来变化的线路加标签：
     * 延长写「未来延伸」，缩短写「未来缩减」，整条撤销写「未来撤销」。
     * 只按线路级里程比较，共线区间在两套里程里同口径去重。
     */
    private static void markFutureChanges(DataCache cache, List<LineLegendItem> items) {
        for (LineLegendItem item : items) {
            String tag = LegendBuilder.futureChangeTag(cache, item.lineId);
            if (tag != null) item.tags.add(tag);
        }
    }

    /**
     * 打开站点线路详情页。
     *
     * @param item 列表项
     */
    private void openStationLineDetailActivity(LineLegendItem item) {
        Intent intent = new Intent(this, DirectionInfoActivity.class);
        intent.putExtra(DirectionInfoActivity.EXTRA_LINE_ID, item.lineId);
        // 起终点直接取本页字段（StartEndBar 那一行已不显示，不能从控件里读）
        if (!TextUtils.isEmpty(startStation)) intent.putExtra("start_station", startStation);
        if (!TextUtils.isEmpty(endStation)) intent.putExtra("end_station", endStation);
        startActivityForResult(intent, REQUEST_LINE_DETAIL);
    }

    // ---------- 更新起终点显示 ----------
    /** 起终点不再占一整行：有路线时露出悬浮 Tip，无路线时连球都不出现。 */
    private void updateStartEndDisplay() {
        boolean hasRoute = !TextUtils.isEmpty(startStation) || !TextUtils.isEmpty(endStation);
        tipBubble.setVisibility(hasRoute ? View.VISIBLE : View.GONE);
    }

    /** 点击悬浮球时的 Toast：起点 / 终点（哪端没设置就不提哪端）。 */
    private void showStartEndTip() {
        String message;
        if (!TextUtils.isEmpty(startStation) && !TextUtils.isEmpty(endStation)) {
            message = startStation + " → " + endStation;
        } else if (!TextUtils.isEmpty(startStation)) {
            message = "起点：" + startStation;
        } else if (!TextUtils.isEmpty(endStation)) {
            message = "终点：" + endStation;
        } else {
            message = "尚未设置起终点";
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
