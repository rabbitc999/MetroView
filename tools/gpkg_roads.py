# -*- coding: utf-8 -*-
"""把 OSM 道路按城市站网范围裁成两类背景线图层写进城市 JSON：

    * road     普通公路（primary / secondary / tertiary 及各自 _link）
    * highway  高速公路 / 快速路（motorway / trunk 及各自 _link）

几何为 WGS-84 折线 [[lon, lat], ...]，与 background.river 同构，
直接交给 map/src/background.ts 的 backgroundInit() 渲染。

支持两种数据源：
    1. Geofabrik 分省 GPKG（<省>-latest-free.gpkg.zip，或解压后的 .gpkg）
    2. OSM 全国 PBF（china-*.osm.pbf）—— 需 pip install osmium（pyosmium）

用法：
    # GPKG：单城 / 全部（内置城市→省份映射）
    python tools/gpkg_roads.py <城市> <gpkg|gpkg.zip> [选项]
    python tools/gpkg_roads.py --all [选项]
    # PBF：全国文件，一次扫描处理指定城市（默认全部 12 城）
    python tools/gpkg_roads.py --pbf <file.osm.pbf> [选项]
    python tools/gpkg_roads.py --pbf <file.osm.pbf> --cities 郑州,广州 [选项]

选项：
    --pad 0.10        站网 bbox 外扩角度（默认 0.10°）
    --eps 0.0004      RDP 抽稀容差（度，越大越省体积）
    --max-pts 40      单条折线最多点数
    --min-len 2       单条折线最少点数（过滤碎片）
    --min-metre 300   单条道路最短长度（米，过滤路口碎段；0=不过滤）
    --replace         覆盖已有 road/highway（默认合并；重跑 PBF 建议加）
    --dry             只统计不写盘

说明：
    * GPKG 用 sqlite3 + 手写 GPKG/WKB 解析，复用 tools/gpkg_background.py，
      不依赖 shapely/fiona/geopandas；.gpkg.zip 自动解压到临时目录再读。
    * PBF 用 osmium 流式解析，一次扫描同时抽取所有目标城市 bbox 内的道路，
      避免逐城重复扫描 1.6GB 文件；way 坐标来自 nd.location（需 locations=True）。
    * 只收 highway/fclass 在上述集合内的道路，支路/小区路/步道不收，避免底图过密。
    * 数据来自 OSM (ODbL)，写进 background.source。
"""
import argparse
import json
import math
import os
import sqlite3
import sys
import tempfile
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gpkg_background import (  # noqa: E402
    header_bbox, gpkg_geometry, rdp, thin,
)

ROOT = r"D:\Desktop\Workspace\MetroAndroid"
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
OSM_DIR = r"D:\Desktop\Workspace\OSM"

ROAD_TABLE = "gis_osm_roads_free"

# 普通公路 / 高速公路 的 OSM fclass / highway 归类（GPKG 与 PBF 共用）
ROAD_FCLASS = (
    "primary", "primary_link", "secondary", "secondary_link",
    "tertiary", "tertiary_link",
)
HIGHWAY_FCLASS = (
    "motorway", "motorway_link", "trunk", "trunk_link",
)
ALL_FCLASS = ROAD_FCLASS + HIGHWAY_FCLASS
FCLASS_SET = frozenset(ALL_FCLASS)

# 12 城 → 省份 GPKG 包（直辖市用相邻省包，实测站网范围有数据）
CITY_GPKG = {
    "北京": "hebei", "天津": "hebei",
    "上海": "shanghai", "南京": "jiangsu", "苏州": "jiangsu", "徐州": "jiangsu",
    "合肥": "anhui", "郑州": "henan",
    "成都": "sichuan", "重庆": "chongqing",
    "广州": "guangdong", "深圳": "guangdong",
}


# ---------------------------------------------------------------- 通用工具
def seg_len_m(pts):
    """折线长度（米，WGS-84 近似）。"""
    total = 0.0
    for (x1, y1), (x2, y2) in zip(pts, pts[1:]):
        total += math.hypot((x2 - x1) * 111320 * math.cos(math.radians(y1)),
                            (y2 - y1) * 110540)
    return total


def simplify(pts, args):
    """抽稀 + 限点 + 最少点数过滤；返回 WGS-84 折线或 None。"""
    simp = rdp(pts, args.eps)
    simp = thin(simp, args.max_pts)
    if len(simp) < args.min_len:
        return None
    return [[round(x, 5), round(y, 5)] for x, y in simp]


def city_bbox(city, pad):
    """从城市 JSON 的站点算 bbox（外扩 pad 度）。"""
    jp = os.path.join(MAP_DIR, city + "地铁.json")
    if not os.path.exists(jp):
        raise SystemExit("找不到城市地图：%s" % jp)
    data = json.load(open(jp, encoding="utf-8"))
    xs = [s["lon"] for s in data["stations"]]
    ys = [s["lat"] for s in data["stations"]]
    return (min(xs) - pad, max(xs) + pad,
            min(ys) - pad, max(ys) + pad), data, jp


