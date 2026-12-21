package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.rabbitc.subway.R;
import com.rabbitc.subway.algorithm.MetroGraph;
import com.rabbitc.subway.algorithm.TimeCalculator;
import com.rabbitc.subway.adapter.RouteSegmentAdapter;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.PathResult;
import com.rabbitc.subway.data.RouteSegment;
import com.rabbitc.subway.data.SearchWeight;
import com.rabbitc.subway.data.TripHistory;
import com.rabbitc.subway.utils.AmapGeo;
import com.rabbitc.subway.utils.CoordinateUtils;
import com.rabbitc.subway.utils.LocationHelper;
import com.rabbitc.subway.utils.TripHistoryManager;
import com.rabbitc.subway.utils.WidgetUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 单次通勤距离计算页面。
 *
 * <p>把家庭位置和公司地址转换为最近地铁站后，计算地铁距离、耗时、
 * 换乘次数及票价。</p>
 */
public class CommuteDistanceActivity extends AppCompatActivity {

    private EditText companyAddressInput;
    private TextView tvResult;
    private ListView commuteRouteList;
    private TextView tvCommuteDistance;
    private TextView tvCommuteTime;
    private TextView tvCommuteTransfers;
    private TextView tvCommuteFare;

    /** 住处配置来自设置页（commute_settings）：最近地铁站 + 步行距离，页面里只读。 */
    private String homeStation = "";
    private double homeWalkingMeters = 0;
    private double homeLon = Double.NaN;
    private double homeLat = Double.NaN;

