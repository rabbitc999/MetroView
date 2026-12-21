# -*- coding: utf-8 -*-
"""分析 G 盘上的 Overpass OSM JSON 原始数据（13 个城市/地区）。

这些是 Overpass API 的原始输出（elements: node/way/relation），
与 Metro Editor 的地图 JSON 不是同一套格式，这里做独立体检：
规模、线路类型、车站坐标、ref/颜色/起讫点缺失、编码问题等。

用法：python tools/analyze_osm_raw.py [--out <json报告>]
"""
from __future__ import annotations

import json
import os
import re
import sys
from collections import Counter, defaultdict

FILES = [
    ("上海地铁~江苏地铁", "G:/上海地铁~江苏地铁.json"),
    ("北京", "G:/北京地铁.json"),
    ("南京", "G:/南京地铁.json"),
    ("合肥", "G:/合肥地铁.json"),
    ("深圳", "G:/深圳地铁.json"),
    ("广州", "G:/广州地铁.json"),
    ("哈尔滨", "G:/哈尔滨地铁.json"),
    ("徐州", "G:/徐州地铁.json"),
    ("天津", "G:/天津地铁.json"),
    ("西安", "G:/西安地铁.json"),
    ("郑州", "G:/郑州地铁.json"),
    ("重庆", "G:/重庆地铁.json"),
    ("成都", "G:/成都地铁.json"),
]

# 会被当成「轨道交通」的 route=* 取值
RAIL_ROUTES = {"subway", "light_rail", "tram", "train", "monorail", "metro", "suburban"}

MOJIBAKE = re.compile(r"[ÂÃÎÐÑ][\u0080-\u00ff]|å[\u0080-\u00ff]{3}|æ[\u0080-\u00ff]|ä¸|æ\u00b7|å[\u0080-\u00bf]")


def is_mojibake(s: str) -> bool:
    """检测字符串是否出现 UTF-8 被误解码的乱码。"""
    return bool(s) and bool(MOJIBAKE.search(s))


def haversine(a, b):
    """两点球面直线距离，单位 km。"""
    import math
    lon1, lat1 = a
    lon2, lat2 = b
    R = 6371.0088
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


