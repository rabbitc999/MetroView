# -*- coding: utf-8 -*-
"""深挖：真重复站（同名不同坐标）、跨城站名冲突、stop 节点名可解析率、规划线路覆盖。"""
from __future__ import annotations

import json
import os
import sys
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from analyze_osm_raw import FILES, RAIL_ROUTES, is_mojibake  # noqa: E402

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_deep.json")


def load_city(path):
    """读取城市 OSM JSON 并按节点/关系分类。"""
    data = json.load(open(path, encoding="utf-8"))
    els = data["elements"]
    nodes = {}
    node_tags = {}
    for e in els:
        if e.get("type") == "node":
            if "lat" in e:
                nodes[e["id"]] = (e["lat"], e["lon"])
            if e.get("tags"):
                node_tags[e["id"]] = e["tags"]
    rels = [e for e in els if e.get("type") == "relation"]
    return data, els, nodes, node_tags, rels


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    out = {}
    all_names = defaultdict(list)   # 站名 -> [(城市, lat, lon)]

    for name, path in FILES:
        if not os.path.exists(path):
            continue
        print("深挖:", name, flush=True)
        data, els, nodes, node_tags, rels = load_city(path)

        # --- 站点实体（public_transport=station / railway=station|halt|subway_entrance） ---
        st_pts = defaultdict(list)   # 站名 -> [(lat,lon)]
        for e in els:
            if e.get("type") != "node":
                continue
            t = e.get("tags") or {}
            if t.get("public_transport") == "station" or t.get("railway") in ("station", "halt"):
                nm = t.get("name") or t.get("name:zh") or ""
                if not nm:
                    continue
                st_pts[nm].append((e.get("lat"), e.get("lon")))

        # 真重复：同名但坐标不同（>150m）
        import math

        def dist(a, b):
            """计算两点距离（米），经纬度按局部平面近似。"""
            if None in (a[0], b[0]):
                return 1e9
            return math.hypot((a[0] - b[0]) * 111.0, (a[1] - b[1]) * 95.0)

        true_dup = {}
        for nm, pts in st_pts.items():
            far = []
            for i in range(len(pts)):
                for j in range(i + 1, len(pts)):
                    if dist(pts[i], pts[j]) > 0.15:
                        far.append((pts[i], pts[j]))
                        break
            if far:
                true_dup[nm] = far

        for nm in st_pts:
            if nm in st_pts and st_pts[nm]:
                all_names[nm].append((name, st_pts[nm][0]))

        # --- 线路关系：stop 成员名可解析率 ---
        urban = [r for r in rels if (r.get("tags") or {}).get("type") == "route"
                 and (r.get("tags") or {}).get("route") in RAIL_ROUTES]
        stop_total = 0
        stop_named = 0
        stop_named_tag = 0
        for rel in urban:
            for m in (rel.get("members") or []):
                if m.get("type") != "node":
                    continue
                role = m.get("role") or ""
                if not role.startswith("stop"):
                    continue
                stop_total += 1
                if m.get("tags") and (m["tags"].get("name") or m["tags"].get("name:zh")):
                    stop_named_tag += 1
                nid = m.get("ref")
                nt = node_tags.get(nid) or {}
                if nt.get("name") or nt.get("name:zh"):
                    stop_named += 1

        # --- 规划/在建线路：relation 里含 construction:route 或成员 way 为 construction ---
        planned_rel = []
        for rel in urban:
            t = rel.get("tags") or {}
            if t.get("construction:route"):
                planned_rel.append((t.get("name") or t.get("ref", ""), t.get("construction:route")))

        # --- network 分布 ---
        nets = defaultdict(int)
        for rel in urban:
            nets[(rel.get("tags") or {}).get("network", "(无)")] += 1

        out[name] = {
            "station_entities": len(st_pts),
            "true_duplicate_stations": {k: v[:3] for k, v in list(true_dup.items())[:60]},
            "true_dup_count": len(true_dup),
            "stop_members": stop_total,
            "stop_name_via_relation_tag": stop_named_tag,
            "stop_name_via_node_tag": stop_named,
            "networks": dict(nets),
            "planned_relations": planned_rel[:30],
        }

    # --- 跨城同名 ---
    cross = {}
    for nm, lst in all_names.items():
        cities = {c for c, _ in lst}
        if len(cities) > 1:
            cross[nm] = lst
    out["_cross_city_name_conflicts"] = cross

    with open(OUT, "w", encoding="utf-8") as fp:
        json.dump(out, fp, ensure_ascii=False, indent=1)

    # ---- 控制台摘要 ----
    print("\n=== 站点要素 / 真重复站 / stop 名可解析率 ===")
    for name in [n for n, _ in FILES if n in out]:
        o = out[name]
        rate = 100.0 * o["stop_name_via_node_tag"] / max(1, o["stop_members"])
        print("%-18s 站点要素=%-5d 真重复=%-4d stop成员=%-6d 名字可解析=%-6d (%.1f%%) 网络数=%d" % (
            name, o["station_entities"], o["true_dup_count"], o["stop_members"],
            o["stop_name_via_node_tag"], rate, len(o["networks"])))
    print("\n跨城同名站名: %d 组" % len(cross))
    for nm, lst in list(cross.items())[:25]:
        print("   %-14s %s" % (nm, " | ".join("%s(%.4f,%.4f)" % (c, p[0], p[1]) for c, p in lst[:4])))


if __name__ == "__main__":
    sys.exit(main())
