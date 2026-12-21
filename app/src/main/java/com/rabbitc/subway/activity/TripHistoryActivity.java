package com.rabbitc.subway.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.rabbitc.subway.R;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.TripHistory;
import com.rabbitc.subway.utils.TripHistoryManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 历史行程界面 — 展示路线查询的历史记录。
 *
 * <p>功能：</p>
 * <ul>
 *   <li>按时间倒序显示历史行程（起终点、时间、里程、耗时、换乘、票价）</li>
 *   <li>分页显示，每页 {@value #PAGE_SIZE} 条，底部「上一页 / 下一页」翻页</li>
 *   <li>点击行程卡片可将起终点回填到主界面快速重新查询</li>
 *   <li>支持单条删除和一键清空</li>
 * </ul>
 *
 * @see TripHistoryManager
 */
public class TripHistoryActivity extends AppCompatActivity {

    /** 回传起点站的 Intent 键 */
    public static final String EXTRA_RETURN_START = "return_start";
    /** 回传终点站的 Intent 键 */
    public static final String EXTRA_RETURN_END = "return_end";
    /** 回传查询模式的 Intent 键 */
    public static final String EXTRA_RETURN_MODE = "return_mode";
    /** 回传完整行程记录的 Intent 键 */
    public static final String EXTRA_RETURN_TRIP = "return_trip";

    // ---------- 视图 ----------
    private TextView tvHistoryTitle;
    private EditText searchInput;
    private LinearLayout historyContainer;
    private TextView tvEmptyHistory;
    private ScrollView historyScroll;
    private View pagerBar;
    private Button btnPrevPage, btnNextPage;
    private TextView tvPageIndicator;

    // ---------- 数据 ----------
    private TripHistoryManager historyManager;

    /** 每页显示的历史行程条数。 */
    private static final int PAGE_SIZE = 20;

    /** 当前页码，从 0 开始；筛选/删除后会被夹回有效范围。 */
    private int currentPage = 0;

    // ---------- 时间格式化 ----------
    private static final SimpleDateFormat DATE_FORMAT =
            /**
             * simpledate格式化。
             *
             * @return 处理结果
             */
            new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault());

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     */
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_trip_history);

        historyManager = new TripHistoryManager(this);
        historyManager.removeDuplicateRoutes();

        initViews();
        // 底栏第三个 tab 已让给「城市详情」，历史行程改成查询页的二级页（主界面抽屉进入），
        // 底栏因此高亮「查询」这一格，而不是留三个都不亮。
        com.rabbitc.subway.utils.BottomNavHelper.attach(this, R.id.nav_query);
        refreshHistoryList();
    }

    // ======================== 视图初始化 ========================

    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        Button btnClearAll = findViewById(R.id.btnClearAll);
        tvHistoryTitle = findViewById(R.id.tvHistoryTitle);
        searchInput = findViewById(R.id.searchInput);
        historyContainer = findViewById(R.id.historyContainer);
        tvEmptyHistory = findViewById(R.id.tvEmptyHistory);
        historyScroll = findViewById(R.id.historyScroll);
        pagerBar = findViewById(R.id.pagerBar);
        btnPrevPage = findViewById(R.id.btnPrevPage);
        btnNextPage = findViewById(R.id.btnNextPage);
        tvPageIndicator = findViewById(R.id.tvPageIndicator);

        btnClearAll.setOnClickListener(v -> confirmClearAll());

        btnPrevPage.setOnClickListener(v -> turnPage(-1));
        btnNextPage.setOnClickListener(v -> turnPage(1));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                // 关键字一变，结果集就变了，页码必须回到第一页，否则容易停在空页上
                currentPage = 0;
                refreshHistoryList();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    /**
     * 翻页：切到第 {@code delta} 页后重绘列表并回到顶部。
     *
     * @param delta 相对位移，-1 上一页，+1 下一页
     */
    private void turnPage(int delta) {
        currentPage += delta;
        refreshHistoryList();
        if (historyScroll != null) {
            historyScroll.scrollTo(0, 0);
        }
    }

    // ======================== 列表刷新 ========================

    /**
     * 刷新历史行程列表。
     */
    private void refreshHistoryList() {
        List<TripHistory> allRecords = historyManager.loadRecords();
        String currentCity = DataCache.getInstance().getKeyCity();
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.getDefault());
        List<TripHistory> records = new ArrayList<>();
        for (TripHistory record : allRecords) {
            if (!TextUtils.isEmpty(currentCity) && !TextUtils.isEmpty(record.city)
                    && !record.city.equals(currentCity)) {
                continue;
            }
            if (TextUtils.isEmpty(query)) {
                records.add(record);
            } else {
                String text = (record.getRouteText() + " " + record.mode).toLowerCase(Locale.getDefault());
                if (text.contains(query)) records.add(record);
            }
        }
        historyContainer.removeAllViews();

        int totalPages = Math.max(1, (records.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        // 删掉最后一条、或改关键字把页数改小了，都要把页码夹回有效范围
        if (currentPage > totalPages - 1) currentPage = totalPages - 1;
        if (currentPage < 0) currentPage = 0;

        String countText = String.format(Locale.getDefault(), "共 %d 条行程", records.size());
        if (totalPages > 1) {
            countText += String.format(Locale.getDefault(), " · 每页 %d 条", PAGE_SIZE);
        }
        tvHistoryTitle.setText(countText);

        if (records.isEmpty()) {
            pagerBar.setVisibility(View.GONE);
            tvEmptyHistory.setVisibility(View.VISIBLE);
            return;
        }
        tvEmptyHistory.setVisibility(View.GONE);

        pagerBar.setVisibility(totalPages > 1 ? View.VISIBLE : View.GONE);
        tvPageIndicator.setText(String.format(Locale.getDefault(),
                "第 %d / %d 页", currentPage + 1, totalPages));
        btnPrevPage.setEnabled(currentPage > 0);
        btnNextPage.setEnabled(currentPage < totalPages - 1);

        int from = currentPage * PAGE_SIZE;
        int to = Math.min(records.size(), from + PAGE_SIZE);

        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = from; i < to; i++) {
            TripHistory record = records.get(i);
            View item = inflater.inflate(R.layout.item_trip_history, historyContainer, false);

            TextView tvRoute = item.findViewById(R.id.tvRoute);
            TextView tvTime = item.findViewById(R.id.tvTime);
            TextView tvDistance = item.findViewById(R.id.tvDistance);
            TextView tvTime2 = item.findViewById(R.id.tvTime2);
            TextView tvTransfers = item.findViewById(R.id.tvTransfers);
            TextView tvFare = item.findViewById(R.id.tvFare);
            TextView btnDelete = item.findViewById(R.id.btnDelete);

            tvRoute.setText(record.getRouteText());
            tvTime.setText(DATE_FORMAT.format(new Date(record.timestamp))
                    + (record.mode != null && !record.mode.isEmpty() ? " · " + record.mode : ""));
            tvDistance.setText(String.format(Locale.getDefault(), "%.1f公里", record.distanceKm));
            tvTime2.setText(record.getTimeText());
            tvTransfers.setText(String.format(Locale.getDefault(),
                    "%d次换乘", record.transfers));
            tvFare.setText(record.getFareText());

            // 点击卡片回传起终点到主界面。
            // 注意：本页同时是底部导航的一个 tab，从底部切进来时没有调用方等结果，
            // 只 setResult + finish 会表现为「点一下就闪退」，所以无调用方时显式带回主界面。
            item.setOnClickListener(v -> {
                Intent payload = new Intent();
                payload.putExtra(EXTRA_RETURN_TRIP, record);
                payload.putExtra(EXTRA_RETURN_START, record.startStation);
                payload.putExtra(EXTRA_RETURN_END, record.endStation);
                payload.putExtra(EXTRA_RETURN_MODE, record.mode);

                if (getCallingActivity() == null) {
                    Intent intent = new Intent(TripHistoryActivity.this, MainActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    intent.putExtras(payload);
                    startActivity(intent);
                    // 从底部 tab 进入时等同于页签切换，不要 Activity 默认转场动画。
                    overridePendingTransition(0, 0);
                } else {
                    setResult(Activity.RESULT_OK, payload);
                }
                finish();
                overridePendingTransition(0, 0);
            });

            final TripHistory target = record;
            btnDelete.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("删除历史行程")
                    .setMessage("确定删除这条历史行程吗？")
                    .setPositiveButton("删除", (dialog, which) -> {
                        List<TripHistory> all = historyManager.loadRecords();
                        int removeIndex = -1;
                        for (int j = 0; j < all.size(); j++) {
                            if (all.get(j).sameAs(target)) {
                                removeIndex = j;
                                break;
                            }
                        }
                        if (removeIndex >= 0) {
                            historyManager.removeRecord(removeIndex);
                            refreshHistoryList();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show());

            historyContainer.addView(item);
        }
    }

    // ======================== 清空记录 ========================

    /**
     * 确认清空全部历史行程。
     */
    private void confirmClearAll() {
        new AlertDialog.Builder(this)
                .setTitle("清空历史行程")
                .setMessage("确定要删除全部历史行程吗？此操作不可恢复。")
                .setPositiveButton("清空", (dialog, which) -> {
                    historyManager.clearAll();
                    refreshHistoryList();
                    Toast.makeText(this, "已清空全部行程", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
