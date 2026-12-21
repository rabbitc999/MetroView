package com.rabbitc.subway.view;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

import androidx.annotation.NonNull;

import com.rabbitc.subway.R;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.LineDirection;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.LineGeometry;
import com.rabbitc.subway.data.json.MetroData;
import com.rabbitc.subway.data.json.SegmentType;
import com.rabbitc.subway.data.json.SpecialLineRule;
import com.rabbitc.subway.utils.FutureMode;
import com.rabbitc.subway.utils.GraphKeyUtils;
import com.rabbitc.subway.utils.GraphicsViewUtils;
import com.rabbitc.subway.utils.LineTagUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 单条线路的示意图视图，用于显示线路走向、站点及高亮。
 * <p>
 * 自动适配坐标范围，支持未来（规划）线路灰色显示。
 * 以当前显示的线路为基准划定区域：落在区域内的其他线路用 50% 透明度淡显，
 * 且同样沿各自的真实线位绘制（有实测轨道就不会画成站点插值的示意线），
 * 当前线路上的换乘站用黄点标出。
 * </p>
 */
@SuppressLint("ViewConstructor")
public class LineMapView extends View {

    // ==================== 常量 ====================
    private static final float LINE_STROKE_WIDTH = 8f;
    /** 其他线路比当前线路略细，避免喧宾夺主。 */
    private static final float CONTEXT_STROKE_WIDTH = 6f;
    /** 其他线路 10% 透明度。 */
    private static final int CONTEXT_ALPHA = 26;
    /**
     * 背景线路取点时的最小像素间距：OSM 轨道顶点非常密，屏幕距离不到 1px 时
     * 丢掉后画出来一模一样，却能让整张背景网的点数降一个量级。
     */
    private static final float CONTEXT_MIN_POINT_GAP = 0.75f;
    private static final float HIGHLIGHT_CIRCLE_RADIUS = 10f;
    private static final int SMOOTH_SEGMENTS = 12;
    /** 换乘站黄点半径，略大于线宽以便压在线上也能看清。 */
    private static final float TRANSFER_DOT_RADIUS = 7f;
    private static final float TRANSFER_DOT_RING = 2f;
    private static final int TRANSFER_DOT_COLOR = 0xFFFFC107;

    // 叠加层（高架/地面空心胶囊 + 独立计费轨道）宽度：按 map.js 的
    // 线宽 1.2 : 底 1.9 : 芯 1.05 比例换算到主线 8f 的画布。
    private static final float OVERLAY_CASING_WIDTH = 10.5f;
    private static final float OVERLAY_CORE_WIDTH = 5f;
    private static final float FARE_CASING_WIDTH = 9f;
    private static final float FARE_CORE_WIDTH = 4f;
    /**
     * 叠加层内芯混入白色的比例：内芯若用线路本色，就跟下面的线色底完全同色、
     * 等于看不见；纯白又会把线路从中间劈断，看不出这段属于哪条线。
     * 取「本线色的浅色调」：既一眼看出属于哪条线，又保留双线轨道的观感。
     * 与 map.js 的 OVERLAY_CORE_TINT 保持一致。
     */
    private static final float OVERLAY_CORE_TINT = 0.5f;

    // ==================== 成员变量 ====================
    private final List<LineDirection> directions;
    private final Map<String, double[]> coords;
    private final int lineColor;                 // 线路默认颜色
    /** 线级实测轨道图（§13）。null = 城市还没生成轨道，走原有站坐标插值。 */
    private final LineGeometry geometry;
    private String highlightedStation = null;

    // 轨道几何索引（进入 onDraw 时惰性建立）：按 "from|to" 取 span、按 id 取轨道累计里程。
    // 当前线路与背景线路各持一份 TrackIndex——背景线路也因此能沿自己的实测轨道走。
    private TrackIndex ownIndex;
    /** 背景线路的轨道索引，按线路 ID 缓存；数据对象被替换（换城市/重载）时整体失效。 */
    private final Map<String, TrackIndex> contextIndexes = new HashMap<>();
    private MetroData indexSource;

    // 绘制缓存：边界及变换参数
    private double drawMinLon = 0, drawMaxLon = 0;
    private double drawMinLat = 0, drawMaxLat = 0;
    private float scale = 0;
    private float offsetX = 0, offsetY = 0;

    // 背景线路与换乘站缓存：尺寸变化或首次绘制时重建，避免每帧遍历整张路网
    private final List<Path> contextPaths = new ArrayList<>();
    private final List<Integer> contextColors = new ArrayList<>();
    private final List<PointF> transferDots = new ArrayList<>();
    private int cacheWidth = -1, cacheHeight = -1;

    // ==================== Paint 对象（复用） ====================
    private final Paint mainLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint contextLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint transferDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint transferRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overlayCasingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overlayCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fareCasingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fareCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // ==================== 构造方法 ====================
    /**
     * 构造单线路示意图视图。
     *
     * @param context    上下文
     * @param directions 线路方向列表
     * @param coords     站点名称到经纬度坐标的映射
     * @param lineColor  线路默认颜色
     */
    public LineMapView(Context context, List<LineDirection> directions,
                       Map<String, double[]> coords, int lineColor) {
        this(context, directions, coords, lineColor, null);
    }

    /**
     * 构造单线路示意图视图（带线级实测轨道图）。
     *
     * @param context    上下文
     * @param directions 线路方向列表
     * @param coords     站点名称到经纬度坐标的映射
     * @param lineColor  线路默认颜色
     * @param geometry   线级轨道图；null 时按站坐标插值（与老数据一致）
     */
    public LineMapView(Context context, List<LineDirection> directions,
                       Map<String, double[]> coords, int lineColor,
                       LineGeometry geometry) {
        super(context);
        this.directions = directions;
        this.coords = coords;
        this.lineColor = lineColor;
        this.geometry = geometry;
        initPaints();
    }

