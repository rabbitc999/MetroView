# -*- coding: utf-8 -*-
"""导出某条 OSM route relation 的有序停靠站（站名 + 坐标）。

用途：校正自制城际数据的**站序**。手写站序一旦错位（例如把
洪梅→沙田→厚街 写成 洪梅→厚街→沙田），map.js 的 Hermite 平滑会
把线画成急折的怪形状；route relation 的 stop 成员顺序才是权威。

用法：
    python tools/dump_route.py 21171640            # 穗深城际 竹料→深圳机场
    python tools/dump_route.py 18529443 --json out.json
"""

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import overpass as ov  # noqa: E402

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_json")


def dump(rel_id):
    """把关系数据按指定格式写出，便于人工检查。"""
    q = ('[out:json][timeout:90];rel(%d);out body;>;out skel qt;' % rel_id)
    els = ov.query(q, tries=2)
    rel = None
    nodes = {}
    ways = {}
    for e in els:
        if e.get("type") == "relation":
            rel = e
        elif e.get("type") == "node":
            nodes[e["id"]] = e
        elif e.get("type") == "way":
            ways[e["id"]] = e
    if rel is None:
        raise SystemExit("没取到 relation %d" % rel_id)
    tags = rel.get("tags") or {}
    out = {"id": rel_id, "name": tags.get("name", ""), "from": tags.get("from", ""),
           "to": tags.get("to", ""), "operator": tags.get("operator", ""),
           "stops": [], "way_count": 0}
    for m in rel.get("members") or []:
        role = m.get("role") or ""
        if m.get("type") == "node" and "stop" in role:
            nd = nodes.get(m.get("ref"))
            if not nd:
                continue
            nm = (nd.get("tags") or {}).get("name", "")
            out["stops"].append({"name": nm, "lat": nd["lat"], "lon": nd["lon"],
                                 "role": role})
        elif m.get("type") == "way":
            out["way_count"] += 1
    return out


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("rel_id", type=int, nargs="+")
    ap.add_argument("--json", default=None)
    a = ap.parse_args()
    allout = []
    for rid in a.rel_id:
        r = dump(rid)
        allout.append(r)
        print("\n=== %s  %s -> %s  (%d 站, %d 段路径)"
              % (r["name"], r["from"], r["to"], len(r["stops"]), r["way_count"]))
        for i, s in enumerate(r["stops"], 1):
            print("  %2d. %-14s %9.5f,%9.5f" % (i, s["name"], s["lat"], s["lon"]))
    if a.json:
        os.makedirs(OUT_DIR, exist_ok=True)
        p = a.json if os.path.isabs(a.json) else os.path.join(OUT_DIR, a.json)
        with open(p, "w", encoding="utf-8") as f:
            json.dump(allout, f, ensure_ascii=False, indent=1)
        print("\n写入 %s" % p)