    /** 初始化地址、定位、计算按钮和结果列表。 */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_commute_distance);

        Button btnBack = findViewById(R.id.btnBack);
        btnBack.setOnClickListener(v -> finish());

        companyAddressInput = findViewById(R.id.companyAddressInput);
        tvResult = findViewById(R.id.tvResult);
        commuteRouteList = findViewById(R.id.commuteRouteList);
        tvCommuteDistance = findViewById(R.id.tvCommuteDistance);
        tvCommuteTime = findViewById(R.id.tvCommuteTime);
        tvCommuteTransfers = findViewById(R.id.tvCommuteTransfers);
        tvCommuteFare = findViewById(R.id.tvCommuteFare);

        Button btnCalculate = findViewById(R.id.btnCalculate);
        btnCalculate.setOnClickListener(v -> calculate());

        findViewById(R.id.btnBatchCalc).setOnClickListener(v -> {
            startActivity(new Intent(this, CommuteActivity.class));
        });

        loadHomeFromPrefs();
    }

    // ==================== 住处配置（设置页写入，这里只读） ====================

    /**
     * 返回住处配置的 SharedPreferences。
     *
     * @return SharedPreferences 实例
     */
    private SharedPreferences homePrefs() {
        /**
         * 获取sharedpreferences。
         *
         * @param MODE_PRIVATE mode_private 参数
         * @return 处理结果
         */
        return getSharedPreferences("commute_settings", MODE_PRIVATE);
    }

    /**
     * 从偏好设置加载住处。
     */
    private void loadHomeFromPrefs() {
        SharedPreferences p = homePrefs();
        homeStation = p.getString("home_station", "").trim();
        try {
            homeWalkingMeters = Double.parseDouble(p.getString("home_distance", "").trim());
        } catch (NumberFormatException e) {
            homeWalkingMeters = 0;
        }
        try {
            homeLon = Double.parseDouble(p.getString("home_lon", "").trim());
            homeLat = Double.parseDouble(p.getString("home_lat", "").trim());
        } catch (NumberFormatException e) {
            homeLon = homeLat = Double.NaN;
        }
    }

    /**
     * 保存companyaddress。
     */
    private void saveCompanyAddress() {
        homePrefs().edit()
                .putString("company_address", companyAddressInput.getText().toString().trim())
                .apply();
    }

    /** 校验输入、调用地理编码服务并异步计算通勤路线。 */
    @SuppressLint("SetTextI18n")
    private void calculate() {
        String companyAddress = companyAddressInput.getText().toString().trim();

        if (TextUtils.isEmpty(homeStation)) {
            Toast.makeText(this, "请先在设置页配置住处位置（最近地铁站和步行距离）", Toast.LENGTH_LONG).show();
            return;
        }
        if (TextUtils.isEmpty(companyAddress)) {
            Toast.makeText(this, "请输入公司详细地址", Toast.LENGTH_SHORT).show();
            return;
        }
        SharedPreferences prefs = getSharedPreferences("amap_settings", MODE_PRIVATE);
        String apiKey = prefs.getString("amap_api_key", "").trim();
        if (TextUtils.isEmpty(apiKey)) {
            // 家这一侧没有 Key 也能用（手填站名 + 步行距离），但公司地址必须地理编码
            Toast.makeText(this, "未设置高德 API Key，无法解析公司地址；可在设置页填 Key",
                    Toast.LENGTH_LONG).show();
            return;
        }

        tvResult.setText("正在解析公司地址...");
        saveCompanyAddress();                // 公司地址记下来，下次免重填
        final String finalApiKey = apiKey;
        final String finalHomeStation = homeStation;
        final double finalHomeLon = homeLon;
        final double finalHomeLat = homeLat;
        final double finalHomeWalking = homeWalkingMeters;
        final float walkSpeed = AmapGeo.walkSpeed(homePrefs());

        new Thread(() -> {
            double[] companyCoord = AmapGeo.resolveAddress(companyAddress, DataCache.getInstance().getKeyCity(), finalApiKey);
            if (companyCoord == null) {
                runOnUiThread(() -> tvResult.setText("公司地址解析失败"));
                return;
            }

            LocationHelper.NearbyStation homeNearest;
            if (!TextUtils.isEmpty(finalHomeStation)) {
                Map<String, double[]> coords = DataCache.getInstance().getStationCoords();
                double[] stationCoord = coords != null ? coords.get(finalHomeStation) : null;
                if (stationCoord == null) {
                    runOnUiThread(() -> tvResult.setText("找不到家附近站点：" + finalHomeStation));
                    return;
                }
                homeNearest = new LocationHelper.NearbyStation(finalHomeStation, finalHomeWalking);
            } else {
                homeNearest = LocationHelper.findNearestStationGcj(finalHomeLon, finalHomeLat);
            }

            LocationHelper.NearbyStation companyNearest =
                    LocationHelper.findNearestStationGcj(companyCoord[0], companyCoord[1]);
            if (homeNearest == null || companyNearest == null) {
                runOnUiThread(() -> tvResult.setText("未找到附近地铁站"));
                return;
            }

            Map<String, double[]> coords = DataCache.getInstance().getStationCoords();
            double[] homeCoord = coords != null ? coords.get(homeNearest.name) : null;
            double[] companyStationCoord = coords != null ? coords.get(companyNearest.name) : null;
            double stationDistance = (homeCoord != null && companyStationCoord != null)
                    ? CoordinateUtils.haversineDistance(homeCoord[0], homeCoord[1],
                        companyStationCoord[0], companyStationCoord[1])
                    : 0;

            String result;
            if (homeNearest.name.equals(companyNearest.name) || stationDistance <= 0) {
                runOnUiThread(() -> {
                    tvCommuteDistance.setText("0千米");
                    tvCommuteTime.setText("0分钟");
                    tvCommuteTransfers.setText("0次换乘");
                    tvCommuteFare.setText("0元");
                });
                result = "" + homeNearest.name + "→" + companyNearest.name
                        + "\n无需乘坐地铁（请参考步行方案）";
                TripHistory sameStation = new TripHistory(homeNearest.name, companyNearest.name, System.currentTimeMillis());
                sameStation.city = DataCache.getInstance().getKeyCity();
                sameStation.distanceKm = 0;
                sameStation.transfers = 0;
                sameStation.fare = 0;
                sameStation.timeMinutes = 0;
                sameStation.mode = "通勤查询";
                sameStation.stations = new ArrayList<>();
                sameStation.pathNodes = new ArrayList<>();
                sameStation.segments = new ArrayList<>();
                runOnUiThread(() -> commuteRouteList.setAdapter(null));
                /**
                 * 行程历史manager。
                 *
                 * @param this this 参数
                 * @return 处理结果
                 */
                new TripHistoryManager(this).addRecord(sameStation);
            } else {
                DataCache cache = DataCache.getInstance();
                MetroGraph graph = new MetroGraph();
                graph.buildGraphs(cache.getMetroData(), cache.getKeyCity());
                SearchWeight weight = new SearchWeight(0, 0, 1000, 1, 0);
                PathResult path = graph.findTransferPath(homeNearest.name, companyNearest.name, weight);
                if (path == null || path.transfers == -1) {
                    result = "两个地铁站之间未找到可用地铁线路";
                    runOnUiThread(() -> commuteRouteList.setAdapter(null));
                } else {
                    List<RouteSegment> segments = graph.getRouteSegments(path.path);
                    double metroDistance = graph.computePathDistance(path.path);
                    double timeMinutes = TimeCalculator.computeTotalTime(path.path, graph, weight, System.currentTimeMillis()) / 60.0;
                    int stationCount = graph.getUniqueStationCount(path.path) - 1;

                result = "" + homeNearest.name + "（步行 " + CoordinateUtils.formatDistance(homeNearest.distanceMeters)
                        + " / 约 " + AmapGeo.walkMinutes(homeNearest.distanceMeters, walkSpeed) + " 分钟）"
                        + "→" + companyNearest.name + "（步行 " + CoordinateUtils.formatDistance(companyNearest.distanceMeters)
                        + " / 约 " + AmapGeo.walkMinutes(companyNearest.distanceMeters, walkSpeed) + " 分钟）";
                    final List<RouteSegment> finalSegments = segments;
                    runOnUiThread(() -> {
                        commuteRouteList.setAdapter(new RouteSegmentAdapter(this, finalSegments));
                        tvCommuteDistance.setText(String.format(Locale.US, "%.1f千米", metroDistance));
                        tvCommuteTime.setText(String.format(Locale.US, "%.1f分钟", timeMinutes));
                        tvCommuteTransfers.setText(path.transfers + "次换乘");
                        tvCommuteFare.setText(String.format(Locale.US, "%.0f元", path.totalMoney));
                        WidgetUtils.setListViewHeightBasedOnChildren(commuteRouteList);
                    });

                    TripHistory record = new TripHistory(homeNearest.name, companyNearest.name, System.currentTimeMillis());
                    record.city = cache.getKeyCity();
                    record.distanceKm = metroDistance;
                    record.transfers = path.transfers;
                    record.fare = path.totalMoney;
                    record.timeMinutes = timeMinutes;
                    record.specialMoney = path.specialMoney;
                    record.stationCount = stationCount;
                    record.mode = "通勤查询";
                    record.stations = new ArrayList<>();
                    for (String node : path.path) {
                        String[] parts = node.split("\\|");
                        if (parts.length >= 2) record.stations.add(parts[1]);
                    }
                    record.pathNodes = new ArrayList<>(path.path);
                    record.segments = new ArrayList<>(segments);
                    /**
                     * 行程历史manager。
                     *
                     * @param this this 参数
                     * @return 处理结果
                     */
                    new TripHistoryManager(this).addRecord(record);
                }
            }

            final String finalResult = result;
            runOnUiThread(() -> tvResult.setText(finalResult));
        }).start();
    }




}