    // ==================== 初始化 Paint ====================
    /**
     * 初始化paints。
     */
    private void initPaints() {
        // 主线画笔（粗线）
        mainLinePaint.setColor(lineColor);
        mainLinePaint.setStrokeWidth(LINE_STROKE_WIDTH);
        mainLinePaint.setStyle(Paint.Style.STROKE);
        // 折线模式的拐角靠圆角连接抹平，默认 MITER 会在尖角处甩出长刺
        mainLinePaint.setStrokeJoin(Paint.Join.ROUND);
        mainLinePaint.setStrokeCap(Paint.Cap.ROUND);

        // 区域内其他线路画笔（半透明，颜色按各自线路取；透明度在绘制时按色值拼）
        contextLinePaint.setStrokeWidth(CONTEXT_STROKE_WIDTH);
        contextLinePaint.setStyle(Paint.Style.STROKE);
        contextLinePaint.setStrokeJoin(Paint.Join.ROUND);

        // 换乘站黄点：白圈打底，压在彩色线路上仍然醒目
        transferDotPaint.setColor(TRANSFER_DOT_COLOR);
        transferDotPaint.setStyle(Paint.Style.FILL);
        transferRingPaint.setColor(Color.WHITE);
        transferRingPaint.setStyle(Paint.Style.FILL);

        // 高亮画笔（填充圆）
        highlightPaint.setColor(Color.RED);
        highlightPaint.setStyle(Paint.Style.FILL);

        // 叠加层画笔：色底胶囊（同线色）+ 浅色芯，画在主线之上
        overlayCasingPaint.setColor(lineColor);
        overlayCasingPaint.setStyle(Paint.Style.STROKE);
        overlayCasingPaint.setStrokeWidth(OVERLAY_CASING_WIDTH);
        overlayCasingPaint.setStrokeCap(Paint.Cap.ROUND);
        overlayCasingPaint.setStrokeJoin(Paint.Join.ROUND);
        overlayCorePaint.setColor(tintColor(lineColor, OVERLAY_CORE_TINT));
        overlayCorePaint.setStyle(Paint.Style.STROKE);
        overlayCorePaint.setStrokeWidth(OVERLAY_CORE_WIDTH);
        overlayCorePaint.setStrokeCap(Paint.Cap.ROUND);
        overlayCorePaint.setStrokeJoin(Paint.Join.ROUND);
        // 内芯不要纯色实心，85% 不透明度与 map.js 的叠加层口径一致
        overlayCorePaint.setAlpha(217);

        // 独立计费段画笔：线色底 + 本线色浅调内芯（轨道样式，与官方图例「市郊铁路」一致）
        fareCasingPaint.setColor(lineColor);
        fareCasingPaint.setStyle(Paint.Style.STROKE);
        fareCasingPaint.setStrokeWidth(FARE_CASING_WIDTH);
        fareCasingPaint.setStrokeCap(Paint.Cap.ROUND);
        fareCasingPaint.setStrokeJoin(Paint.Join.ROUND);
        fareCorePaint.setColor(tintColor(lineColor, OVERLAY_CORE_TINT));
        fareCorePaint.setStyle(Paint.Style.STROKE);
        fareCorePaint.setStrokeWidth(FARE_CORE_WIDTH);
        fareCorePaint.setStrokeCap(Paint.Cap.ROUND);
        fareCorePaint.setStrokeJoin(Paint.Join.ROUND);
        fareCorePaint.setAlpha(217);
    }

    /**
     * 取线路色的浅色调：向白色混合。
     *
     * @param color        线路本色
     * @param towardWhite  混入白色的比例，0 = 原色，1 = 纯白
     * @return 同色相的浅色
     */
    private static int tintColor(int color, float towardWhite) {
        float t = Math.max(0f, Math.min(1f, towardWhite));
        int r = Math.round(Color.red(color) + (255 - Color.red(color)) * t);
        int g = Math.round(Color.green(color) + (255 - Color.green(color)) * t);
        int b = Math.round(Color.blue(color) + (255 - Color.blue(color)) * t);
        return Color.rgb(r, g, b);
    }

    // ==================== 公共 API ====================
    /**
     * 高亮显示指定站点（红色圆圈）。
     *
     * @param stationName 站点名称
     */
    public void highlightStation(String stationName) {
        this.highlightedStation = stationName;
        invalidate();
    }

    // ==================== 绘制主流程 ====================
    /**
     * 绘制单线路示意图的主流程，按顺序执行：
     * <ol>
     * <li>计算数据边界（经纬度范围）</li>
     * <li>计算屏幕变换参数（缩放、偏移）</li>
     * <li>绘制区域内其他线路（50% 透明，作为背景）</li>
     * <li>绘制当前线路（粗线，未来线路灰色显示）</li>
     * <li>绘制换乘站黄点</li>
     * <li>绘制高亮站点（红色圆圈 + 文字标签）</li>
     * </ol>
     *
     * @param canvas 画布对象
     * @see #computeBounds()
     * @see #computeTransformParams()
     * @see #drawContextLines(Canvas)
     * @see #drawLines(Canvas)
     * @see #drawTransferDots(Canvas)
     * @see #drawHighlight(Canvas)
     */
    @Override
    @SuppressLint("DrawAllocation")
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (directions == null || directions.isEmpty() || coords == null || coords.isEmpty()) {
            return;
        }

        // 1. 计算数据边界
        computeBounds();

        // 2. 计算变换参数
        computeTransformParams();

        // 3. 缓存背景线路与换乘站（尺寸变化时重建）
        if (cacheWidth != getWidth() || cacheHeight != getHeight()) {
            buildContext();
            cacheWidth = getWidth();
            cacheHeight = getHeight();
        }

