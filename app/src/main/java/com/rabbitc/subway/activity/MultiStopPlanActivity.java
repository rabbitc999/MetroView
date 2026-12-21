package com.rabbitc.subway.activity;

import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Filter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.FuzzyStationAdapter;
import com.rabbitc.subway.algorithm.MetroGraph;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.data.PathResult;
import com.rabbitc.subway.data.RouteSegment;
import com.rabbitc.subway.data.SearchWeight;
import com.rabbitc.subway.utils.MultiStopPlanner;
import com.rabbitc.subway.utils.StationUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 多站点打卡任务链页面。
 *
 * <p>收集起点、终点和中间站点，生成访问顺序并展示每一段地铁路线。</p>
 */
public class MultiStopPlanActivity extends AppCompatActivity {

    private AutoCompleteTextView etStart;
    private AutoCompleteTextView etEnd;
    private TextView tvSelectedPoints;
    private LinearLayout resultContainer;
    private List<String> selectedPoints = new ArrayList<>();

    /** 初始化站点输入框、站点选择器和规划按钮。 */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_multi_stop_plan);

        Button btnBack = findViewById(R.id.btnBack);
        btnBack.setOnClickListener(v -> finish());

        List<String> allStations = StationUtils.getActiveStationList();
        FuzzyStationAdapter stationAdapter = new FuzzyStationAdapter(this, allStations);
        etStart = findViewById(R.id.etStart);
        etStart.setAdapter(stationAdapter);
        etStart.setThreshold(1);
        etEnd = findViewById(R.id.etEnd);
        etEnd.setAdapter(stationAdapter);
        etEnd.setThreshold(1);
        tvSelectedPoints = findViewById(R.id.tvSelectedPoints);
        resultContainer = findViewById(R.id.resultContainer);

        Button btnSelectPoints = findViewById(R.id.btnSelectPoints);
        btnSelectPoints.setOnClickListener(v -> showStationPicker());

        Button btnPlan = findViewById(R.id.btnPlan);
        btnPlan.setOnClickListener(v -> plan());
    }

    /** 显示可搜索的多选站点对话框。 */
    private void showStationPicker() {
        List<String> allStations = StationUtils.getActiveStationList();
        boolean[] checked = new boolean[allStations.size()];
        for (int i = 0; i < allStations.size(); i++) {
            checked[i] = selectedPoints.contains(allStations.get(i));
        }

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        EditText search = new EditText(this);
        search.setHint("输入站点名筛选");
        layout.addView(search);

        ListView listView = new ListView(this);
        StationMultiChoiceAdapter adapter = new StationMultiChoiceAdapter(allStations);
        listView.setAdapter(adapter);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        for (int i = 0; i < allStations.size(); i++) {
            listView.setItemChecked(i, checked[i]);
        }
        layout.addView(listView);

        final List<String> tempSelected = new ArrayList<>(selectedPoints);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            String station = adapter.getItem(position);
            if (listView.isItemChecked(position)) {
                if (!tempSelected.contains(station)) tempSelected.add(station);
            } else {
                tempSelected.remove(station);
            }
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { adapter.getFilter().filter(s); }
            @Override public void afterTextChanged(Editable s) {}
        });

        new AlertDialog.Builder(this)
                .setTitle("选择中间待打卡站点")
                .setView(layout)
                .setPositiveButton("确定", (dialog, which) -> {
                    selectedPoints = tempSelected;
                    updateSelectedPointsText();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 列表适配器：StationMultiChoiceAdapter。
     */
    private class StationMultiChoiceAdapter extends ArrayAdapter<String> {
        private final List<String> stationPool;

        StationMultiChoiceAdapter(List<String> stations) {
            super(MultiStopPlanActivity.this, android.R.layout.simple_list_item_multiple_choice, stations);
            this.stationPool = new ArrayList<>(stations);
        }

        /**
         * 获取过滤。
         *
         * @return Filter 实例
         */
        @Override
        public Filter getFilter() {
            return new Filter() {
                /**
                 * 执行filtering。
                 *
                 * @param constraint constraint 参数
                 * @return FilterResults 实例
                 */
                @Override
                protected FilterResults performFiltering(CharSequence constraint) {
                    FilterResults results = new FilterResults();
                    if (TextUtils.isEmpty(constraint)) {
                        results.values = stationPool;
                        results.count = stationPool.size();
                        return results;
                    }
                    String input = constraint.toString().trim();
                    List<String> matched = FuzzyStationAdapter.performFuzzyMatch(input, stationPool);
                    results.values = matched;
                    results.count = matched.size();
                    return results;
                }

                /**
                 * 发布过滤后的结果。
                 *
                 * @param constraint constraint 参数
                 * @param results results 参数
                 */
                @Override
                protected void publishResults(CharSequence constraint, FilterResults results) {
                    clear();
                    if (results.values != null) {
                        addAll((List<String>) results.values);
                    }
                    notifyDataSetChanged();
                }
            };
        }
    }

    /**
     * 更新选中站点坐标文本。
     */
    private void updateSelectedPointsText() {
        if (selectedPoints.isEmpty()) {
            tvSelectedPoints.setText("选择中间待打卡站点");
        } else {
            tvSelectedPoints.setText(TextUtils.join("、", selectedPoints));
        }
    }

    /** 根据当前输入生成任务顺序，并创建各段路线视图。 */
    private void plan() {
        String start = etStart.getText().toString().trim();
        String end = etEnd.getText().toString().trim();
        if (TextUtils.isEmpty(start) || TextUtils.isEmpty(end)) {
            Toast.makeText(this, "请输入起点和终点", Toast.LENGTH_SHORT).show();
            return;
        }

        List<String> order = MultiStopPlanner.planOrder(start, end, selectedPoints);
        resultContainer.removeAllViews();

        DataCache cache = DataCache.getInstance();
        MetroGraph graph = new MetroGraph();
        graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());

        for (int i = 0; i < order.size() - 1; i++) {
            addTaskStep(i + 1, order.get(i), order.get(i + 1), graph);
        }
    }

    /**
     * 添加taskstep。
     *
     * @param step step 参数
     * @param from 从 参数
     * @param to 转为 参数
     * @param graph 地铁图
     */
    private void addTaskStep(int step, String from, String to, MetroGraph graph) {
        View item = LayoutInflater.from(this).inflate(R.layout.item_task_chain_group, resultContainer, false);
        TextView tvTitle = item.findViewById(R.id.tvStepTitle);
        ImageView ivExpandIcon = item.findViewById(R.id.ivExpandIcon);   // 改为 ImageView
        LinearLayout segmentsContainer = item.findViewById(R.id.segmentsContainer);
        Button btnCheckIn = item.findViewById(R.id.btnCheckIn);

        tvTitle.setText("步骤 " + step + "：" + from + " → " + to);

        PathResult path = graph.findTransferPath(from, to, new SearchWeight(0, 0, 1000, 1, 0));
        if (path != null && path.transfers != -1) {
            List<RouteSegment> segments = graph.getRouteSegments(path.path);
            for (RouteSegment seg : segments) {
                View segView = LayoutInflater.from(this).inflate(R.layout.item_route_segment, segmentsContainer, false);
                View colorView = segView.findViewById(R.id.segment_color);
                colorView.setBackgroundColor(getLineColor(seg.lineId));
                TextView lineName = segView.findViewById(R.id.segment_line_name);
                TextView direction = segView.findViewById(R.id.segment_direction);
                TextView startText = segView.findViewById(R.id.segment_start);
                TextView endText = segView.findViewById(R.id.segment_end);
                TextView stationCount = segView.findViewById(R.id.segment_station_count);
                TextView transferHint = segView.findViewById(R.id.segment_transfer_hint);

                lineName.setText(seg.lineName);
                direction.setText("开往 " + seg.direction + " 方向");
                startText.setText(seg.startStation);
                endText.setText(seg.endStation);
                stationCount.setText(seg.stationCount + " 站");
                transferHint.setVisibility(seg.isOutStationTransfer ? View.VISIBLE : View.GONE);
                if (seg.isOutStationTransfer) transferHint.setText("出站换乘");
                segmentsContainer.addView(segView);
            }
        } else {
            TextView fail = new TextView(this);
            fail.setText("未找到可用地铁线路");
            segmentsContainer.addView(fail);
        }

        // 点击标题行切换展开/收起，同时旋转箭头
        item.findViewById(R.id.headerLayout).setOnClickListener(v -> {
            if (segmentsContainer.getVisibility() == View.GONE) {
                segmentsContainer.setVisibility(View.VISIBLE);
                // 展开：箭头向下（旋转 0°）
                ivExpandIcon.animate().rotation(0f).start();
            } else {
                segmentsContainer.setVisibility(View.GONE);
                // 收起：箭头向右（旋转 -90°）
                ivExpandIcon.animate().rotation(-90f).start();
            }
        });

        btnCheckIn.setText("打卡此站：" + to);
        btnCheckIn.setOnClickListener(v -> {
            Intent intent = new Intent(this, CheckInFormActivity.class);
            intent.putExtra(CheckInFormActivity.EXTRA_STATION_NAME, to);
            startActivity(intent);
        });

        resultContainer.addView(item);
    }

    /**
     * 获取线路颜色（引用 QQ 色板资源）。
     *
     * @param lineId 线路id 参数
     * @return 计算得到的整数值
     */
    private int getLineColor(String lineId) {
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        if (metroData != null && metroData.lines != null) {
            Line line = metroData.lines.get(lineId);
            if (line != null && line.color != null) {
                try {
                    return Color.parseColor(line.color);
                } catch (IllegalArgumentException ignored) {}
            }
        }
        /**
         * 获取resources。
         *
         * @return 处理结果
         */
        return getResources().getColor(R.color.qq_muted);
    }
}