def analyze(name: str, path: str) -> dict:
    """分析 OSM 原始数据质量，输出乱码、站点与关系统计。"""
    with open(path, "rb") as fp:
        raw = fp.read()
    mojibake_bytes = raw.count(b"\xc3\xaf\xc2\xbc\xc2\x9a") + raw.count(b"\xc3\xa3\xc2\xa2")
    data = json.loads(raw.decode("utf-8"))

    elements = data.get("elements", [])
    types = Counter(e.get("type") for e in elements)

    nodes = {}          # id -> (lat, lon)
    stations = []       # 站点候选
    stops = []          # 站点候选（含 stop 节点）
    ways = {}           # id -> (tags, refs)
    relations = []
    node_tag_count = 0

    # ---- 第一遍：节点与 way ----
    for e in elements:
        t = e.get("type")
        if t == "node":
            nid = e.get("id")
            if "lat" in e and "lon" in e:
                nodes[nid] = (e["lat"], e["lon"])
            tags = e.get("tags")
            if tags:
                node_tag_count += 1
                pt = (e.get("lat"), e.get("lon"))
                if tags.get("public_transport") == "station" or "railway" in tags and tags.get("railway") in (
                        "station", "halt", "subway_entrance"):
                    stations.append((nid, tags, pt))
                elif tags.get("public_transport") == "stop_position" or tags.get("railway") == "platform":
                    stops.append((nid, tags, pt))
        elif t == "way":
            ways[e.get("id")] = (e.get("tags") or {}, e.get("nodes") or [])
        elif t == "relation":
            relations.append(e)

    # ---- 关系：route_master / route ----
    route_masters = []
    routes = []
    other_rel = 0
    for rel in relations:
        tags = rel.get("tags") or {}
        rt = tags.get("type")
        if rt == "route_master":
            route_masters.append(rel)
        elif rt == "route":
            routes.append(rel)
        else:
            other_rel += 1

    def rel_members(rel):
        """Overpass out geom 模式：way 成员带内联 geometry（ref 是合成字符串）。"""
        out = []
        for m in rel.get("members") or []:
            if m.get("type") != "way":
                continue
            geom = m.get("geometry")
            if geom:
                pts = [(g["lat"], g["lon"]) for g in geom if "lat" in g and "lon" in g]
            else:
                ref = m.get("ref")
                if ref in ways:
                    pts = [nodes[r] for r in ways[ref][1] if r in nodes]
                else:
                    continue
            if pts:
                out.append(pts)
        return out

    def route_geometry(rel):
        """把 relation 的 way 几何拼成折线。"""
        pts = []
        for seg in rel_members(rel):
            if pts and seg[0] == pts[-1]:
                seg = seg[1:]
            elif pts and seg[-1] == pts[0]:
                seg = seg[:-1]
            pts.extend(seg)
        return pts

    # ---- 线路统计 ----
    by_mode = Counter()
    route_rows = []
    total_len = 0.0
    seen_refs = defaultdict(list)
    for rel in routes:
        tags = rel.get("tags") or {}
        mode = tags.get("route", "?")
        by_mode[mode] += 1
        if mode not in RAIL_ROUTES:
            continue
        pts = route_geometry(rel)
        length = 0.0
        for i in range(len(pts) - 1):
            length += haversine(pts[i], pts[i + 1])
        total_len += length
        ref = tags.get("ref", "")
        rname = tags.get("name", "")
        # stop 成员（站序）
        stop_names = []
        for m in (rel.get("members") or []):
            if m.get("type") == "node" and m.get("role") in ("stop", "stop_entry_only", "stop_exit_only"):
                nm = ""
                if "tags" in m and m["tags"]:
                    nm = m["tags"].get("name") or ""
                stop_names.append(nm)
        seen_refs[ref].append(rname)
        route_rows.append({
            "ref": ref,
            "name": rname,
            "name_zh": tags.get("name:zh", ""),
            "mode": mode,
            "network": tags.get("network", ""),
            "operator": tags.get("operator", ""),
            "colour": tags.get("colour", ""),
            "from": tags.get("from", ""),
            "to": tags.get("to", ""),
            "state": tags.get("state", ""),
            "opening_date": tags.get("opening_date", ""),
            "length_km": round(length, 2),
            "nodes_in_geom": len(pts),
            "n_stops": len(stop_names),
            "stop_names": stop_names,
            "mojibake": is_mojibake(rname) or is_mojibake(ref),
        })

    rail_routes = route_rows

    # 按 mode 聚合长度与条数
    mode_len = defaultdict(float)
    mode_cnt = Counter()
    for r in rail_routes:
        mode_len[r["mode"]] += r["length_km"]
        mode_cnt[r["mode"]] += 1
    urban_modes = {"subway", "light_rail", "tram", "monorail", "metro"}

    # ---- 站点统计 ----
    st_names = []
    st_missing_coord = 0
    st_modes = Counter()
    st_with_ref = 0
    st_without_ref = []
    for nid, tags, pt in stations:
        nm = tags.get("name") or tags.get("name:zh") or tags.get("name:en") or ""
        st_names.append(nm)
        if pt[0] is None:
            st_missing_coord += 1
        st_modes[tags.get("railway") or tags.get("public_transport") or "?"] += 1
        if tags.get("ref"):
            st_with_ref += 1
        else:
            st_without_ref.append(nm)

    # ---- bbox ----
    lats = [p[0] for p in nodes.values() if p[0] is not None]
    lons = [p[1] for p in nodes.values() if p[1] is not None]

    # ---- route_master 的线路成员（线路清单的权威来源） ----
    master_line_count = Counter()
    master_networks = Counter()
    for m in route_masters:
        members = [mm for mm in (m.get("members") or []) if mm.get("type") == "relation"]
        master_line_count[len(members)] += 1
        mt = m.get("tags") or {}
        if mt.get("network"):
            master_networks[mt["network"]] += 1

    # 线路成员是否带 colour / from-to
    line_rel_tags = []
    for m in route_masters:
        for mm in (m.get("members") or []):
            if mm.get("type") == "relation":
                t = mm.get("tags") or {}
                line_rel_tags.append(t)

    # ---- 规划/在建要素 ----
    planned_ways = 0
    for tags, refs in ways.values():
        if tags.get("construction") in ("rail", "subway", "light_rail", "tram", "monorail") \
                or tags.get("railway") in ("construction", "proposed") \
                or tags.get("construction:railway"):
            planned_ways += 1

    # ---- 站名 ----
    st_counter = Counter(n for n in st_names if n)
    dup_stations = {k: v for k, v in st_counter.items() if v > 1}
    st_moji = [n for n in st_counter if is_mojibake(n)]

    return {
        "name": name,
        "file": os.path.basename(path),
        "size_mb": round(len(raw) / 1048576.0, 1),
        "osm_base": data.get("osm3s", {}).get("timestamp_osm_base", ""),
        "generator": data.get("generator", ""),
        "element_types": dict(types),
        "total_elements": len(elements),
        "nodes_with_tags": node_tag_count,
        "stations": len(stations),
        "stop_positions": len(stops),
        "stations_missing_coord": st_missing_coord,
        "stations_missing_ref": len(st_without_ref),
        "station_modes": dict(st_modes),
        "unique_station_names": len(st_counter),
        "duplicate_station_names": len(dup_stations),
        "station_name_mojibake": len(st_moji),
        "planned_ways": planned_ways,
        "relations_total": len(relations),
        "route_masters": len(route_masters),
        "routes_total": len(routes),
        "routes_by_mode": dict(by_mode),
        "mode_count": dict(mode_cnt),
        "mode_length_km": {k: round(v, 1) for k, v in sorted(mode_len.items(), key=lambda kv: -kv[1])},
        "urban_rail_routes": sum(mode_cnt.get(m, 0) for m in urban_modes),
        "urban_rail_length_km": round(sum(mode_len.get(m, 0.0) for m in urban_modes), 1),
        "rail_routes": len(rail_routes),
        "rail_length_km": round(total_len, 1),
        "rail_missing_ref": sum(1 for r in rail_routes if not r["ref"]),
        "rail_missing_colour": sum(1 for r in rail_routes if not r["colour"]),
        "rail_missing_fromto": sum(1 for r in rail_routes if not (r["from"] and r["to"])),
        "rail_missing_geom": sum(1 for r in rail_routes if r["length_km"] == 0),
        "rail_stop_total": sum(r["n_stops"] for r in rail_routes),
        "master_networks": dict(master_networks),
        "master_member_counts": dict(master_line_count),
        "rail_route_rows": route_rows,
        "bbox": [round(min(lons), 4), round(min(lats), 4), round(max(lons), 4), round(max(lats), 4)] if lons else None,
        "mojibake_bytes": mojibake_bytes,
        "mojibake_routes": sum(1 for r in rail_routes if r["mojibake"]),
    }


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    out_path = None
    args = sys.argv[1:]
    if "--out" in args:
        out_path = args[args.index("--out") + 1]
        del args[args.index("--out"): args.index("--out") + 2]

    # 位置参数优先：可传任意 OSM 原始 JSON 的路径（也支持目录）
    targets = []
    for a in args:
        if os.path.isdir(a):
            for fn in sorted(os.listdir(a)):
                if fn.endswith(".json"):
                    targets.append(os.path.join(a, fn))
        elif os.path.exists(a):
            targets.append(a)
    pairs = [(os.path.splitext(os.path.basename(p))[0], p) for p in targets] or FILES

    report = []
    for name, path in pairs:
        if not os.path.exists(path):
            print("!! 缺失:", path)
            continue
        print("分析中: %s ..." % name, flush=True)
        try:
            r = analyze(name, path)
        except Exception as exc:  # noqa: BLE001
            print("!! %s 失败: %s" % (name, exc))
            continue
        report.append(r)
        print("   线路 %d 条 / %.1f km / 站点 %d / 关系 %d"
              % (r["rail_routes"], r["rail_length_km"], r["stations"], r["relations_total"]), flush=True)

    if out_path:
        with open(out_path, "w", encoding="utf-8") as fp:
            json.dump(report, fp, ensure_ascii=False, indent=1)
        print("报告已写出:", out_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