        // 4. 区域内其他线路 → 当前线路 → 换乘站 → 高亮站点
        drawContextLines(canvas);
        drawLines(canvas);
        drawTransferDots(canvas);
        drawHighlight(canvas);
    }

    // ==================== 边界计算 ====================
    /**
     * 计算bounds。
     */
    private void computeBounds() {
        // 仅统计有坐标的站点；缺失坐标不会影响其他方向的边界计算。
        double minLon = Double.MAX_VALUE, maxLon = -Double.MAX_VALUE;
        double minLat = Double.MAX_VALUE, maxLat = -Double.MAX_VALUE;

        for (LineDirection dir : directions) {
            for (String station : dir.stations) {
                double[] c = coords.get(station);
                if (c != null) {
                    if (c[0] < minLon) minLon = c[0];
                    if (c[0] > maxLon) maxLon = c[0];
                    if (c[1] < minLat) minLat = c[1];
                    if (c[1] > maxLat) maxLat = c[1];
                }
            }
        }

        if (minLon == Double.MAX_VALUE) return;

        double lonRange = Math.max(maxLon - minLon, 0.001);
        double latRange = Math.max(maxLat - minLat, 0.001);
        double marginLon = lonRange * 0.1;
        double marginLat = latRange * 0.1;

        drawMinLon = minLon - marginLon;
        drawMaxLon = maxLon + marginLon;
        drawMinLat = minLat - marginLat;
        drawMaxLat = maxLat + marginLat;
    }

    // ==================== 变换参数计算 ====================
    /**
     * 计算transformparams。
     */
    private void computeTransformParams() {
        // 经度和纬度分别计算缩放比例，取较小值以完整容纳线路并保持居中。
        int width = getWidth();
        int height = getHeight();
        if (width == 0 || height == 0) return;

        double lonRange = (drawMaxLon - drawMinLon) * 1.1;
        double latRange = (drawMaxLat - drawMinLat) * 1.1;

        float scaleX = (float) (width / lonRange);
        float scaleY = (float) (height / latRange);
        scale = Math.min(scaleX, scaleY);

        float contentWidth = (float) (lonRange * scale);
        float contentHeight = (float) (latRange * scale);
        offsetX = (width - contentWidth) / 2f;
        offsetY = (height - contentHeight) / 2f;
    }

    // ==================== 背景线路 / 换乘站缓存 ====================
    /**
     * 按当前显示线路的坐标范围，收集区域内其他线路的绘制路径与换乘站位置。
     * <p>
     * 「基于显示的线路」：区域由当前线路（含全部方向）的经纬度范围决定，
     * 只有当其他线路的走向真正落进这块区域时才淡显，不会把整张路网都摊上来。
     * </p>
     */
    private void buildContext() {
        contextPaths.clear();
        contextColors.clear();
        transferDots.clear();
        if (scale <= 0 || getWidth() == 0 || getHeight() == 0) return;

        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        RectF region = new RectF(0, 0, getWidth(), getHeight());

        // 当前线路的线路 ID：这些方向属于「当前线路」，不参与淡显
        Set<String> ownLines = new HashSet<>();
        for (LineDirection dir : directions) {
            if (dir.lineID != null) ownLines.add(dir.lineID);
        }

        Map<String, List<String>> dirStations = cache.getDirStations();
        Map<String, String> lineColors = cache.getLineColorMap();
        Map<String, Boolean> allFuture = cache.getAllFutureMap();
        Map<String, Boolean> dirFuture = cache.getDirFutureMap();
        if (dirStations != null) {
            // 同一条线路的正反两个方向几何重合，只画一条
            Set<String> drawnShapes = new HashSet<>();
            for (Map.Entry<String, List<String>> entry : dirStations.entrySet()) {
                String dirKey = entry.getKey();
                String lineId = GraphKeyUtils.getLineIdFromDirKey(dirKey);
                if (lineId == null || ownLines.contains(lineId)) continue;

                List<String> stations = entry.getValue();
                if (stations == null || stations.size() < 2) continue;

                // 未来线路在「未来模式」关闭时不显示，与规划逻辑保持一致
                if (!FutureMode.isEnabled() && Boolean.TRUE.equals(allFuture.get(lineId))) continue;
                // 混合线路（部分运营 + 部分规划）也一样：现在模式只画运营段，
                // 否则背景里会出现灰色（半透明）的未来段，像「即将开通的预览」
                if (!FutureMode.isEnabled() && Boolean.TRUE.equals(dirFuture.get(dirKey))) continue;

                List<String> shapeKey = new ArrayList<>(stations);
                Collections.sort(shapeKey);
                if (!drawnShapes.add(lineId + "#" + shapeKey)) continue;

                boolean isLoop = Boolean.TRUE.equals(cache.getDirLoopMap().get(dirKey));
                // 背景线路也走真实线位：有实测轨道的按 span 切轨道，没有轨道的才退回
                // 站坐标插值（见 buildContextPath）。
                Path path = buildContextPath(metroData, lineId, stations, isLoop, region);
                if (path == null) continue;
                contextPaths.add(path);
                contextColors.add(parseColor(lineColors == null ? null : lineColors.get(lineId)));
            }
        }

        // 当前线路上的换乘站：站名出现在两条及以上线路里
        Map<String, Map<String, String>> stationLines = cache.getStationLineStatusMap();
        // 自动识别：旧版地图 stations[].lines 常为空数组，stationLineStatusMap 查不到
        // 换乘关系，改用 LineTagUtils 的可见线路索引（按方向站点表统计，尊重时间轴，
        // 与站点信息页/线路详情站点列表同口径）。索引里没有的站再回退旧判定。
        Map<String, Set<String>> visibleLines = LineTagUtils.visibleLineIdsByStation(cache.getMetroData());
        Set<String> visited = new HashSet<>();
        for (LineDirection dir : directions) {
            for (String station : dir.stations) {
                if (!visited.add(station)) continue;
                Set<String> detected = visibleLines.get(station);
                boolean isTransfer;
                if (detected != null) {
                    isTransfer = detected.size() > 1;
                } else {
                    isTransfer = isTransferStation(station, stationLines);
                }
                if (!isTransfer) continue;
                double[] c = coords.get(station);
                if (c == null) continue;
                transferDots.add(toScreen(c[0], c[1]));
            }
        }
    }

    /**
     * 判断换乘站点是否成立。
     *
     * @param station 站点名
     * @param stationLines 站点线路 参数
     * @return 是否满足条件
     */
    private boolean isTransferStation(String station, Map<String, Map<String, String>> stationLines) {
        if (stationLines == null) return false;
        Map<String, String> lines = stationLines.get(station);
        if (lines == null) return false;
        // 同一站点挂了多条线路即为换乘站；停运线路不计入
        int active = 0;
        for (Map.Entry<String, String> entry : lines.entrySet()) {
            if (!"closed".equals(entry.getValue())) active++;
        }
        return active > 1;
    }

    // ==================== 绘制其他线路 ====================
    /**
     * 绘制context线路。
     *
     * @param canvas 是否canvas
     */
    private void drawContextLines(Canvas canvas) {
        for (int i = 0; i < contextPaths.size(); i++) {
            // 注意：setColor 会把颜色里的 alpha 一起写进去，
            // 所以 50% 透明度必须在这里按色值重新拼，不能在 initPaints 里 setAlpha 了事。
            int color = contextColors.get(i);
            contextLinePaint.setColor(Color.argb(CONTEXT_ALPHA,
                    Color.red(color), Color.green(color), Color.blue(color)));
            canvas.drawPath(contextPaths.get(i), contextLinePaint);
        }
    }

    // ==================== 绘制当前线路 ====================
    /**
     * 绘制线路。
     *
     * @param canvas 是否canvas
     */
    private void drawLines(Canvas canvas) {
        // 正反两个方向站序互为镜像时只画一个，避免同一走廊双线重影。
        Set<String> drawnShapes = new HashSet<>();
        // 每个方向独立绘制，环线通过闭合参数生成平滑路径，未来方向再覆盖灰色。
        for (LineDirection dir : directions) {
            // 先过滤缺坐标的站，保证「站序 ↔ 屏幕点序」一一对应（站对匹配用）
            List<String> validStations = new ArrayList<>();
            for (String station : dir.stations) {
                if (coords.containsKey(station)) validStations.add(station);
            }
            if (!validStations.isEmpty()) {
                List<String> fwd = new ArrayList<>(validStations);
                List<String> rev = new ArrayList<>(validStations);
                Collections.reverse(rev);
                String key = fwd.toString().compareTo(rev.toString()) <= 0
                        ? fwd.toString() : rev.toString();
                if (!drawnShapes.add(key)) continue;
            }
            List<PointF> points = getPointsForStations(validStations);
            if (points.size() < 2) continue;

            boolean isLoop = Boolean.TRUE.equals(DataCache.getInstance().getDirLoopMap().get(
                    GraphKeyUtils.makeDirKey(dir.lineID, dir.start, dir.end)));
            // 主线和叠加层共用同一套采样：站 i 落在第 i * SMOOTH_SEGMENTS 个采样上。
            // 有实测轨道时采样沿轨道走（替掉按站坐标的 Catmull-Rom），
            // 没轨道的老数据行为完全不变。
            List<PointF> samples = buildSamples(dir, validStations, points, isLoop);
            Path path = pathFromSamples(samples);

            // 绘制线路（粗线）
            // 只在「未来模式」下才拿得到未来方向，所以这里不再叠灰色区分——
            // 现在模式由调用方直接不传未来方向（见 DirectionInfoActivity#filterDirections），
            // 概览图只画当前运营的线段，全部用线路本色。
            canvas.drawPath(path, mainLinePaint);

            drawSegmentOverlays(canvas, dir, validStations, points, isLoop, samples);
        }
    }

    // ==================== 线级轨道图（§13） ====================
    /**
     * 一条线路的轨道索引：站对 → span、轨道 id → 轨道、轨道 id → 顶点累计里程。
     *
     * <p>当前线路与背景线路共用这套结构，区别只在各自的 {@link LineGeometry}。
     * 背景线路以前一律按站坐标插值（Catmull-Rom）画成示意走向，有了这份索引
     * 之后它们也沿各自的实测轨道走。</p>
     */
    private static final class TrackIndex {
        final Map<String, LineGeometry.Span> spanByPair = new HashMap<>();
        final Map<String, LineGeometry.Track> trackById = new HashMap<>();
        /** 轨道 id → 每个顶点的累计里程（km），首次取用时才计算。 */
        final Map<String, double[]> cumKm = new HashMap<>();

        /**
         * 构建。
         *
         * @param geometry geometry 参数
         * @return TrackIndex 实例
         */
        static TrackIndex build(LineGeometry geometry) {
            TrackIndex idx = new TrackIndex();
            if (geometry == null) return idx;
            if (geometry.tracks != null) {
                for (LineGeometry.Track t : geometry.tracks) {
                    if (t != null && t.id != null) idx.trackById.put(t.id, t);
                }
            }
            if (geometry.spans != null) {
                for (LineGeometry.Span s : geometry.spans) {
                    if (s != null && s.from != null && s.to != null) {
                        idx.spanByPair.put(s.from + "|" + s.to, s);
                    }
                }
            }
            return idx;
        }

        /** 没有轨道或没有站对映射时，无法沿轨道出图。 */
        boolean isEmpty() {
            return spanByPair.isEmpty() || trackById.isEmpty();
        }
    }

    /** 当前线路的轨道索引（首次使用时才建立）。 */
    private TrackIndex ownIndex() {
        if (ownIndex == null) ownIndex = TrackIndex.build(geometry);
        return ownIndex;
    }

    /** 按线路 ID 取线级轨道图；数据缺失时返回 null。 */
    private static LineGeometry lineGeometryOf(MetroData metroData, String lineId) {
        if (metroData == null || metroData.lines == null || lineId == null) return null;
        Line line = metroData.lines.get(lineId);
        return line == null ? null : line.geometry;
    }

    /** 背景线路的轨道索引（按线路缓存；数据对象被替换时整体重建）。 */
    private TrackIndex contextIndex(MetroData metroData, String lineId) {
        if (indexSource != metroData) {
            contextIndexes.clear();
            indexSource = metroData;
        }
        TrackIndex idx = contextIndexes.get(lineId);
        if (idx == null) {
            idx = TrackIndex.build(lineGeometryOf(metroData, lineId));
            contextIndexes.put(lineId, idx);
        }
        return idx;
    }

    /**
     * 背景线路的绘制路径。
     *
     * <p>真实线位优先：线路 JSON 里有 {@code geometry.tracks/spans} 时，按站对把轨道切成
     * 子段拼成路径（与当前线路 {@link #buildSamples} 同一套里程口径）；轨道覆盖不到的
     * 站对用站坐标平滑曲线补上。完全没有轨道的老线路（{@code geometry} 缺省为 Catmull-Rom，
     * {@code "polyline"} 为站间直线）沿用原来的画法，行为与旧版一致。</p>
     *
     * @return 落在当前可视区域内的路径；不落在区域内或点数不足时返回 null
     */
    private Path buildContextPath(MetroData metroData, String lineId, List<String> stations,
                                  boolean isLoop, RectF region) {
        LineGeometry g = lineGeometryOf(metroData, lineId);
        // "polyline" 模式：只有折线标记、没有轨道数据，站间直接连直线
        boolean polyline = g != null && g.polyline;
        TrackIndex idx = polyline ? null : contextIndex(metroData, lineId);

        List<PointF> stationPts = getStationPoints(stations);
        List<PointF> points = null;
        if (idx != null && !idx.isEmpty()) {
            List<PointF> trackPts = buildTrackPoints(idx, stations, stationPts, isLoop);
            // 有轨道图但这条方向的站对一个都没匹配上（数据异常）时，仍然退回站坐标
            if (trackPts.size() >= 2) points = trackPts;
        }
        boolean fromTrack = points != null;
        if (!fromTrack) {
            points = new ArrayList<>(stationPts);
            points.removeAll(Collections.singleton(null));
        }
        if (points.size() < 2 || !crossesRegion(points, region)) return null;

        if (polyline) return GraphicsViewUtils.createPolylinePath(points, isLoop);
        // 轨道点已经很密，直接折线连接；站坐标插值仍要过一遍 Catmull-Rom
        if (fromTrack) return pathFromSamples(points);
        return GraphicsViewUtils.createSmoothPath(points, isLoop, SMOOTH_SEGMENTS);
    }

    /**
     * 沿轨道把整条方向拼成一串屏幕点。
     *
     * <p>逐站对按 span 的里程区间切轨道子段；某个站对没有 span（OSM 缺段）时不直接连
     * 长直线，而是把这段连续缺口的站坐标做 Catmull-Rom 平滑补上，避免一条十几站的
     * 延伸段被画成几根折线。相邻线段首尾点重合（span 在同一里程处分割），
     * 拼接时跳过重复点即可保持连续。</p>
     */
    private List<PointF> buildTrackPoints(TrackIndex idx, List<String> stations,
                                          List<PointF> stationPts, boolean isLoop) {
        int n = stations.size();
        if (n < 2) return new ArrayList<>();
        int pairs = isLoop ? n : n - 1;
        List<PointF> out = new ArrayList<>();
        int gapStart = -1;
        for (int i = 0; i < pairs; i++) {
            String a = stations.get(i);
            String b = stations.get((i + 1) % n);
            List<PointF> seg = trackSliceScreen(idx, a, b, isLoop);
            if (seg == null || seg.size() < 2) {
                if (gapStart < 0) gapStart = i;
                continue;
            }
            if (gapStart >= 0) {
                appendSmoothRun(out, stationPts, gapStart, i);
                gapStart = -1;
            }
            // 跳过与上一个点像素级重合的顶点：地铁图缩放下 1px 内的差别看不出来，
            // 却能让整张背景网的点数降一个量级（OSM 轨道点非常密）。
            appendDedup(out, seg, out.isEmpty() ? 0 : 1);
        }
        if (gapStart >= 0) appendSmoothRun(out, stationPts, gapStart, Math.min(pairs, n - 1));
        return out;
    }

    /** 追加一段点列，跳过与上一个点相距不足 {@link #CONTEXT_MIN_POINT_GAP} 像素的点。 */
    private static void appendDedup(List<PointF> out, List<PointF> seg, int skipFirst) {
        for (int i = skipFirst; i < seg.size(); i++) {
            PointF p = seg.get(i);
            if (!out.isEmpty()) {
                PointF last = out.get(out.size() - 1);
                float dx = p.x - last.x, dy = p.y - last.y;
                if (dx * dx + dy * dy < CONTEXT_MIN_POINT_GAP * CONTEXT_MIN_POINT_GAP) continue;
            }
            out.add(p);
        }
    }

    /**
     * 把站序 [from, to] 的站坐标做 Catmull-Rom 平滑后补进点列（末站精确补上，
     * 与 {@link GraphicsViewUtils#createSmoothPoints} 不含终点的口径对齐）。
     */
    private static void appendSmoothRun(List<PointF> out, List<PointF> stationPts,
                                        int from, int to) {
        List<PointF> sub = new ArrayList<>();
        for (int i = Math.max(0, from); i <= to && i < stationPts.size(); i++) {
            PointF p = stationPts.get(i);
            if (p != null) sub.add(p);
        }
        if (sub.size() < 2) return;
        List<PointF> run = new ArrayList<>(
                GraphicsViewUtils.createSmoothPoints(sub, false, SMOOTH_SEGMENTS));
        if (sub.size() > 2) run.add(new PointF(sub.get(sub.size() - 1)));
        if (run.isEmpty()) return;
        if (out.isEmpty()) out.addAll(run);
        else out.addAll(run.subList(1, run.size()));
    }

    /**
     * 主线采样。
     *
     * <p>有轨道：逐站对按 span 的里程区间裁剪轨道，再等距重采样成 SMOOTH_SEGMENTS 个点
     * （不含该段终点），保持「站 i = 第 i*SMOOTH_SEGMENTS 个采样」的既有索引口径，
     * 高架/计费叠加层按站对取子段的逻辑一行都不用改。</p>
     *
     * <p>没轨道：沿用 Catmull-Rom（或折线）——与旧版本逐点一致。</p>
     */
    private List<PointF> buildSamples(LineDirection dir, List<String> stations,
                                      List<PointF> points, boolean isLoop) {
        TrackIndex idx = ownIndex();
        if (idx.isEmpty()) {
            return isPolyline(dir)
                    ? GraphicsViewUtils.createPolylinePoints(points, isLoop, SMOOTH_SEGMENTS)
                    : GraphicsViewUtils.createSmoothPoints(points, isLoop, SMOOTH_SEGMENTS);
        }
        int n = stations.size();
        int pairs = isLoop ? n : n - 1;
        List<PointF> samples = new ArrayList<>();
        for (int i = 0; i < pairs; i++) {
            String a = stations.get(i);
            String b = stations.get((i + 1) % n);
            List<PointF> seg = trackSliceScreen(idx, a, b, isLoop);
            if (seg == null || seg.size() < 2) {
                // 这一段 OSM 没有轨道（缺站/缺段），退回站间直线，别整条线画不出来
                seg = new ArrayList<>(2);
                seg.add(points.get(i));
                seg.add(points.get((i + 1) % n));
            }
            appendResampled(samples, seg, SMOOTH_SEGMENTS);
        }
        return samples;
    }

    /** 取某站对沿轨道的屏幕点列；没有 span 返回 null。方向按 from→to 摆正。 */
    private List<PointF> trackSliceScreen(TrackIndex idx, String from, String to, boolean isLoop) {
        LineGeometry.Span sp = idx.spanByPair.get(from + "|" + to);
        if (sp == null) return null;
        LineGeometry.Track tk = idx.trackById.get(sp.track);
        if (tk == null || tk.path == null || tk.path.length < 2) return null;
        double[] cd = idx.cumKm.get(sp.track);
        if (cd == null) {
            cd = buildCumKm(tk.path);
            idx.cumKm.put(sp.track, cd);
        }
        double total = cd[cd.length - 1];
        // 环线接缝：站对跨在链的首尾（10 号线「首经贸→丰台站」、2 号线
        // 「西直门→积水潭」），里程差接近全长，直接切会绕整圈——走短边拆两段。
        double d = sp.toKm - sp.fromKm;
        // 只有环线才有首尾接缝；非环线的长区间（超过半条线）是正常长段
        if (isLoop && d > total / 2) {
            List<PointF> a = sliceLinearScreen(tk.path, cd, sp.fromKm, 0);
            List<PointF> b = sliceLinearScreen(tk.path, cd, total, sp.toKm);
            a.addAll(b.subList(1, b.size()));
            return a;
        }
        if (isLoop && -d > total / 2) {
            List<PointF> a = sliceLinearScreen(tk.path, cd, sp.fromKm, total);
            List<PointF> b = sliceLinearScreen(tk.path, cd, 0, sp.toKm);
            a.addAll(b.subList(1, b.size()));
            return a;
        }
        /**
         * slicelinearscreen。
         *
         * @param cd cd 参数
         * @return 处理结果
         */
        return sliceLinearScreen(tk.path, cd, sp.fromKm, sp.toKm);
    }

    /** [fromKm, toKm] 的屏幕点列，按 from→to 摆正（反序整体反转）。 */
    private List<PointF> sliceLinearScreen(double[][] path, double[] cd,
                                           double fromKm, double toKm) {
        double rev = toKm < fromKm ? -1 : 1;
        double lo = Math.min(fromKm, toKm), hi = Math.max(fromKm, toKm);
        List<PointF> out = new ArrayList<>();
        out.add(trackPointAt(path, cd, lo));
        for (int i = 0; i < path.length; i++) {
            if (cd[i] > lo && cd[i] < hi) {
                out.add(toScreen(path[i][0], path[i][1]));
            }
        }
        out.add(trackPointAt(path, cd, hi));
        if (rev < 0) Collections.reverse(out);
        return out;
    }

    /** 轨道顶点的累计里程（km），与 tools/osm_tracks.py 的 cumdist 同口径。 */
    private static double[] buildCumKm(double[][] path) {
        double[] cd = new double[path.length];
        for (int i = 1; i < path.length; i++) {
            cd[i] = cd[i - 1] + haversineKm(path[i - 1][0], path[i - 1][1],
                    path[i][0], path[i][1]);
        }
        return cd;
    }

    /**
     * trackpointat。
     *
     * @param path 路径
     * @param cd cd 参数
     * @param km km 参数
     * @return PointF 实例
     */
    private PointF trackPointAt(double[][] path, double[] cd, double km) {
        int last = path.length - 1;
        if (km <= 0) return toScreen(path[0][0], path[0][1]);
        if (km >= cd[last]) return toScreen(path[last][0], path[last][1]);
        int lo = 0, hi = last;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (cd[mid] <= km) lo = mid; else hi = mid;
        }
        double seg = cd[hi] - cd[lo];
        double t = seg > 0 ? (km - cd[lo]) / seg : 0;
        double lon = path[lo][0] + (path[hi][0] - path[lo][0]) * t;
        double lat = path[lo][1] + (path[hi][1] - path[lo][1]) * t;
        /**
         * 转为screen。
         *
         * @param lon 经度（WGS-84）
         * @param lat 纬度（WGS-84）
         * @return 处理结果
         */
        return toScreen(lon, lat);
    }

    /** 两点大圆距离（km），与 map.js / osm_tracks.py 同口径。 */
    private static double haversineKm(double lon1, double lat1, double lon2, double lat2) {
        double R = 6371.0088;
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dp / 2) * Math.sin(dp / 2) +
                Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /**
     * 沿折线等距重采样 count 个点（不含终点），追平
     * GraphicsViewUtils.createSmoothPoints 的「每段 SMOOTH_SEGMENTS 个采样」口径。
     */
    private static void appendResampled(List<PointF> out, List<PointF> seg, int count) {
        int n = seg.size();
        if (n < 2 || count <= 0) return;
        double[] len = new double[n];
        for (int i = 1; i < n; i++) {
            PointF a = seg.get(i - 1), b = seg.get(i);
            len[i] = len[i - 1] + Math.hypot(b.x - a.x, b.y - a.y);
        }
        double total = len[n - 1];
        int cursor = 0;
        for (int j = 0; j < count; j++) {
            double target = total * j / count;
            while (cursor < n - 2 && len[cursor + 1] < target) cursor++;
            double segLen = len[cursor + 1] - len[cursor];
            double t = segLen > 0 ? (target - len[cursor]) / segLen : 0;
            PointF a = seg.get(cursor), b = seg.get(cursor + 1);
            out.add(new PointF((float) (a.x + (b.x - a.x) * t),
                    (float) (a.y + (b.y - a.y) * t)));
        }
    }

    /**
     * 路径从samples。
     *
     * @param samples samples 参数
     * @return Path 实例
     */
    private static Path pathFromSamples(List<PointF> samples) {
        Path path = new Path();
        if (samples == null || samples.size() < 2) return path;
        path.moveTo(samples.get(0).x, samples.get(0).y);
        for (int i = 1; i < samples.size(); i++) {
            path.lineTo(samples.get(i).x, samples.get(i).y);
        }
        return path;
    }

    // ==================== 叠加层（高架/地面胶囊 + 独立计费轨道） ====================
    /**
     * 在主线上叠加两类区段样式（与 map.js 同口径）：
     * <ul>
     * <li>segment_types 声明的 elevated / ground 相邻站对：空心胶囊（宽色底 + 浅色芯）；
     *     underground 即默认画法，不叠加；</li>
     * <li>price.specialLines 声明的独立计费区段：本线色浅调内芯的轨道样式（整线或 from..to 区间）。</li>
     * </ul>
     * 子段取自与主线完全同源的平滑采样（站点 i 落在第 i * SMOOTH_SEGMENTS 个采样上），
     * 保证叠加层与主线逐点贴合。
     */
    private void drawSegmentOverlays(Canvas canvas, LineDirection dir,
                                     List<String> stations, List<PointF> points, boolean isLoop,
                                     List<PointF> samples) {
        int n = stations.size();
        if (n < 2) return;

        // 与主线同一套采样（站点 i = 第 i * SMOOTH_SEGMENTS 个采样）——
        // 由 drawLines 统一生成并传进来，保证叠加层与主线逐点贴合。
        if (samples == null || samples.isEmpty()) return;

        // 1) segment_types：只处理相邻站（与 map.js 同口径）。
        //    r0/r1（可选）= 沿方向站序的站对采样比例，画「区间内某一段」。
        Map<Integer, float[]> elevatedPairs = new HashMap<>();
        if (dir.segmentTypes != null) {
            for (SegmentType seg : dir.segmentTypes) {
                if (seg == null || seg.from == null || seg.to == null) continue;
                String type = seg.type == null ? "" : seg.type.toLowerCase();
                if (!"elevated".equals(type) && !"ground".equals(type)) continue;
                int i = stations.indexOf(seg.from);
                int j = stations.indexOf(seg.to);
                if (i < 0 || j < 0 || Math.abs(i - j) != 1) continue;
                int pairIdx = Math.min(i, j);
                float r0 = seg.r0 == null ? 0f : seg.r0.floatValue();
                float r1 = seg.r1 == null ? 1f : seg.r1.floatValue();
                if (r0 <= 0f && r1 >= 1f) {
                    elevatedPairs.put(pairIdx, null);   // 整段
                } else {
                    elevatedPairs.put(pairIdx, new float[]{r0, r1});
                }
            }
        }

        // 2) 独立计费区段：两条来源并用
        //    a. price.specialLines 按 line 匹配，整线或 from..to 区间展开；
        //    b. 整条线挂在非地铁计价系统上（fare_system != metro）——1.1.0 把
        //       「独立计费」迁到计价系统之后，城际/市郊/有轨只剩这一条线索，
        //       不再认它的话金山铁路这类线路就彻底没有轨道标记了。
        Set<Integer> farePairs = new HashSet<>();
        DataCache cache = DataCache.getInstance();
        MetroData metroData = cache.getMetroData();
        List<SpecialLineRule> rules =
                (metroData != null && metroData.price != null) ? metroData.price.specialLines : null;
        if (rules != null) {
            for (SpecialLineRule rule : rules) {
                if (rule == null || dir.lineID == null || !dir.lineID.equals(rule.line)) continue;
                if (rule.all) {
                    for (int i = 0; i < n - 1; i++) farePairs.add(i);
                } else if (rule.segment != null && rule.segment.from != null && rule.segment.to != null) {
                    int i = stations.indexOf(rule.segment.from);
                    int j = stations.indexOf(rule.segment.to);
                    if (i < 0 || j < 0) continue;
                    for (int k = Math.min(i, j); k < Math.max(i, j); k++) farePairs.add(k);
                }
            }
        }
        if (dir.lineID != null) {
            String sys = cache.getFareSystemId(dir.lineID);
            if (!"metro".equals(sys)) {
                for (int i = 0; i < n - 1; i++) farePairs.add(i);
            }
        }
        farePairs.removeAll(elevatedPairs.keySet()); // 高架胶囊已覆盖的段不再叠轨道芯

        // 逐段取平滑采样子段绘制。连续高架合并成一条 run 再画：
        // 一站一画会在每个中间站收一个圆头，长高架会被画成一串链条。
        List<int[]> elevatedRuns = new ArrayList<>();      // {fromPair, toPair}
        List<float[]> elevatedParts = new ArrayList<>();   // {pairIdx, r0, r1} 半段，天然断开
        int runStart = -1, prevPair = -2;
        for (Map.Entry<Integer, float[]> e : new TreeMap<>(elevatedPairs).entrySet()) {
            int idx = e.getKey();
            float[] rr = e.getValue();
            if (rr != null) {
                if (runStart >= 0) {
                    elevatedRuns.add(new int[]{runStart, prevPair});
                    runStart = -1;
                }
                elevatedParts.add(new float[]{idx, rr[0], rr[1]});
                prevPair = -2;
                continue;
            }
            if (runStart < 0) {
                runStart = idx;
            } else if (idx != prevPair + 1) {
                elevatedRuns.add(new int[]{runStart, prevPair});
                runStart = idx;
            }
            prevPair = idx;
        }
        if (runStart >= 0) {
            elevatedRuns.add(new int[]{runStart, prevPair});
        }

        for (int[] run : elevatedRuns) {
            Path sub = smoothRunPath(samples, points, run[0], run[1], 0f, 1f);
            if (sub != null) {
                canvas.drawPath(sub, overlayCasingPaint);
                canvas.drawPath(sub, overlayCorePaint);
            }
        }
        for (float[] part : elevatedParts) {
            Path sub = smoothSubPath(samples, points, (int) part[0], part[1], part[2]);
            if (sub != null) {
                canvas.drawPath(sub, overlayCasingPaint);
                canvas.drawPath(sub, overlayCorePaint);
            }
        }
        // 独立计费轨道芯同样按连续 run 合并
        List<int[]> fareRuns = new ArrayList<>();
        int fStart = -1, fPrev = -2;
        for (Integer idx : new TreeSet<>(farePairs)) {
            if (fStart < 0) {
                fStart = idx;
            } else if (idx != fPrev + 1) {
                fareRuns.add(new int[]{fStart, fPrev});
                fStart = idx;
            }
            fPrev = idx;
        }
        if (fStart >= 0) {
            fareRuns.add(new int[]{fStart, fPrev});
        }
        for (int[] run : fareRuns) {
            Path sub = smoothRunPath(samples, points, run[0], run[1], 0f, 1f);
            if (sub != null) {
                canvas.drawPath(sub, fareCasingPaint);
                canvas.drawPath(sub, fareCorePaint);
            }
        }
    }

    /**
     * 该方向是否走折线绘制（线路 JSON 里声明 {@code geometry: "polyline"}）。
     */
    private static boolean isPolyline(LineDirection dir) {
        return dir != null && "polyline".equals(dir.geometry);
    }

    /**
     * 取第 pairIdx 段（站 pairIdx → pairIdx+1）的平滑采样子路径。
     * 每段贡献 SMOOTH_SEGMENTS 个采样且不含端点，末站采样缺失时补上精确站坐标。
     * r0/r1（0~1）：沿方向站序在该段采样上的比例位置，画「区间内某一段」；
     * 缺省 0/1 = 整段。分数位置沿线段插值，避免断头错位。
     */
    private Path smoothSubPath(List<PointF> samples, List<PointF> points, int pairIdx,
                               float r0, float r1) {
        /**
         * smoothrun路径。
         *
         * @param samples samples 参数
         * @param points 站点坐标 参数
         * @param pairIdx pairidx 参数
         * @param pairIdx pairidx 参数
         * @param r0 r0 参数
         * @param r1 r1 参数
         * @return 处理结果
         */
        return smoothRunPath(samples, points, pairIdx, pairIdx, r0, r1);
    }

    /**
     * 取 [fromPair, toPair] 这几段连续站对的平滑采样路径。
     *
     * <p>合并成一条 path 再画，是为了让圆头端点只出现在整段高架的两端，
     * 而不是每个中间站都鼓一个圆——西郊线那种 20 多站连续高架，
     * 一站一画会被画成一串链条。</p>
     */
    private Path smoothRunPath(List<PointF> samples, List<PointF> points,
                               int fromPair, int toPair, float r0, float r1) {
        int from = fromPair * SMOOTH_SEGMENTS;
        if (from < 0 || from >= samples.size()) return null;
        int to = Math.min((toPair + 1) * SMOOTH_SEGMENTS, samples.size() - 1);
        List<PointF> sub = new ArrayList<>();
        sub.add(samples.get(from));
        for (int i = from + 1; i <= to; i++) {
            sub.add(samples.get(i));
        }
        // 最后一段的终点采样缺失时，补精确站坐标（与主线缺口一致，胶囊能盖住）
        if ((toPair + 1) * SMOOTH_SEGMENTS > to && toPair + 1 < points.size()) {
            sub.add(points.get(toPair + 1));
        }
        if (sub.size() < 2) return null;

        r0 = Math.max(0f, Math.min(1f, r0));
        r1 = Math.max(0f, Math.min(1f, r1));
        int n = sub.size() - 1;
        int i0 = (int) Math.ceil(r0 * n), i1 = (int) Math.floor(r1 * n);
        Path path = new Path();
        if (r0 <= 0f && r1 >= 1f) {
            path.moveTo(sub.get(0).x, sub.get(0).y);
            for (int i = 1; i < sub.size(); i++) path.lineTo(sub.get(i).x, sub.get(i).y);
            return path;
        }
        PointF a = lerpPoint(sub, r0 * n);
        PointF b = lerpPoint(sub, r1 * n);
        path.moveTo(a.x, a.y);
        for (int i = i0; i <= i1 && i < sub.size(); i++) {
            path.lineTo(sub.get(i).x, sub.get(i).y);
        }
        path.lineTo(b.x, b.y);
        return path;
    }

    /** 沿折线按点数比例取插值点（与 map.js 的 pairPathD 切取口径一致）。 */
    private static PointF lerpPoint(List<PointF> pts, float idx) {
        int n = pts.size() - 1;
        float f = Math.max(0f, Math.min(n, idx));
        int i0 = (int) f, i1 = Math.min(n, i0 + 1);
        float t = f - i0;
        PointF p0 = pts.get(i0), p1 = pts.get(i1);
        return new PointF(p0.x + (p1.x - p0.x) * t, p0.y + (p1.y - p0.y) * t);
    }

    // ==================== 绘制换乘站 ====================
    /**
     * 绘制换乘dots。
     *
     * @param canvas 是否canvas
     */
    private void drawTransferDots(Canvas canvas) {
        for (PointF dot : transferDots) {
            canvas.drawCircle(dot.x, dot.y, TRANSFER_DOT_RADIUS + TRANSFER_DOT_RING, transferRingPaint);
            canvas.drawCircle(dot.x, dot.y, TRANSFER_DOT_RADIUS, transferDotPaint);
        }
    }

    // ==================== 绘制高亮站点 ====================
    /**
     * 绘制highlight。
     *
     * @param canvas 是否canvas
     */
    private void drawHighlight(Canvas canvas) {
        if (highlightedStation == null || !coords.containsKey(highlightedStation)) return;

        double[] c = coords.get(highlightedStation);
        float x = (float) ((c[0] - drawMinLon) * scale) + offsetX;
        float y = (float) ((drawMaxLat - c[1]) * scale) + offsetY;

        // 1. 绘制圆（原有）
        canvas.drawCircle(x, y, HIGHLIGHT_CIRCLE_RADIUS, highlightPaint);

        // 2. 确定文字目标中心点（圆正上方）
        float desiredX = x;
        float desiredY = y - HIGHLIGHT_CIRCLE_RADIUS - 15; // 间距10px

        // 3. 文字画笔（推荐复用，这里仅示例）
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(getResources().getColor(R.color.white));
        textPaint.setTextSize(20);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setStyle(Paint.Style.FILL);

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = desiredY - (fm.descent + fm.ascent) / 2f;

        // 4. 测量文字宽度和高度
        float textWidth = textPaint.measureText(highlightedStation);
        float textHeight = fm.descent - fm.ascent;

        // 5. 背景参数（内边距，建议使用dp转px）
        float padding = 8; // 可根据需要调整
        float bgLeft = desiredX - textWidth / 2 - padding;
        float bgTop = baseline + fm.ascent - padding; // 文字顶部向上偏移
        float bgRight = desiredX + textWidth / 2 + padding;
        float bgBottom = baseline + fm.descent + padding;

        // 6. 绘制背景（半透明圆角矩形）
        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(Color.argb(180, 0, 0, 0)); // 半透黑，可根据需要修改
        bgPaint.setStyle(Paint.Style.FILL);
        canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, 8, 8, bgPaint);

        // 7. 绘制文字
        canvas.drawText(highlightedStation, desiredX, baseline, textPaint);
    }

    // ==================== 辅助方法 ====================
    /**
     * 将站点列表转换为屏幕坐标点列表（跳过缺坐标的站，长度可能与入参不同）。
     */
    private List<PointF> getPointsForStations(List<String> stationNames) {
        // Android Canvas 的 y 轴向下，因此纬度越大需要映射到越小的屏幕 y。
        List<PointF> points = new ArrayList<>(stationNames.size());
        for (String station : stationNames) {
            double[] c = coords.get(station);
            if (c != null) {
                points.add(toScreen(c[0], c[1]));
            }
        }
        return points;
    }

    /**
     * 与站序严格对齐的屏幕点列表：缺坐标的站留 null 占位。
     *
     * <p>沿轨道出图时只靠 span 定位，不依赖站坐标；但「轨道缺段」的兜底要按站序
     * 取点，所以这里必须保住下标对齐，不能像 {@link #getPointsForStations} 那样跳过。</p>
     */
    private List<PointF> getStationPoints(List<String> stationNames) {
        List<PointF> points = new ArrayList<>(stationNames.size());
        for (String station : stationNames) {
            double[] c = coords.get(station);
            points.add(c == null ? null : toScreen(c[0], c[1]));
        }
        return points;
    }

    /** 经纬度 → 屏幕坐标。 */
    private PointF toScreen(double lon, double lat) {
        float x = (float) ((lon - drawMinLon) * scale) + offsetX;
        float y = (float) ((drawMaxLat - lat) * scale) + offsetY;
        return new PointF(x, y);
    }

    /**
     * 折线是否与可视区域相交：只要有一个点落在区域内，或任一相邻两点连线穿过区域，
     * 就认为这条线路属于「区域内」，需要淡显。
     */
    private boolean crossesRegion(List<PointF> points, RectF region) {
        for (PointF p : points) {
            if (region.contains(p.x, p.y)) return true;
        }
        for (int i = 0; i < points.size() - 1; i++) {
            PointF a = points.get(i);
            PointF b = points.get(i + 1);
            if (segmentsIntersect(a.x, a.y, b.x, b.y, region.left, region.top, region.right, region.top)
                    || segmentsIntersect(a.x, a.y, b.x, b.y, region.right, region.top, region.right, region.bottom)
                    || segmentsIntersect(a.x, a.y, b.x, b.y, region.right, region.bottom, region.left, region.bottom)
                    || segmentsIntersect(a.x, a.y, b.x, b.y, region.left, region.bottom, region.left, region.top)) {
                return true;
            }
        }
        return false;
    }

    /** 标准线段相交判定（跨立实验）。 */
    private static boolean segmentsIntersect(float x1, float y1, float x2, float y2,
                                             float x3, float y3, float x4, float y4) {
        float d1 = cross(x3, y3, x4, y4, x1, y1);
        float d2 = cross(x3, y3, x4, y4, x2, y2);
        float d3 = cross(x1, y1, x2, y2, x3, y3);
        float d4 = cross(x1, y1, x2, y2, x4, y4);
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0))
                && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
    }

    /**
     * cross。
     *
     * @param ax ax 参数
     * @param ay ay 参数
     * @param bx bx 参数
     * @param by by 参数
     * @param cx cx 参数
     * @param cy cy 参数
     * @return 计算得到的浮点数值
     */
    private static float cross(float ax, float ay, float bx, float by, float cx, float cy) {
        return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
    }

    /** 解析 #RRGGBB / RRGGBB；缺失或非法时退回中性灰。 */
    private int parseColor(String value) {
        if (value == null || value.isEmpty()) return getResources().getColor(R.color.qq_muted);
        String text = value.startsWith("#") ? value : "#" + value;
        try {
            return Color.parseColor(text);
        } catch (IllegalArgumentException error) {
            /**
             * 获取resources。
             *
             * @return 处理结果
             */
            return getResources().getColor(R.color.qq_muted);
        }
    }
}