def write_result(city, jp, data, out, args, source_tag):
    """把采集结果写入城市 JSON 的 background，保留既有要素。"""
    body = json.dumps(out, ensure_ascii=False, separators=(",", ":"))
    print("  道路 road %d / highway %d，约 %.2f MB"
          % (len(out["road"]), len(out["highway"]),
             len(body.encode("utf-8")) / 1048576))
    if args.dry:
        return

    old = data.get("background") or {}
    merged = dict(old)
    if args.replace:
        merged["road"] = out["road"]
        merged["highway"] = out["highway"]
    else:
        merged["road"] = list(old.get("road") or []) + out["road"]
        merged["highway"] = list(old.get("highway") or []) + out["highway"]
    src = old.get("source") or "OSM"
    merged["source"] = src + " + " + source_tag if not args.replace else source_tag
    data["background"] = merged
    json.dump(data, open(jp, "w", encoding="utf-8", newline="\n"),
              ensure_ascii=False, indent=1)
    print("  已写入", jp)


# ---------------------------------------------------------------- GPKG 读取
def resolve_gpkg(path):
    """返回 (sqlite 路径, 清理函数)。.zip 自动解压到临时目录。"""
    if path.lower().endswith(".zip"):
        z = zipfile.ZipFile(path)
        names = [n for n in z.namelist() if n.lower().endswith(".gpkg")]
        if not names:
            raise RuntimeError("zip 内没有 .gpkg：%s" % path)
        td = tempfile.mkdtemp(prefix="metro_roads_")
        gp = os.path.join(td, names[0])
        with z.open(names[0]) as src, open(gp, "wb") as dst:
            while True:
                buf = src.read(2 * 1048576)
                if not buf:
                    break
                dst.write(buf)
        z.close()
        return gp, lambda: __import__("shutil").rmtree(td, ignore_errors=True)
    return path, lambda: None


# 只取城市 bbox 内的道路，且按等级筛选，防止背景图层过大。
def collect_gpkg(con, bbox, args):
    """从 GPKG 数据库中抽取城市范围内的道路几何。"""
    x0, x1, y0, y1 = bbox
    out = {"road": [], "highway": []}
    cnt = {}

    def in_bbox(pts):
        """判断几何是否有任一点落在指定范围内。"""
        return any(x0 <= p[0] <= x1 and y0 <= p[1] <= y1 for p in pts)

    sql = "SELECT fclass, geom FROM %s WHERE fclass IN (%s)" % (
        ROAD_TABLE, ",".join("'%s'" % f for f in ALL_FCLASS))
    for fclass, blob in con.execute(sql):
        hb = header_bbox(blob)
        if hb and (hb[1] < x0 or hb[0] > x1 or hb[3] < y0 or hb[2] > y1):
            continue
        kind, lines = gpkg_geometry(blob)
        if kind != "line":
            continue
        key = "highway" if fclass in HIGHWAY_FCLASS else "road"
        for pts in lines:
            if not in_bbox(pts):
                continue
            if args.min_metre > 0 and seg_len_m(pts) < args.min_metre:
                continue
            simp = simplify(pts, args)
            if simp is None:
                continue
            out[key].append(simp)
            cnt[fclass] = cnt.get(fclass, 0) + 1
    return out, cnt


def process_gpkg(city, gpkg, args):
    """处理单个城市的 GPKG 数据并写回地图文件。"""
    bbox, data, jp = city_bbox(city, args.pad)
    print("城市 %s，范围 %.4f–%.4f / %.4f–%.4f" % (city, bbox[0], bbox[1], bbox[2], bbox[3]))

    gp, cleanup = resolve_gpkg(gpkg)
    try:
        con = sqlite3.connect(gp)
        out, cnt = collect_gpkg(con, bbox, args)
        con.close()
    finally:
        cleanup()

    print("  分类 %s" % dict(sorted(cnt.items())))
    tag = "Geofabrik %s (ODbL)" % os.path.splitext(os.path.basename(gpkg))[0]
    write_result(city, jp, data, out, args, tag)


