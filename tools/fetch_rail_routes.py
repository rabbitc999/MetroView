# -*- coding: utf-8 -*-
"""拉取 OSM 里的铁路 route relation（有序停靠站 + 线位），用于校正城际站序与走向。

为什么需要：手写城际数据时站序和坐标都是估的，一旦顺序错（比如把
沙田/厚街 前后颠倒），map.js 的 Hermite 平滑会把线画成 100° 以上急折的
怪形状。route relation 自带 `stop` 成员顺序，是权威站序。

用法：
    python tools/fetch_rail_routes.py sz
    python tools/fetch_rail_routes.py gz bj sh
    python tools/fetch_rail_routes.py sz --match 穗深
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import overpass as ov  # noqa: E402

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_json")
REGIONS = {
    "sz": (22.30, 113.00, 23.60, 114.95),
    "gz": (22.30, 112.60, 23.90, 114.05),
    "bj": (39.40, 115.30, 40.70, 117.20),
    "sh": (30.65, 120.85, 31.60, 121.70),
}


def fetch(region, match=None):
    """从远端数据源抓取数据并写入本地缓存文件。"""
    s, w, n, e = REGIONS[region]
    bb = "%.4f,%.4f,%.4f,%.4f" % (s, w, n, e)
    name_filter = '["name"~"%s"]' % match if match else ""
    q = ('[out:json][timeout:120];'
         'relation["route"~"^(train|light_rail|subway)$"]%s(%s);out body;' % (name_filter, bb))
    print("[%s] 查询 route relation…" % region)
    els = ov.query(q, tries=2)
    rels = []
    for el in els:
        if el.get("type") != "relation":
            continue
        tags = el.get("tags") or {}
        stops, geom = [], []
        for m in el.get("members") or []:
            role = m.get("role") or ""
            if m.get("type") == "node" and role in ("stop", "stop_entry_only",
                                                   "stop_exit_only", "forward_stop",
                                                   "backward_stop"):
                stops.append({"ref": m.get("ref"), "role": role})
            elif m.get("type") == "way" and role == "":
                geom.append(m.get("ref"))
        rels.append({
            "id": el.get("id"),
            "name": tags.get("name", ""),
            "name_en": tags.get("name:en", ""),
            "from": tags.get("from", ""),
            "to": tags.get("to", ""),
            "operator": tags.get("operator", ""),
            "route": tags.get("route", ""),
            "stops": stops,
            "way_refs": geom,
            "tags": tags,
        })
    os.makedirs(OUT_DIR, exist_ok=True)
    p = os.path.join(OUT_DIR, "rail_route_%s%s.json" % (
        region, ("_" + match) if match else ""))
    with open(p, "w", encoding="utf-8") as f:
        json.dump(rels, f, ensure_ascii=False, indent=1)
    print("[%s] %d 条 relation -> %s" % (region, len(rels), p))
    for r in rels[:40]:
        print("   %-6s %-28s %2d 靠站  %s -> %s" % (
            r["id"], r["name"][:28], len(r["stops"]), r["from"][:10], r["to"][:10]))
    return p


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("regions", nargs="+")
    ap.add_argument("--match", default=None)
    a = ap.parse_args()
    for rg in a.regions:
        if rg not in REGIONS:
            print("未知区域 %s" % rg)
            continue
        fetch(rg, a.match)
