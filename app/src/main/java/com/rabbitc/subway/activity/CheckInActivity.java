package com.rabbitc.subway.activity;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.AutoCompleteTextView;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.rabbitc.subway.R;
import com.rabbitc.subway.adapter.FuzzyStationAdapter;
import com.rabbitc.subway.data.CheckInRecord;
import com.rabbitc.subway.data.TripHistory;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.utils.CheckInManager;
import com.rabbitc.subway.utils.CheckInMarkdownExporter;
import com.rabbitc.subway.utils.StationUtils;
import com.rabbitc.subway.utils.TripHistoryManager;
import com.rabbitc.subway.utils.ImageUtils;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 站点打卡记录列表界面。
 *
 * <p>本界面只负责展示当前城市的打卡记录；新增打卡在 {@link AddCheckInActivity} 中完成。</p>
 */
public class CheckInActivity extends AppCompatActivity {
    private LinearLayout recordContainer;
    private TextView tvRecordCount;
    private TextView tvEmptyRecord;
    private TextView tvCurrentCity;
    private AutoCompleteTextView searchInput;
    private TextView tvLastExport;
    private CheckInManager checkInManager;

    /** 是否处于「批量删除」选择模式：为 true 时列表每行显示勾选框，点整行＝勾选而不是进详情。 */
    private boolean selecting = false;

    /** 已勾选的记录（按 sameAs 比对，不依赖视图下标）。 */
    private final List<CheckInRecord> selectedRecords = new ArrayList<>();

    private com.google.android.material.button.MaterialButton btnBatchDelete;
    private com.google.android.material.button.MaterialButton btnBatchCancel;

