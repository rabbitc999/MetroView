# -*- coding: utf-8 -*-
"""从 OSM 全国 PBF 提取背景要素（水域 / 河流 / 绿地 / 建筑）写进城市 JSON。

与 gpkg_roads.py 同源（osmium 流式解析），一次扫描可处理多个城市 bbox。
分类口径对齐 gpkg_background.py：
    water     natural=water / water=* / landuse=reservoir 的面
    green     landuse=forest|grass|meadow|park|recreation_ground / natural=wood|grassland 的面
    building  building=* 的面
    river     waterway=river|canal|stream 的线

几何 WGS-84，面取外环，RDP 抽稀 + 限点，交给 map.js 的 backgroundInit() 渲染。

用法：
    python tools/pbf_background.py <pbf> --cities 西安,哈尔滨 [--pad 0.12] [--replace] [--dry]

依赖：pip install osmium（pyosmium）
"""
import argparse
import json
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gpkg_background import rdp, thin, area_m2  # noqa: E402

MAP_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                       "app", "src", "main", "assets", "map")

GREEN_TAGS = {
    "forest", "grass", "meadow", "park", "recreation_ground",
    "wood", "grassland", "village_green", "nature_reserve",
}
RIVER_TAGS = {"river", "canal", "stream"}


def seg_len_m(pts):
    """计算折线长度（米）。"""
    total = 0.0
    for (x1, y1), (x2, y2) in zip(pts, pts[1:]):
        total += math.hypot((x2 - x1) * 111320 * math.cos(math.radians(y1)),
                            (y2 - y1) * 110540)
    return total


def city_bbox(city, pad):
    """从城市地图的站点坐标计算外包矩形并按 pad 外扩。"""
    jp = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(jp, encoding="utf-8"))
    xs = [s["lon"] for s in data["stations"]]
    ys = [s["lat"] for s in data["stations"]]
    return (min(xs) - pad, max(xs) + pad, min(ys) - pad, max(ys) + pad), data, jp


# 一次扫描 PBF 同时服务多个城市，避免重复解析几十 MB 文件。
def collect(pbf, cities, args):
    """扫描 PBF 并收集目标城市范围内的要素。"""
    import osmium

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

    out = {c: {"water": [], "river": [], "green": [], "building": []} for c in cities}
    cnt = {c: {} for c in cities}

    def in_bbox(pts, bb):
        """判断几何是否有任一点落在指定范围内。"""
        x0, x1, y0, y1 = bb
        return any(x0 <= x <= x1 and y0 <= y <= y1 for x, y in pts)

    class Handler(osmium.SimpleHandler):
        def way(self, w):
            """判断 PBF 中的 way 是否是需要采集的背景面要素。"""
            t = w.tags
            is_area = t.get("area") == "yes" or (
                t.get("natural") == "water" or t.get("landuse") in GREEN_TAGS
                or t.get("natural") in ("wood", "grassland")
                or t.get("building") not in (None, "no"))
            ww = t.get("waterway")
            kind = None
            if is_area:
                if t.get("natural") == "water" or t.get("water") or t.get("landuse") == "reservoir":
                    kind = "water"
                elif t.get("landuse") in GREEN_TAGS or t.get("natural") in ("wood", "grassland"):
                    kind = "green"
                elif t.get("building"):
                    kind = "building"
            elif ww in RIVER_TAGS:
                kind = "river"
            if kind is None:
                return

            coords = []
            for nd in w.nodes:
                loc = nd.location
                if loc.valid():
                    coords.append((loc.lon, loc.lat))
            if len(coords) < (4 if kind != "river" else 2):
                return
            if not any(gx0 <= x <= gx1 and gy0 <= y <= gy1 for x, y in coords):
                return

            min_area = {"water": args.water, "green": args.green, "building": args.building}.get(kind, 0)
            max_pts = {"building": 24}.get(kind, 80)
            eps = args.eps * (0.7 if kind == "building" else (1.5 if kind == "river" else 1.0))

            for city, v in info.items():
                bb = v["bbox"]
                if not in_bbox(coords, bb):
                    continue
                pts = coords[:]
                if kind == "river":
                    simp = rdp(pts, eps)
                    if len(simp) < 2:
                        continue
                    geom = [[x, y] for x, y in thin(simp, max_pts)]
                else:
                    # 闭合面：首尾同点
                    if pts[0] != pts[-1]:
                        continue
                    if area_m2(pts) < min_area:
                        continue
                    simp = rdp(pts, eps)
                    if len(simp) < 4:
                        continue
                    geom = [[x, y] for x, y in thin(simp, max_pts)]
                out[city][kind].append([[round(x, 5), round(y, 5)] for x, y in geom])
                cnt[city][kind] = cnt[city].get(kind, 0) + 1

    h = Handler()
    print("开始扫描 PBF（全国 1.6GB 约需数分钟）...")
    h.apply_file(pbf, locations=True, idx="flex_mem")
    return info, out, cnt


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("pbf")
    ap.add_argument("--cities", required=True)
    ap.add_argument("--pad", type=float, default=0.12)
    ap.add_argument("--water", type=float, default=8000)
    ap.add_argument("--green", type=float, default=30000)
    ap.add_argument("--building", type=float, default=3000)
    ap.add_argument("--eps", type=float, default=0.00012)
    ap.add_argument("--replace", action="store_true")
    ap.add_argument("--dry", action="store_true")
    args = ap.parse_args()
    cities = [c.strip() for c in args.cities.split(",") if c.strip()]
    info, out, cnt = collect(args.pbf, cities, args)
    tag = "OSM PBF %s (ODbL)" % os.path.basename(args.pbf)
    for city in cities:
        v = info[city]
        print("\n--- %s 分类 %s ---" % (city, dict(sorted(cnt[city].items()))))
        body = json.dumps(out[city], ensure_ascii=False, separators=(",", ":"))
        print("  合计约 %.2f MB" % (len(body.encode("utf-8")) / 1048576))
        if args.dry:
            continue
        data = v["data"]
        old = data.get("background") or {}
        merged = {}
        for k in ("water", "river", "green", "building"):
            merged[k] = out[city][k]
        # 保留道路图层
        for k in ("road", "highway"):
            if k in old:
                merged[k] = old[k]
        merged["source"] = tag
        data["background"] = merged
        json.dump(data, open(v["jp"], "w", encoding="utf-8", newline="\n"),
                  ensure_ascii=False, indent=1)
        print("  已写入", v["jp"])


if __name__ == "__main__":
    main()
