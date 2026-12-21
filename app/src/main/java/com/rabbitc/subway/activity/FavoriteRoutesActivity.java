package com.rabbitc.subway.activity;

import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.AutoCompleteTextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.FuzzyStationAdapter;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.FavoriteRoute;
import com.rabbitc.subway.utils.FavoriteRouteManager;
import com.rabbitc.subway.utils.StationUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 收藏路线管理页面。
 *
 * <p>仅显示当前城市的收藏路线，并提供查看、编辑、删除和排序入口。</p>
 */
public class FavoriteRoutesActivity extends AppCompatActivity {

    private FavoriteRouteManager manager;
    private LinearLayout container;
    private String currentCity;
    private List<FavoriteRoute> routes = new ArrayList<>();
    /** 搜索过滤后，列表行对应的 routes 真实下标。 */
    private final List<Integer> visibleIndices = new ArrayList<>();
    private EditText searchInput;
    private TextView tvEditStart, tvEditEnd, tvEditLabel;
    private String query = "";
    private int selectedIndex = -1;

    /** 初始化收藏路线管理器并加载当前城市的路线列表。 */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_favorite_routes);
        manager = new FavoriteRouteManager(this);
        currentCity = DataCache.getInstance().getKeyCity();

        Button btnBack = findViewById(R.id.btnBack);
        btnBack.setOnClickListener(v -> finish());
        container = findViewById(R.id.favoriteListContainer);

        // 设计稿 13：44dp 搜索胶囊 + 「修改收藏路线」field-line 卡
        searchInput = findViewById(R.id.searchInput);
        tvEditStart = findViewById(R.id.tvEditStart);
        tvEditEnd = findViewById(R.id.tvEditEnd);
        tvEditLabel = findViewById(R.id.tvEditLabel);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                query = s == null ? "" : s.toString().trim();
                refreshList();
            }
        });
        View.OnClickListener editLineClick = v -> {
            if (selectedIndex < 0 || selectedIndex >= routes.size()) {
                Toast.makeText(this, "请先选择一条收藏路线", Toast.LENGTH_SHORT).show();
                return;
            }
            showEditDialog(routes.get(selectedIndex), selectedIndex);
        };
        findViewById(R.id.editStartLine).setOnClickListener(editLineClick);
        findViewById(R.id.editEndLine).setOnClickListener(editLineClick);
        findViewById(R.id.editLabelLine).setOnClickListener(editLineClick);

        refreshList();
    }

    /** 搜索匹配标签、起点或终点。 */
    private boolean matches(FavoriteRoute route, String keyword) {
        if (keyword.isEmpty()) return true;
        String lower = keyword.toLowerCase();
        return (route.label != null && route.label.toLowerCase().contains(lower))
                || (route.start != null && route.start.toLowerCase().contains(lower))
                || (route.end != null && route.end.toLowerCase().contains(lower));
    }

    /** 把选中路线回填到「修改收藏路线」卡。 */
    private void updateEditCard(FavoriteRoute route) {
        if (tvEditStart == null) return;
        tvEditStart.setText(route == null ? "—" : route.start);
        tvEditEnd.setText(route == null ? "—" : route.end);
        tvEditLabel.setText(route == null || TextUtils.isEmpty(route.label) ? "—" : route.label);
    }

    /**
     * 刷新列表数据。
     */
    private void refreshList() {
        routes.clear();
        for (FavoriteRoute route : manager.loadRoutes()) {
            if (!TextUtils.isEmpty(currentCity) && !currentCity.equals(route.keyCity)) continue;
            routes.add(route);
        }

        container.removeAllViews();
        visibleIndices.clear();
        List<FavoriteRoute> shown = new ArrayList<>();
        for (int i = 0; i < routes.size(); i++) {
            if (matches(routes.get(i), query)) {
                shown.add(routes.get(i));
                visibleIndices.add(i);
            }
        }

        if (selectedIndex >= routes.size()) selectedIndex = -1;
        updateEditCard(selectedIndex >= 0 ? routes.get(selectedIndex) : null);

        if (shown.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(query.isEmpty() ? "暂无当前城市的收藏路线" : "没有匹配的收藏路线");
            empty.setGravity(Gravity.CENTER);
            empty.setTextSize(14);
            empty.setTextColor(getResources().getColor(R.color.qq_muted));
            empty.setPadding(0, dp(24), 0, dp(24));
            container.addView(empty);
            return;
        }

        for (int pos = 0; pos < shown.size(); pos++) {
            FavoriteRoute route = shown.get(pos);
            final int realIndex = visibleIndices.get(pos);

            View item = getLayoutInflater()
                    .inflate(R.layout.item_favorite_route, container, false);
            TextView label = item.findViewById(R.id.tvFavoriteLabel);
            TextView sub = item.findViewById(R.id.tvFavoriteRoute);
            label.setText(TextUtils.isEmpty(route.label)
                    ? route.start + " → " + route.end : route.label);
            sub.setText(route.start + " → " + route.end);

            item.setOnClickListener(v -> {
                selectedIndex = realIndex;
                updateEditCard(routes.get(realIndex));
                showRouteDialog(routes.get(realIndex), realIndex);
            });
            item.setOnLongClickListener(v -> {
                selectedIndex = realIndex;
                updateEditCard(routes.get(realIndex));
                showManageMenu(routes.get(realIndex), realIndex);
                return true;
            });
            container.addView(item);
        }
    }

    /**
     * 显示路线编辑对话框。
     *
     * @param route 路线 参数
     * @param index 索引
     */
    private void showRouteDialog(FavoriteRoute route, int index) {
        String[] options = {"修改", "删除", "取消"};
        new AlertDialog.Builder(this)
                .setTitle(route.start + " → " + route.end)
                .setItems(options, (dialog, which) -> {
                    if (which == 0) showEditDialog(route, index);
                    else if (which == 1) deleteRoute(index);
                })
                .show();
    }

    /**
     * 显示管理菜单。
     *
     * @param route 路线 参数
     * @param index 索引
     */
    private void showManageMenu(FavoriteRoute route, int index) {
        String[] options = {"上移", "下移", "修改", "删除"};
        new AlertDialog.Builder(this)
                .setTitle("管理收藏路线")
                .setItems(options, (dialog, which) -> {
                    if (which == 0) moveRoute(index, -1);
                    else if (which == 1) moveRoute(index, 1);
                    else if (which == 2) showEditDialog(route, index);
                    else if (which == 3) deleteRoute(index);
                })
                .show();
    }

    /**
     * 显示编辑对话框。
     *
     * @param route 路线 参数
     * @param index 索引
     */
    private void showEditDialog(FavoriteRoute route, int index) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(16), dp(16), dp(8));

        AutoCompleteTextView etStart = new AutoCompleteTextView(this);
        etStart.setAdapter(new FuzzyStationAdapter(this, StationUtils.getActiveStationList()));
        etStart.setThreshold(1);
        etStart.setHint("起点站");
        etStart.setText(route.start);
        layout.addView(etStart);

        AutoCompleteTextView etEnd = new AutoCompleteTextView(this);
        etEnd.setAdapter(new FuzzyStationAdapter(this, StationUtils.getActiveStationList()));
        etEnd.setThreshold(1);
        etEnd.setHint("终点站");
        etEnd.setText(route.end);
        layout.addView(etEnd);

        EditText etLabel = new EditText(this);
        etLabel.setHint("标签（可选）");
        etLabel.setText(route.label);
        layout.addView(etLabel);

        new AlertDialog.Builder(this)
                .setTitle("修改收藏路线")
                .setView(layout)
                .setPositiveButton("保存", (dialog, which) -> {
                    String start = etStart.getText().toString().trim();
                    String end = etEnd.getText().toString().trim();
                    String label = etLabel.getText().toString().trim();
                    if (start.isEmpty() || end.isEmpty()) {
                        Toast.makeText(this, "起点和终点不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    route.start = start;
                    route.end = end;
                    route.label = label;
                    routes.set(index, route);
                    saveRoutes();
                    refreshList();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 调整收藏路线顺序。
     *
     * @param index 索引
     * @param delta delta 参数
     */
    private void moveRoute(int index, int delta) {
        int target = index + delta;
        if (index < 0 || target < 0 || target >= routes.size()) return;
        FavoriteRoute route = routes.remove(index);
        routes.add(target, route);
        saveRoutes();
        refreshList();
    }

    /**
     * 删除收藏路线。
     *
     * @param index 索引
     */
    private void deleteRoute(int index) {
        new AlertDialog.Builder(this)
                .setTitle("删除收藏路线")
                .setMessage("确定删除吗？")
                .setPositiveButton("删除", (dialog, which) -> {
                    routes.remove(index);
                    saveRoutes();
                    refreshList();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 保存收藏路线。
     */
    private void saveRoutes() {
        List<FavoriteRoute> all = manager.loadRoutes();
        // 先移除当前城市的所有记录，再按当前排序写入
        all.removeIf(r -> !TextUtils.isEmpty(currentCity) && currentCity.equals(r.keyCity));
        all.addAll(routes);
        manager.saveRoutes(all);
    }

    /**
     * 把 dp 密度无关尺寸换算为屏幕像素。
     *
     * @param value 值
     * @return 计算得到的整数值
     */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
