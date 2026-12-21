// com.rabbitc.subway.adapter.RouteSegmentAdapter.java
package com.rabbitc.subway.adapter;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import com.rabbitc.subway.R;
import com.rabbitc.subway.data.RouteSegment;
import com.rabbitc.subway.data.DataCache;
import com.rabbitc.subway.data.json.Line;
import com.rabbitc.subway.data.json.MetroData;

import java.util.List;
import androidx.core.content.ContextCompat;

/**
 * 路线分段列表适配器，用于展示换乘计算结果的每一个乘车段。
 * <p>
 * 每个分段显示：线路颜色、线路名称、站数、方向、起终点和换乘提示。
 * 最后一段显示"行程完成"，中间段显示换乘目标线路（站内换乘写"换乘X号线"，
 * 出站换乘写"出站换乘X号线"）。
 * </p>
 */
public class RouteSegmentAdapter extends BaseAdapter {

    private final Context context;
    private final List<RouteSegment> segments;

    /**
     * 构造路线分段列表适配器。
     *
     * @param context  上下文，用于取默认文字/颜色资源
     * @param segments 路线分段数据列表
     */
    public RouteSegmentAdapter(Context context, List<RouteSegment> segments) {
        this.context = context;
        this.segments = segments;
    }

    /**
     * 返回路线分段列表的条目数。
     *
     * @return 分段数量
     */
    @Override
    public int getCount() {
        return segments.size();
    }

    /**
     * 获取指定位置的路线分段对象。
     *
     * @param position 列表位置索引
     * @return 对应位置的 {@link RouteSegment} 对象
     */
    @Override
    public Object getItem(int position) {
        return segments.get(position);
    }

    /**
     * 获取指定位置的条目 ID。
     *
     * @param position 列表位置索引
     * @return 位置索引作为条目 ID
     */
    @Override
    public long getItemId(int position) {
        return position;
    }

