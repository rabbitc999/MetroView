package com.rabbitc.subway.data.json;

import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 兼容 {@code "geometry"} 的两种写法：
 *
 * <ul>
 *   <li>老口径：{@code "geometry": "polyline"}（字符串，只表示折线模式）；</li>
 *   <li>新口径：{@code "geometry": { tracks, spans, polyline }}（线级轨道图）。</li>
 * </ul>
 *
 * <p>用字段级 {@code @JsonAdapter} 而不是换字段名，是为了让还没生成轨道数据的
 * 城市（广州东环城际等仍是字符串）继续正常解析。
 */
public class LineGeometryAdapter extends TypeAdapter<LineGeometry> {

    /**
     * 读取。
     *
     * @param in 在 参数
     * @return LineGeometry 实例
     */
    @Override
    public LineGeometry read(JsonReader in) throws IOException {
        JsonToken token = in.peek();
        if (token == JsonToken.NULL) {
            in.nextNull();
            return null;
        }
        if (token == JsonToken.STRING) {
            String s = in.nextString();
            if ("polyline".equals(s)) {
                LineGeometry g = new LineGeometry();
                g.polyline = true;
                return g;
            }
            return null;
        }
        LineGeometry g = new LineGeometry();
        in.beginObject();
        while (in.hasNext()) {
            String name = in.nextName();
            switch (name) {
                case "polyline":
                    g.polyline = in.nextBoolean();
                    break;
                case "tracks":
                    g.tracks = readTracks(in);
                    break;
                case "spans":
                    g.spans = readSpans(in);
                    break;
                default:
                    in.skipValue();
                    break;
            }
        }
        in.endObject();
        return g;
    }

    private LineGeometry.Track[] readTracks(JsonReader in) throws IOException {
        List<LineGeometry.Track> out = new ArrayList<>();
        in.beginArray();
        while (in.hasNext()) {
            LineGeometry.Track t = new LineGeometry.Track();
            in.beginObject();
            while (in.hasNext()) {
                String name = in.nextName();
                switch (name) {
                    case "id":
                        t.id = in.nextString();
                        break;
                    case "length_km":
                        t.lengthKm = in.nextDouble();
                        break;
                    case "path":
                        t.path = readPath(in);
                        break;
                    default:
                        in.skipValue();
                        break;
                }
            }
            in.endObject();
            out.add(t);
        }
        in.endArray();
        return out.toArray(new LineGeometry.Track[0]);
    }

    private double[][] readPath(JsonReader in) throws IOException {
        List<double[]> pts = new ArrayList<>();
        in.beginArray();
        while (in.hasNext()) {
            in.beginArray();
            double lon = in.nextDouble();
            double lat = in.nextDouble();
            // 万一有第三个元素（高程）也读掉，避免读指针错位
            while (in.hasNext()) {
                in.nextDouble();
            }
            in.endArray();
            pts.add(new double[]{lon, lat});
        }
        in.endArray();
        return pts.toArray(new double[0][]);
    }

    private LineGeometry.Span[] readSpans(JsonReader in) throws IOException {
        List<LineGeometry.Span> out = new ArrayList<>();
        in.beginArray();
        while (in.hasNext()) {
            LineGeometry.Span s = new LineGeometry.Span();
            in.beginObject();
            while (in.hasNext()) {
                String name = in.nextName();
                switch (name) {
                    case "track":
                        s.track = in.nextString();
                        break;
                    case "from":
                        s.from = in.nextString();
                        break;
                    case "to":
                        s.to = in.nextString();
                        break;
                    case "from_km":
                        s.fromKm = in.nextDouble();
                        break;
                    case "to_km":
                        s.toKm = in.nextDouble();
                        break;
                    default:
                        in.skipValue();
                        break;
                }
            }
            in.endObject();
            out.add(s);
        }
        in.endArray();
        return out.toArray(new LineGeometry.Span[0]);
    }

    /**
     * 写入数据。
     *
     * @param out out 参数
     * @param g g 参数
     */
    @Override
    public void write(JsonWriter out, LineGeometry g) throws IOException {
        if (g == null) {
            out.nullValue();
            return;
        }
        out.beginObject();
        if (g.polyline) {
            out.name("polyline").value(true);
        }
        if (g.tracks != null) {
            out.name("tracks").beginArray();
            for (LineGeometry.Track t : g.tracks) {
                out.beginObject();
                out.name("id").value(t.id);
                out.name("length_km").value(t.lengthKm);
                out.name("path").beginArray();
                if (t.path != null) {
                    for (double[] p : t.path) {
                        out.beginArray();
                        out.value(p[0]);
                        out.value(p[1]);
                        out.endArray();
                    }
                }
                out.endArray();
                out.endObject();
            }
            out.endArray();
        }
        if (g.spans != null) {
            out.name("spans").beginArray();
            for (LineGeometry.Span s : g.spans) {
                out.beginObject();
                out.name("track").value(s.track);
                out.name("from").value(s.from);
                out.name("to").value(s.to);
                out.name("from_km").value(s.fromKm);
                out.name("to_km").value(s.toKm);
                out.endObject();
            }
            out.endArray();
        }
        out.endObject();
    }
}