# ---------------------------------------------------------------- PBF 读取
def collect_pbf(pbf, cities, args):
    """一次扫描 PBF，抽取所有目标城市 bbox 内的道路。

    返回 {city: {"road": [], "highway": []}}, {city: {hclass: count}}
    """
    import osmium  # 延迟导入：只有 PBF 路径才需要

    # 预载各城 bbox 与 JSON（bbox 外扩后合并成一个总 bbox 做粗过滤）
    info = {}
    for city in cities:
        bbox, data, jp = city_bbox(city, args.pad)
        info[city] = {"bbox": bbox, "data": data, "jp": jp}
        print("城市 %s，范围 %.4f–%.4f / %.4f–%.4f" %
              (city, bbox[0], bbox[1], bbox[2], bbox[3]))
    gx0 = min(v["bbox"][0] for v in info.values())
    gx1 = max(v["bbox"][1] for v in info.values())
    gy0 = min(v["bbox"][2] for v in info.values())
    gy1 = max(v["bbox"][3] for v in info.values())
    print("总粗过滤范围 %.4f–%.4f / %.4f–%.4f" % (gx0, gx1, gy0, gy1))

    out = {c: {"road": [], "highway": []} for c in cities}
    cnt = {c: {} for c in cities}

    class RoadHandler(osmium.SimpleHandler):
        def way(self, w):
            """处理一条道路要素，按等级筛选并简化几何。"""
            h = w.tags.get("highway")
            if h not in FCLASS_SET:
                return
            coords = []
            for nd in w.nodes:
                loc = nd.location
                if loc.valid():
                    coords.append((loc.lon, loc.lat))
            if len(coords) < 2:
                return
            # 总 bbox 粗过滤（绝大多数全国道路在此被排除）
            if not any(gx0 <= x <= gx1 and gy0 <= y <= gy1 for x, y in coords):
                return
            key = "highway" if h in HIGHWAY_FCLASS else "road"
            # 逐城精确判断
            for city, v in info.items():
                x0, x1, y0, y1 = v["bbox"]
                if not any(x0 <= x <= x1 and y0 <= y <= y1 for x, y in coords):
                    continue
                if args.min_metre > 0 and seg_len_m(coords) < args.min_metre:
                    continue
                simp = simplify(coords, args)
                if simp is None:
                    continue
                out[city][key].append(simp)
                cnt[city][h] = cnt[city].get(h, 0) + 1

    handler = RoadHandler()
    print("开始扫描 PBF（1.6GB 全国文件约需数分钟，请耐心等待）...")
    handler.apply_file(pbf, locations=True)
    return info, out, cnt


def process_pbf(pbf, cities, args):
    """处理 PBF 数据并写回所有目标城市的地图文件。"""
    info, out, cnt = collect_pbf(pbf, cities, args)
    tag = "OSM PBF %s (ODbL)" % os.path.basename(pbf)
    for city in cities:
        v = info[city]
        print("\n--- %s 分类 %s ---" % (city, dict(sorted(cnt[city].items()))))
        write_result(city, v["jp"], v["data"], out[city], args, tag)


# ---------------------------------------------------------------- 主流程
def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("city", nargs="?", help="城市名，如 郑州；--all 时省略")
    ap.add_argument("gpkg", nargs="?", help=".gpkg 或 .gpkg.zip 路径；--all / --pbf 时省略")
    ap.add_argument("--all", action="store_true", help="处理全部内置城市，用内置省份映射")
    ap.add_argument("--pbf", help="OSM 全国 .osm.pbf 文件路径（一次扫描多城）")
    ap.add_argument("--cities", help="--pbf 时指定城市，逗号分隔；默认全部内置城市")
    ap.add_argument("--pad", type=float, default=0.10)
    ap.add_argument("--eps", type=float, default=0.0004)
    ap.add_argument("--max-pts", type=int, default=40)
    ap.add_argument("--min-len", type=int, default=2)
    ap.add_argument("--min-metre", type=float, default=300)
    ap.add_argument("--replace", action="store_true")
    ap.add_argument("--dry", action="store_true")
    args = ap.parse_args()

    if args.pbf:
        if not os.path.exists(args.pbf):
            raise SystemExit("找不到 PBF：%s" % args.pbf)
        cities = ([c.strip() for c in args.cities.split(",") if c.strip()]
                  if args.cities else list(CITY_GPKG.keys()))
        print("===== PBF 模式：%s，城市 %s =====" % (args.pbf, ",".join(cities)))
        process_pbf(args.pbf, cities, args)
        return 0

    if args.all:
        items = list(CITY_GPKG.items())
    elif args.city:
        gpkg = args.gpkg or os.path.join(
            OSM_DIR, CITY_GPKG.get(args.city, args.city) + "-261130-free.gpkg.zip")
        items = [(args.city, gpkg)]
    else:
        ap.error("需给出城市名、--all 或 --pbf")

    for i, (city, prov) in enumerate(items, 1):
        gpkg = prov if prov.lower().endswith((".gpkg", ".zip")) else os.path.join(
            OSM_DIR, prov + "-261130-free.gpkg.zip")
        print("\n===== %d/%d %s <- %s =====" % (i, len(items), city, os.path.basename(gpkg)))
        process_gpkg(city, gpkg, args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
