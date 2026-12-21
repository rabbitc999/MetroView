# -*- coding: utf-8 -*-
"""通用工具：把 Geofabrik 的 `<省>-latest-free.gpkg.zip` 里的 OSM 要素，
按城市站网范围裁成 `background`（水面 / 河道 / 绿地 / 建筑）写进城市 JSON。

用法：
    python tools/gpkg_background.py <城市> <gpkg 路径> [选项]

选项：
    --pad 0.2          站网 bbox 外扩角度（默认 0.2°）
    --water 8000       水面最小面积 m²
    --building 3000    建筑最小面积 m²
    --green 30000      绿地最小面积 m²
    --eps 0.00012      RDP 抽稀容差（度）
    --replace          覆盖已有 background（默认合并）
    --dry              只统计不写盘

说明：
    * Geofabrik 的中国分省包不含直辖市本身（例如 hebei 包不含北京城区），
      所以拿错省份时北京/上海/天津/重庆这类城市只会补到外埠部分；
    * 几何用 sqlite3 + 手写 GPKG/WKB 解析，不依赖 shapely/fiona。
"""
import argparse
import json
import math
import sqlite3
import struct
import sys

ROOT = r"D:\Desktop\Workspace\MetroAndroid"
MAP_DIR = ROOT + r"\app\src\main\assets\map"

WATER_TABLE = "gis_osm_water_a_free"
WATERWAY_TABLE = "gis_osm_waterways_free"
LANDUSE_TABLE = "gis_osm_landuse_a_free"
BUILDING_TABLE = "gis_osm_buildings_a_free"

GREEN_FCLASS = ("forest", "park", "grass", "meadow", "recreation_ground",
                "cemetery", "orchard", "vineyard", "village_green",
                "heath", "scrub", "wetland")
RIVER_FCLASS = ("river", "canal", "stream")

MAX_PTS = 80
MAX_BLD_PTS = 24


# ---------------------------------------------------------------- 几何解析
def _read_ring(buf, off, endian, dim):
    """从 GPKG 几何缓冲区读取一个环的坐标点。"""
    n = struct.unpack_from(endian + "I", buf, off)[0]
    off += 4
    pts = []
    for _ in range(n):
        v = struct.unpack_from(endian + "d" * dim, buf, off)
        pts.append((v[0], v[1]))
        off += 8 * dim
    return pts, off