    private static final SimpleDateFormat DATE_FORMAT =
            /**
             * simpledate格式化。
             *
             * @return 处理结果
             */
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     */
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        // 列表页每次创建和恢复时都会重新读取记录，保证从编辑页返回后内容即时更新。
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_check_in);

        checkInManager = new CheckInManager(this);
        initViews();
        refreshRecordList();
    }

    /**
     * 生命周期回调：界面回到前台时恢复状态或刷新数据。
     */
    @Override
    protected void onResume() {
        // 其他页面可能新增、编辑或删除记录，因此恢复时不依赖旧的内存列表。
        super.onResume();
        refreshRecordList();
    }

    /**
     * 按 XML 布局 ID 查找并缓存视图引用。
     */
    private void initViews() {
        // 绑定操作按钮和筛选框；筛选文本变化时只重建当前城市的可见列表。
        Button btnBack = findViewById(R.id.btnBack);
        Button btnAdd = findViewById(R.id.btnAdd);
        Button btnClearAll = findViewById(R.id.btnClearAll);
        Button btnPlan = findViewById(R.id.btnPlan);
        tvRecordCount = findViewById(R.id.tvRecordCount);
        tvCurrentCity = findViewById(R.id.tvCurrentCity);
        searchInput = findViewById(R.id.searchInput);
        searchInput.setAdapter(new FuzzyStationAdapter(this, StationUtils.getActiveStationList()));
        searchInput.setThreshold(1);
        recordContainer = findViewById(R.id.recordContainer);
        tvEmptyRecord = findViewById(R.id.tvEmptyRecord);
        tvLastExport = findViewById(R.id.tvLastExport);

        btnBack.setOnClickListener(v -> finish());
        btnPlan.setOnClickListener(v -> startActivity(new Intent(this, MultiStopPlanActivity.class)));
        btnAdd.setOnClickListener(v ->
                startActivity(new Intent(this, AddCheckInActivity.class)));
        btnClearAll.setOnClickListener(v -> confirmClearAll());

        // 设计稿 10「当前定位」卡：附近站点交给站点探测器，手动输入跳到新增打卡的手动补卡区。
        findViewById(R.id.btnNearbyCheckIn).setOnClickListener(v ->
                startActivity(new Intent(this, StationDetectorActivity.class)));
        findViewById(R.id.btnManualCheckIn).setOnClickListener(v ->
                startActivity(new Intent(this, AddCheckInActivity.class)
                        .putExtra(AddCheckInActivity.EXTRA_FOCUS_MANUAL, true)));

        findViewById(R.id.btnExportAll).setOnClickListener(v -> exportMarkdown(false));
        findViewById(R.id.btnExportMonth).setOnClickListener(v -> exportMarkdown(true));

        // 批量删除：同一个按钮先进入「选择模式」，再点一次＝删除已勾选的记录
        btnBatchDelete = findViewById(R.id.btnBatchDelete);
        btnBatchCancel = findViewById(R.id.btnBatchCancel);
        btnBatchDelete.setOnClickListener(v -> {
            if (!selecting) {
                setSelecting(true);
            } else {
                confirmBatchDelete();
            }
        });
        btnBatchCancel.setOnClickListener(v -> setSelecting(false));

        String last = getSharedPreferences("checkin_export", MODE_PRIVATE)
                .getString("last_md_export", null);
        if (last != null) tvLastExport.setText(last);

        searchInput.addTextChangedListener(new TextWatcher() {
            /**
             * TextWatcher 回调：文本变化前触发。
             *
             * @param s s 参数
             * @param start 起点站
             * @param count 统计 参数
             * @param after 之后 参数
             */
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            /**
             * TextWatcher 回调：文本正在变化时触发。
             *
             * @param s s 参数
             * @param start 起点站
             * @param before 之前 参数
             * @param count 统计 参数
             */
            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                refreshRecordList();
            }

            /**
             * TextWatcher 回调：文本变化完成后触发。
             *
             * @param s s 参数
             */
            @Override
            public void afterTextChanged(Editable s) {
            }
        });
    }

    /**
     * 刷新打卡记录列表。
     */
    private void refreshRecordList() {
        // 先按城市隔离数据，再按站点关键词过滤，避免切换城市后误显示其他城市记录。
        String currentCity = DataCache.getInstance().getKeyCity();
        if (TextUtils.isEmpty(currentCity)) {
            currentCity = "";
        }
        tvCurrentCity.setVisibility(View.VISIBLE);
        tvCurrentCity.setText("当前城市：" + (TextUtils.isEmpty(currentCity) ? "未知" : currentCity));
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.getDefault());
        List<CheckInRecord> records = checkInManager.loadRecords();
        List<CheckInRecord> visible = new ArrayList<>();
        for (CheckInRecord record : records) {
            String recordCity = TextUtils.isEmpty(record.city) ? currentCity : record.city;
            if (!recordCity.equals(currentCity)) {
                continue;
            }
            if (!TextUtils.isEmpty(query)) {
                String station = record.station == null ? "" : record.station.toLowerCase(Locale.getDefault());
                if (!station.contains(query)) {
                    continue;
                }
            }
            visible.add(record);
        }
        recordContainer.removeAllViews();
        // 标题固定在 XML，记录条数单独作为卡片底部的 meta 行（设计稿 10）。
        tvRecordCount.setText(String.format(Locale.getDefault(),
                "共 %d 条打卡记录", visible.size()));

        if (visible.isEmpty()) {
            tvEmptyRecord.setVisibility(View.VISIBLE);
            return;
        }
        tvEmptyRecord.setVisibility(View.GONE);

        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < visible.size(); i++) {
            CheckInRecord record = visible.get(i);
            View item = inflater.inflate(R.layout.item_checkin_record, recordContainer, false);

            TextView tvCity = item.findViewById(R.id.tvCheckInCity);
            TextView tvName = item.findViewById(R.id.tvStationName);
            TextView tvTime = item.findViewById(R.id.tvCheckInTime);
            TextView tvDate = item.findViewById(R.id.tvCheckInDate);
            TextView tvNote = item.findViewById(R.id.tvCheckInNote);
            ImageView ivImage = item.findViewById(R.id.ivCheckInImage);
            TextView btnDelete = item.findViewById(R.id.btnDelete);
            TextView btnEdit = item.findViewById(R.id.btnEdit);

            String recordCity = TextUtils.isEmpty(record.city) ? (TextUtils.isEmpty(DataCache.getInstance().getKeyCity()) ? "未知" : DataCache.getInstance().getKeyCity()) : record.city;
            tvCity.setText("" + recordCity);
            tvName.setText(record.station);
            tvTime.setText(DATE_FORMAT.format(new Date(record.timestamp)));

            if (!TextUtils.isEmpty(record.date)) {
                tvDate.setVisibility(View.VISIBLE);
                tvDate.setText("" + record.date);
            } else {
                tvDate.setVisibility(View.GONE);
            }

            if (!TextUtils.isEmpty(record.note)) {
                tvNote.setVisibility(View.VISIBLE);
                String shortNote = record.note.length() > 15
                        ? record.note.substring(0, 15) + "..."
                        : record.note;
                tvNote.setText("" + shortNote);
            } else {
                tvNote.setVisibility(View.GONE);
            }

            List<String> images = record.images != null && !record.images.isEmpty()
                    ? record.images
                    : (!TextUtils.isEmpty(record.imageBase64)
                        ? java.util.Collections.singletonList(record.imageBase64)
                        : new ArrayList<>());

            // 兼容旧记录只有 imageBase64 的格式，并将首图作为列表缩略图。
            if (!images.isEmpty()) {
                Bitmap bitmap = ImageUtils.decodeBase64(images.get(0));
                if (bitmap != null) {
                    ivImage.setImageBitmap(bitmap);
                    ivImage.setVisibility(View.VISIBLE);
                }
            } else {
                ivImage.setVisibility(View.GONE);
            }

            // 删除时不能使用过滤列表索引，需通过 sameAs 在全量记录中定位真实条目。
            final CheckInRecord target = record;
            CheckBox cbSelect = item.findViewById(R.id.cbCheckInSelect);
            boolean checked = isSelected(target);

            if (selecting) {
                // 选择模式下：整行点按＝勾选/取消，单条的「修改/删除」先藏起来，避免误触
                cbSelect.setVisibility(View.VISIBLE);
                cbSelect.setChecked(checked);
                // 背景带一点选中态，不然只有小勾框不容易看出勾了哪几行
                item.setAlpha(checked ? 1f : 0.75f);
                btnEdit.setVisibility(View.GONE);
                btnDelete.setVisibility(View.GONE);
                item.setOnClickListener(v -> {
                    if (isSelected(target)) {
                        removeSelected(target);
                    } else {
                        selectedRecords.add(target);
                    }
                    refreshRecordList();
                });
            } else {
                cbSelect.setVisibility(View.GONE);
                item.setAlpha(1f);
                btnEdit.setVisibility(View.VISIBLE);
                btnDelete.setVisibility(View.VISIBLE);
                item.setOnClickListener(v -> {
                    Intent intent = new Intent(this, CheckInDetailActivity.class);
                    intent.putExtra(CheckInDetailActivity.EXTRA_RECORD, target);
                    startActivity(intent);
                });
            }
            btnEdit.setOnClickListener(v -> {
                Intent intent = new Intent(this, EditCheckInActivity.class);
                intent.putExtra(EditCheckInActivity.EXTRA_RECORD, target);
                startActivity(intent);
            });
            btnDelete.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("删除打卡记录")
                    .setMessage("确定删除这条打卡记录吗？")
                    .setPositiveButton("删除", (dialog, which) -> {
                        List<CheckInRecord> all = checkInManager.loadRecords();
                        int removeIndex = -1;
                        for (int j = 0; j < all.size(); j++) {
                            if (all.get(j).sameAs(target)) {
                                removeIndex = j;
                                break;
                            }
                        }
                        if (removeIndex >= 0) {
                            checkInManager.removeRecord(removeIndex);
                            refreshRecordList();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show());

            recordContainer.addView(item);
        }
    }

    /** 导出打卡记录为 Markdown 文档；monthOnly 为 true 时只导出本月。 */
    private void exportMarkdown(boolean monthOnly) {
        List<CheckInRecord> records = checkInManager.loadRecords();
        if (records.isEmpty()) {
            Toast.makeText(this, "暂无打卡记录可导出", Toast.LENGTH_SHORT).show();
            return;
        }
        List<CheckInRecord> target = records;
        if (monthOnly) {
            String month = new SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(new Date());
            target = new ArrayList<>();
            for (CheckInRecord r : records) {
                String d = (r.date == null || r.date.isEmpty())
                        ? new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date(r.timestamp))
                        : r.date;
                if (d.startsWith(month)) target.add(r);
            }
            if (target.isEmpty()) {
                Toast.makeText(this, "本月没有打卡记录", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        java.io.File file = CheckInMarkdownExporter.export(this, target, monthOnly);
        if (file != null) {
            tvLastExport.setText(file.getName());
            getSharedPreferences("checkin_export", MODE_PRIVATE).edit()
                    .putString("last_md_export", file.getName()).apply();
            Toast.makeText(this, "已导出：" + file.getAbsolutePath(), Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmClearAll() {        // 清空操作不可逆，必须由用户确认后再持久化删除并刷新界面。
        new AlertDialog.Builder(this)
                .setTitle("清空打卡记录")
                .setMessage("确定要删除全部打卡记录吗？此操作不可恢复。")
                .setPositiveButton("清空", (dialog, which) -> {
                    checkInManager.clearAll();
                    refreshRecordList();
                    Toast.makeText(this, "已清空全部记录", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 批量删除 ====================

    /**
     * 判断是否处于选中态。
     *
     * @param record 记录 参数
     * @return 是否满足条件
     */
    private boolean isSelected(CheckInRecord record) {
        for (CheckInRecord r : selectedRecords) {
            if (r.sameAs(record)) return true;
        }
        return false;
    }

    /**
     * 移除选中项。
     *
     * @param record 记录 参数
     */
    private void removeSelected(CheckInRecord record) {
        for (int i = selectedRecords.size() - 1; i >= 0; i--) {
            if (selectedRecords.get(i).sameAs(record)) selectedRecords.remove(i);
        }
    }

    /** 切换选择模式。退出时清空已勾选项，避免下次进入时残留上次的选择。 */
    private void setSelecting(boolean on) {
        selecting = on;
        if (!on) selectedRecords.clear();
        btnBatchCancel.setVisibility(on ? View.VISIBLE : View.GONE);
        btnBatchDelete.setText(on ? "删除所选" : "批量删除");
        refreshRecordList();
    }

    /**
     * 弹出批量删除二次确认。
     */
    private void confirmBatchDelete() {
        if (selectedRecords.isEmpty()) {
            Toast.makeText(this, "先点要删除的记录", Toast.LENGTH_SHORT).show();
            return;
        }
        int n = selectedRecords.size();
        List<CheckInRecord> targets = new ArrayList<>(selectedRecords);
        new AlertDialog.Builder(this)
                .setTitle("⚠ 批量删除打卡记录")
                .setMessage("确定删除选中的 " + n + " 条打卡记录吗？此操作不可恢复。")
                .setPositiveButton("删除", (dialog, which) -> {
                    int removed = checkInManager.removeRecords(targets);
                    setSelecting(false);
                    Toast.makeText(this, "已删除 " + removed + " 条记录", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