    /**
     * 创建或复用分段列表项视图，设置线路颜色、站数、方向、起终点和换乘提示。
     * <p>
     * 最后一个分段显示"行程完成"，其他分段根据下一段是否为出站换乘显示对应提示。
     * </p>
     *
     * @param position    列表位置索引
     * @param convertView 可复用的旧视图，可能为 {@code null}
     * @param parent      父视图容器
     * @return 填充了路线分段数据的列表项视图
     */
    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        if (convertView == null) {
            convertView = inflateItem(context, parent);
        }
        bindItem(context, convertView, segments, position);
        return convertView;
    }

    /**
     * 加载一条分段行的视图，尚未绑定数据。
     * <p>
     * 供不使用 {@link android.widget.ListView} 的页面（把分段直接铺进
     * {@link android.widget.LinearLayout}）复用同一套行布局。
     * </p>
     *
     * @param context 上下文
     * @param parent  父容器，用于解析 LayoutParams，可为 {@code null}
     * @return 未绑定数据的分段行视图
     */
    public static View inflateItem(Context context, ViewGroup parent) {
        return LayoutInflater.from(context).inflate(R.layout.item_route_segment, parent, false);
    }

    /**
     * 把第 {@code position} 段的数据绑定到分段行视图上。
     *
     * @param context   上下文，用于取默认颜色
     * @param itemView  {@link #inflateItem(Context, ViewGroup)} 得到的行视图
     * @param segments  全部分段
     * @param position  当前行对应的分段下标
     */
    @SuppressLint("SetTextI18n")
    public static void bindItem(Context context, View itemView, List<RouteSegment> segments, int position) {
        RouteSegment seg = segments.get(position);

        View colorView = itemView.findViewById(R.id.segment_color);
        TextView lineName = itemView.findViewById(R.id.segment_line_name);
        TextView stationCount = itemView.findViewById(R.id.segment_station_count);
        TextView direction = itemView.findViewById(R.id.segment_direction);
        TextView start = itemView.findViewById(R.id.segment_start);
        TextView end = itemView.findViewById(R.id.segment_end);
        TextView transferHint = itemView.findViewById(R.id.segment_transfer_hint);

        // 设置线路颜色
        colorView.setBackgroundColor(getLineColor(context, seg.lineId));

        // 步行段（虚拟换乘的站外步行）：不显示线路名 / 站数，改成步行提示
        if (seg.isWalk) {
            boolean firstSeg = position == 0;
            lineName.setText(firstSeg ? "步行接驳" : "站外步行");
            stationCount.setText(seg.walkMinutes + "分钟");
            direction.setText(firstSeg ? "先步行到乘车点" : "出站步行换乘");
            start.setText(seg.startStation);
            end.setText(seg.endStation);
            transferHint.setText("从" + seg.startStation + (firstSeg ? "步行 " : "出站步行 ")
                    + seg.walkMinutes + " 分钟到" + seg.endStation
                    + (position == segments.size() - 1 ? "" : "进站"));
            transferHint.setVisibility(View.VISIBLE);
            return;
        }

        // 线路名称
        lineName.setText(seg.lineName);

        // 站数（区间数）
        stationCount.setText(seg.stationCount + "站");

        // 方向显示（优先使用 direction 字段，若为空则用终点站）
        String dirText = (seg.direction != null && !seg.direction.isEmpty())
                ? "开往" + seg.direction + "方向"
                : "开往" + seg.endStation + "方向";
        direction.setText(dirText);

        // 起终点
        start.setText(seg.startStation);
        end.setText(seg.endStation);

        // ========== 换乘提示（基于下一个分段） ==========
        if (position == segments.size() - 1) {
            // 最后一段：行程完成；若终点落在虚拟换乘另一头，则提示还要站外步行
            if (seg.walkOutMinutes > 0 && seg.walkOutTo != null) {
                transferHint.setText("下车出站步行 " + seg.walkOutMinutes + " 分钟到" + seg.walkOutTo);
            } else {
                transferHint.setText("行程完成");
            }
            transferHint.setVisibility(View.VISIBLE);
        } else {
            // 获取下一个分段
            RouteSegment nextSeg = segments.get(position + 1);
            if (nextSeg.isWalk) {
                // 下一段是站外步行：直接写清楚走到哪一站
                transferHint.setText("下车出站步行 " + nextSeg.walkMinutes
                        + " 分钟到" + nextSeg.endStation);
            } else if (nextSeg.virtualWalkMinutes > 0) {
                // 异名换乘：走出站、过街再进站，两头不是同一座车站
                transferHint.setText("出站步行 " + nextSeg.virtualWalkMinutes
                        + " 分钟到" + nextSeg.startStation + "换乘" + nextSeg.lineName);
            } else {
                // 站内换乘是默认情况，不必罗嗦；出站换乘要明确写出来提醒乘客先出闸
                String prefix = nextSeg.isOutStationTransfer ? "出站换乘" : "换乘";
                transferHint.setText(prefix + nextSeg.lineName);
            }
            transferHint.setVisibility(View.VISIBLE);
        }
    }

    /**
     * 根据线路 ID 从缓存数据中查询线路颜色值。
     * 若找不到对应线路，则返回默认灰色 {@code #999999}。
     *
     * @param lineId 线路标识符
     * @return 线路颜色 int 值
     */
    private int getLineColor(String lineId) {
        /**
         * 获取线路颜色（引用 QQ 色板资源）。
         *
         * @param context 上下文
         * @param lineId 线路id 参数
         * @return 处理结果
         */
        return getLineColor(context, lineId);
    }

    /**
     * 获取线路颜色（引用 QQ 色板资源）。
     *
     * @param context 上下文
     * @param lineId 线路id 参数
     * @return 计算得到的整数值
     */
    private static int getLineColor(Context context, String lineId) {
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
        return ContextCompat.getColor(context, R.color.qq_muted);
    }
}