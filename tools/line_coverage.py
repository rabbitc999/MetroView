# -*- coding: utf-8 -*-
"""诊断：高德站序里的每一站，离 OSM relation 的轨道线有多远。

用来预判 `tools/osm_tracks.py` 能不能建出轨道：站点离线 >350 m 的，那一段
span 会建不出来，地图上就会「断线」——这种情况要么是 OSM 缺站（站是后来新增
的），要么是站坐标本身偏了。

用法：
    python tools/line_coverage.py 苏州 tools/suzhou_gaode_stations.json "G:/苏州地铁_geom_full.json" 1,2,3,4,5,6,7,8,11
"""

from __future__ import annotations

import json
import math
import sys
import re
from collections import defaultdict


def clean(s):
    """规范化站名：去掉括号补充说明与首尾空白。"""
    return re.sub(r"[（(].*?[）)]", "", s or "").strip()


def base(s):
    """返回站名匹配基名：去括号补充说明与后缀。"""
    return clean(s).split("·")[0].strip()


def hav(p, q):
    """两点球面大圆距离，单位 km。"""
    lon1, lat1, lon2, lat2 = map(math.radians, [p[0], p[1], q[0], q[1]])
    h = math.sin((lat2 - lat1) / 2) ** 2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 2 * 6371008.8 * math.asin(min(1.0, math.sqrt(h)))


def off_poly(path, lon, lat):
    """计算站点到折线的最短距离（km）。"""
    best = 1e18
    kx = 111320.0 * math.cos(math.radians(lat))
    ky = 110540.0
    tx, ty = lon * kx, lat * ky
    for i in range(len(path) - 1):
        px, py = path[i][0] * kx, path[i][1] * ky
        qx, qy = path[i + 1][0] * kx, path[i + 1][1] * ky
        dx, dy = qx - px, qy - py
        L2 = dx * dx + dy * dy
        t = 0.0 if L2 < 1e-12 else max(0.0, min(1.0, ((tx - px) * dx + (ty - py) * dy) / L2))
        d = math.hypot(px + t * dx - tx, py + t * dy - ty)
        if d < best:
            best = d
    return best


def rel_path(rel):
    """提取 relation 成员的坐标折线。"""
    pts = []
    for m in rel.get("members", []):
        if m.get("type") == "way" and m.get("geometry"):
            for g in m["geometry"]:
                pts.append((g["lon"], g["lat"]))
    return pts


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    city, cache, osm = sys.argv[1], sys.argv[2], sys.argv[3]
    refs = sys.argv[4].split(",") if len(sys.argv) > 4 else None

    gaode = json.load(open(cache, encoding="utf-8"))
    d = json.load(open(osm, encoding="utf-8"))
    nodes = {}
    for e in d["elements"]:
        if e.get("type") == "node" and "lat" in e:
            t = e.get("tags") or {}
            nm = t.get("name")
            if nm:
                nodes.setdefault(clean(nm), []).append((e["lon"], e["lat"]))
    coord = {k: (sorted(p[0] for p in v)[len(v) // 2], sorted(p[1] for p in v)[len(v) // 2])
             for k, v in nodes.items()}
    rels = [e for e in d["elements"] if e.get("type") == "relation"
            and (e.get("tags") or {}).get("route") in ("subway", "monorail", "light_rail", "tram")]

    print("%s：%d 条 relation，%d 个站名节点" % (city, len(rels), len(coord)))
    for r in rels:
        t = r["tags"]
        ref = str(t.get("ref") or "")
        if refs and ref not in refs:
            continue
        path = rel_path(r)
        stops = [m for m in r["members"]
                 if m["type"] == "node" and str(m.get("role") or "").startswith("stop") and "lat" in m]
        if not path:
            print("  %-30s 无轨道几何" % str(t.get("name"))[:30])
            continue
        far = []
        for m in stops:
            nm = None
            best = 1e18
            for k, v in coord.items():
                dd = hav(v, (m["lon"], m["lat"]))
                if dd < best:
                    best, nm = dd, k
            off = off_poly(path, m["lon"], m["lat"])
            if off > 200:
                far.append((nm or "?", round(off), best))
        tail = ""
        if far:
            tail = "  离轨>200m: " + ", ".join("%s %.0fm" % (a, b) for a, b, _ in far[:6])
        print("  %-32s rel %-9s stops %-3d 线长 %6.1fkm%s" % (
            str(t.get("name"))[:32], r["id"], len(stops),
            sum(hav(path[i], path[i + 1]) for i in range(len(path) - 1)) / 1000, tail))


if __name__ == "__main__":
    main()