# GPKG 的 geometry 是 WKB 字节流，必须自己解字节序与维数。
def _parse_wkb(buf, off):
    """解析 WKB 几何字节流，返回类型与坐标点列。"""
    endian = "<" if buf[off] == 1 else ">"
    typ = struct.unpack_from(endian + "I", buf, off + 1)[0]
    off += 5
    base = typ % 1000
    dim = 2 + (1 if typ // 1000 in (1, 3) else 0) + (1 if typ // 1000 in (2, 3) else 0)
    if base == 2:                      # LineString
        line, off = _read_ring(buf, off, endian, dim)
        return ("line", line), off
    if base == 3:                      # Polygon
        n = struct.unpack_from(endian + "I", buf, off)[0]
        off += 4
        rings = []
        for _ in range(n):
            ring, off = _read_ring(buf, off, endian, dim)
            rings.append(ring)
        return ("poly", rings), off
    if base in (6, 7):                 # MultiPolygon / GeometryCollection(不常见)
        n = struct.unpack_from(endian + "I", buf, off)[0]
        off += 4
        items = []
        for _ in range(n):
            sub, off = _parse_wkb(buf, off)
            items.append(sub)
        return ("multi", items), off
    raise ValueError("unsupported wkb type %d" % typ)


def gpkg_geometry(blob):
    """返回 ("poly", [rings...]) 或 ("line", points) 或 (None, [])。"""
    if not blob or blob[:2] != b"GP":
        return None, []
    flags = blob[3]
    env_len = {0: 0, 1: 32, 2: 48, 3: 48, 4: 64}.get((flags >> 1) & 0x07, 0)
    kind, value = None, None
    try:
        parsed, _off = _parse_wkb(blob, 8 + env_len)
        kind, value = parsed
    except Exception:
        return None, []
    if kind == "poly":
        return "poly", [value]
    if kind == "line":
        return "line", [value]
    if kind == "multi":
        polys = [it[1] for it in value if it[0] == "poly"]
        lines = [it[1] for it in value if it[0] == "line"]
        return ("poly", polys) if polys else ("line", lines)
    return None, []


def header_bbox(blob):
    """GPKG 头里的包围盒（minx, maxx, miny, maxy）；没有则返回 None。"""
    if not blob or len(blob) < 40 or blob[:2] != b"GP":
        return None
    env_code = (blob[3] >> 1) & 0x07
    if env_code == 0:
        return None
    import struct as _s
    v = _s.unpack_from("<4d", blob, 8)
    return v


# ---------------------------------------------------------------- 几何工具
def rdp(pts, eps):
    """Douglas-Peucker 抽稀，在误差允许范围内减少顶点。"""
    if len(pts) < 3:
        return pts

    def dist(p, a, b):
        """计算两点距离（米），经纬度按局部平面近似。"""
        ax, ay = a
        bx, by = b
        px, py = p
        dx, dy = bx - ax, by - ay
        if dx == 0 and dy == 0:
            return math.hypot(px - ax, py - ay)
        return abs(dy * px - dx * py + bx * ay - by * ax) / math.hypot(dx, dy)

    stack = [(0, len(pts) - 1)]
    keep = [False] * len(pts)
    keep[0] = keep[-1] = True
    while stack:
        i, j = stack.pop()
        if j <= i + 1:
            continue
        idx, best = -1, eps
        for k in range(i + 1, j):
            d = dist(pts[k], pts[i], pts[j])
            if d > best:
                best, idx = d, k
        if idx >= 0:
            keep[idx] = True
            stack.append((i, idx))
            stack.append((idx, j))
    return [p for p, k in zip(pts, keep) if k]


def area_m2(pts):
    """按经纬度近似计算多边形面积（平方米）。"""
    if len(pts) < 3:
        return 0.0
    lat0 = sum(p[1] for p in pts) / len(pts)
    kx = 111320 * math.cos(math.radians(lat0))
    ky = 110540
    s = 0.0
    for i in range(len(pts)):
        x1, y1 = pts[i][0] * kx, pts[i][1] * ky
        x2, y2 = pts[(i + 1) % len(pts)][0] * kx, pts[(i + 1) % len(pts)][1] * ky
        s += x1 * y2 - x2 * y1
    return abs(s) / 2


def thin(pts, limit):
    """按点数上限抽稀折线，保持首尾点。"""
    if len(pts) <= limit:
        return pts
    step = len(pts) / float(limit)
    return [pts[int(i * step)] for i in range(limit)]


# ---------------------------------------------------------------- 主流程
def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("city")
    ap.add_argument("gpkg")
    ap.add_argument("--pad", type=float, default=0.20)
    ap.add_argument("--water", type=float, default=8000)
    ap.add_argument("--building", type=float, default=3000)
    ap.add_argument("--green", type=float, default=30000)
    ap.add_argument("--eps", type=float, default=0.00012)
    ap.add_argument("--replace", action="store_true")
    ap.add_argument("--near", type=float, default=0.0,
                    help="只保留离任一站 <=N km 的要素（0=不限，按 bbox 全收）")
    ap.add_argument("--no-river", action="store_true",
                    help="不采集河道线，只保留水域面（水库/湖/塘）")
    ap.add_argument("--dry", action="store_true")
    args = ap.parse_args()

    jp = MAP_DIR + "\\" + args.city + "地铁.json"
    data = json.load(open(jp, encoding="utf-8"))
    xs = [s["lon"] for s in data["stations"]]
    ys = [s["lat"] for s in data["stations"]]
    x0, x1 = min(xs) - args.pad, max(xs) + args.pad
    y0, y1 = min(ys) - args.pad, max(ys) + args.pad
    print("城市 %s，范围 %.4f–%.4f / %.4f–%.4f" % (args.city, x0, x1, y0, y1))

    def in_bbox(pts):
        """判断几何是否有任一点落在指定范围内。"""
        return any(x0 <= p[0] <= x1 and y0 <= p[1] <= y1 for p in pts)

    # 站点网格：用于 --near 的距离过滤
    grid = {}
    if args.near > 0:
        cell = 0.1
        for lon, lat in zip(xs, ys):
            grid.setdefault((int(lon / cell), int(lat / cell)), []).append((lon, lat))

    def near_station(pts):
        """判断几何附近是否有目标站点。"""
        if args.near <= 0:
            return True
        lim = args.near * 1000.0
        cell = 0.1
        for p in pts:
            gx, gy = int(p[0] / cell), int(p[1] / cell)
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    for lon, lat in grid.get((gx + dx, gy + dy), ()):
                        if math.hypot((p[0] - lon) * 111320 *
                                      math.cos(math.radians(p[1])),
                                      (p[1] - lat) * 110540) <= lim:
                            return True
        return False

    con = sqlite3.connect(args.gpkg)
    cur = con.cursor()
    out = {"water": [], "river": [], "green": [], "building": []}

    def collect_areas(table, key, min_area, max_pts, eps, where=""):
        """从 GPKG 表中筛选符合条件的面要素。"""
        sql = "SELECT geom FROM %s%s" % (table, (" WHERE " + where) if where else "")
        rows = kept = 0
        for (blob,) in cur.execute(sql):
            rows += 1
            hb = header_bbox(blob)
            if hb and (hb[1] < x0 or hb[0] > x1 or hb[3] < y0 or hb[2] > y1):
                continue
            kind, polys = gpkg_geometry(blob)
            if kind != "poly":
                continue
            for rings in polys:
                if not rings:
                    continue
                outer = rings[0]
                if not in_bbox(outer) or area_m2(outer) < min_area:
                    continue
                if not near_station(outer):
                    continue
                simp = rdp(outer, eps)
                if len(simp) < 4:
                    continue
                out[key].append([[x, y] for x, y in thin(simp, max_pts)])
                kept += 1
        print("  %-30s rows %7d kept %6d" % (table, rows, kept))

    collect_areas(WATER_TABLE, "water", args.water, MAX_PTS, args.eps)
    collect_areas(BUILDING_TABLE, "building", args.building, MAX_BLD_PTS, args.eps * 0.7)
    collect_areas(LANDUSE_TABLE, "green", args.green, MAX_PTS, args.eps,
                  where="fclass IN (%s)" % ",".join("'%s'" % f for f in GREEN_FCLASS))

    rows = kept = 0
    if args.no_river:
        print("  %-30s 跳过（--no-river）" % WATERWAY_TABLE)
    else:
        for (blob,) in cur.execute(
                "SELECT geom FROM %s WHERE fclass IN (%s)"
                % (WATERWAY_TABLE, ",".join("'%s'" % f for f in RIVER_FCLASS))):
            rows += 1
            hb = header_bbox(blob)
            if hb and (hb[1] < x0 or hb[0] > x1 or hb[3] < y0 or hb[2] > y1):
                continue
            kind, lines = gpkg_geometry(blob)
            if kind != "line":
                continue
            for pts in lines:
                if not in_bbox(pts):
                    continue
                if not near_station(pts):
                    continue
                simp = rdp(pts, args.eps * 1.5)
                if len(simp) < 2:
                    continue
                out["river"].append([[x, y] for x, y in thin(simp, MAX_PTS)])
                kept += 1
    print("  %-30s rows %7d kept %6d" % (WATERWAY_TABLE, rows, kept))

    for k in out:
        out[k] = [[[round(x, 5), round(y, 5)] for x, y in geom] for geom in out[k]]
    body = json.dumps(out, ensure_ascii=False, separators=(",", ":"))
    print("合计 water %d / river %d / green %d / building %d，约 %.2f MB"
          % (len(out["water"]), len(out["river"]), len(out["green"]),
             len(out["building"]), len(body.encode("utf-8")) / 1048576))

    if args.dry:
        return

    old = data.get("background") or {}
    if args.replace or not old:
        merged = out
    else:
        merged = {}
        for k in ("water", "river", "green", "building"):
            merged[k] = list(old.get(k) or []) + out[k]
    merged["source"] = "%s + Geofabrik %s" % (old.get("source") or "OSM",
                                              args.gpkg.split("\\")[-1]) \
        if (not args.replace and old) else "Geofabrik %s (ODbL)" % args.gpkg.split("\\")[-1]
    data["background"] = merged
    json.dump(data, open(jp, "w", encoding="utf-8", newline="\n"),
              ensure_ascii=False, indent=1)
    print("已写入", jp)


if __name__ == "__main__":
    main()
