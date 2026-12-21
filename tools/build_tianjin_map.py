# -*- coding: utf-8 -*-
"""从高德 2026 天津线网站序 + OSM（WGS-84）生成天津轨道交通 JSON。

三处与别的城市不同的处理
------------------------
1. **4 号线是两条断开的线**：南段（东南角—新兴村，14 站，2021-12-28）与
   北段（小街—西站，16 站，2025-07-08）中间「西站—河北大街—东南角」未建成，
   各自独立运营。高德总览页只列了北段（16 站），南段整段缺失，所以南段作为
   TJ4 的**额外方向**补进来（站名从 OSM 南段 relation 的 stop 按最近车站节点认）。
2. **票价是「区间数」不是里程**：天津 1~8、10、11 号线与津静线、Z4 线统一
   「5 站 4 区间内 2 元、6~10 站 3 元、11~16 站 4 元、16 站以上 5 元」，与里程无关。
   App 只吃里程阶梯，这里按天津线网平均区间 1.35 km 折算（1 号线 38.7 km / 28 区间）。
3. **9 号线分两段计价**（天津站—中山门按区间、中山门—东海路按里程，全程 9 元），
   同样折进里程阶梯，见 price.systems 的 note。

用法：
    python tools/build_tianjin_map.py
"""

from __future__ import annotations

import collections
import json
import math
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
OUT = os.path.join(MAP_DIR, "天津地铁.json")
CACHE = os.path.join(HERE, "tianjin_gaode_stations.json")
OSM_FILE = "G:/天津地铁_geom_full.json"

# key: 高德线路名；value: (App lineId, 显示名, ref, 颜色, 开通年, 编组, 最高速, 英文名)
LINE_META = {
    "1号线":  ("TJ1",  "1号线",  "1",   "#CB333B", 1984, ["6B"], 80,  "Line 1"),
    "2号线":  ("TJ2",  "2号线",  "2",   "#E1E000", 2012, ["6B"], 80,  "Line 2"),
    "3号线":  ("TJ3",  "3号线",  "3",   "#00ACD0", 2012, ["6B"], 80,  "Line 3"),
    "4号线":  ("TJ4",  "4号线",  "4",   "#007A33", 2021, ["6B"], 80,  "Line 4"),
    "5号线":  ("TJ5",  "5号线",  "5",   "#DE6D10", 2018, ["6B"], 80,  "Line 5"),
    "6号线":  ("TJ6",  "6号线",  "6",   "#994878", 2016, ["6B"], 80,  "Line 6"),
    "7号线":  ("TJ7",  "7号线",  "7",   "#C6893F", 2025, ["6B"], 100, "Line 7"),
    "8号线":  ("TJ8",  "8号线",  "8",   "#714993", 2026, ["6B"], 80,  "Line 8"),
    "9号线":  ("TJ9",  "9号线",  "9",   "#0047BB", 2004, ["4B"], 100, "Line 9 (Jinbin)"),
    "10号线": ("TJ10", "10号线", "10",  "#C4D600", 2022, ["6B"], 80,  "Line 10"),
    "11号线": ("TJ11", "11号线", "11",  "#002D72", 2023, ["6B"], 80,  "Line 11"),
    "Z4线":   ("TJZ4", "Z4线",   "Z4",  "#A57FB2", 2025, ["6B"], 120, "Line Z4"),
    "津静线": ("TJJJ", "津静线", "津静线", "#F8B5C4", 2023, ["6B"], 120, "Jinjing Line"),
}

# 4 号线南段（高德漏列）：站名从 OSM relation 的 stop 按最近车站节点认
EXTRA_RELS = {
    "TJ4": [("南段", 13652090)],                          # 东南角 → 新兴村
}

# 天津区间计价折算到里程（平均区间 1.35 km）：
#   ≤5 站/4 区间 2 元 → ≤5.4 km；6~10 站 → ≤12.2 km；11~16 站 → ≤20.3 km；16 站以上 5 元
FARE_SEGMENTS = [
    (0, 5.4, 2), (5.4, 12.2, 3), (12.2, 20.3, 4), (20.3, 300, 5),
]

# 9 号线是独立计价系统：天津站—中山门按区间（6 站 3 元），中山门—东海路按里程
# （起步 2 元递增 1 元、全程 6 元），全程 9 元。App 支持多计价系统（跨系统各自收
# 起步价），所以单独成表；实测三个锚点：2 km→2 元、7 km→3 元、51.5 km→9 元。
FARE_TJ9 = [
    (0, 3, 2), (3, 8, 3), (8, 16, 4), (16, 26, 5),
    (26, 36, 6), (36, 44, 7), (44, 48, 8), (48, 300, 9),
]


def clean(s: str) -> str:
    """规范化站名：去掉括号补充说明与首尾空白。"""
    return re.sub(r"[（(].*?[）)]", "", s or "").strip()


def base(s: str) -> str:
    """返回站名匹配基名：去括号补充说明与后缀。"""
    return clean(s).split("·")[0].strip()


def hav_km(lon1, lat1, lon2, lat2) -> float:
    """两点球面距离（km），按 WGS-84 经纬度近似。"""
    r = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h))) / 1000.0


def load_osm():
    """读取 OSM 数据并建立站点与关系索引。"""
    d = json.load(open(OSM_FILE, encoding="utf-8"))
    pts = collections.defaultdict(list)
    for e in d["elements"]:
        if e.get("type") != "node" or e.get("lat") is None:
            continue
        t = e.get("tags") or {}
        # 天津的车站名大量挂在 `railway=stop` + `subway=yes` 的停车点节点上，
        # 只认 railway=station 会漏掉一半站（1 号线 29 站只能认出 18 个）。
        if not (t.get("public_transport") == "station"
                or t.get("railway") in ("station", "halt", "platform", "stop")
                or t.get("subway") == "yes"):
            continue
        nm = t.get("name") or t.get("name:zh")
        if nm:
            pts[clean(nm)].append((e["lon"], e["lat"]))
    coord = {}
    for nm, arr in pts.items():
        lons = sorted(p[0] for p in arr)
        lats = sorted(p[1] for p in arr)
        coord[nm] = (lons[len(lons) // 2], lats[len(lats) // 2])
    rels = [e for e in d["elements"] if e.get("type") == "relation"
            and (e.get("tags") or {}).get("route") == "subway"]
    return coord, rels


def rel_stops(rel):
    """提取 relation 的 stop 成员坐标。"""
    return [(m["lat"], m["lon"]) for m in rel.get("members", [])
            if m.get("type") == "node" and str(m.get("role") or "").startswith("stop")
            and m.get("lat") is not None]


def pick_relation(ref, count, rels):
    """按参考值、站数和坐标重合度挑选最合适的 OSM relation。"""
    cands = []
    for r in rels:
        t = r.get("tags") or {}
        if str(t.get("ref") or "") != str(ref):
            continue
        stops = rel_stops(r)
        if not stops:
            continue
        cands.append(((abs(len(stops) - count), -len(stops)), r))
    if not cands:
        return None, []
    cands.sort(key=lambda x: x[0])
    return cands[0][1], rel_stops(cands[0][1])


def names_by_snap(stops, coord):
    """OSM stop（无 name）→ 最近的带名车站节点站名。"""
    out = []
    for la, lo in stops:
        best = None
        for nm, (x, y) in coord.items():
            d = hav_km(lo, la, x, y) * 1000
            if best is None or d < best[0]:
                best = (d, nm)
        out.append(best[1] if best and best[0] <= 400 else None)
    return out


def build_sequence(names, coord):
    """按 OSM 站序拼接站点坐标，缺失项用相邻站插值补齐。"""
    entries = []
    for nm in names:
        entries.append([nm, coord.get(base(nm))])
    known = [i for i, e in enumerate(entries) if e[1] is not None]
    if not known:
        raise SystemExit("没有任何可用坐标：" + ",".join(names[:3]))
    for i, e in enumerate(entries):
        if e[1] is not None:
            continue
        prev = next((k for k in reversed(known) if k < i), None)
        nxt = next((k for k in known if k > i), None)
        if prev is None:
            e[1] = entries[nxt][1]
        elif nxt is None:
            e[1] = entries[prev][1]
        else:
            t = (i - prev) / (nxt - prev)
            a, b = entries[prev][1], entries[nxt][1]
            e[1] = (a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)
    return [(nm, (round(c[0], 6), round(c[1], 6))) for nm, c in entries]


def make_direction(lid, idx, seq, loop=False):
    """根据站序与坐标生成方向对象（含里程与几何）。"""
    names = [n for n, _ in seq]
    pts = [p for _, p in seq]
    st = []
    for i, nm in enumerate(names):
        if i + 1 < len(pts):
            nxt = round(hav_km(pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1]), 3)
        elif loop and len(pts) > 1:
            nxt = round(hav_km(pts[-1][0], pts[-1][1], pts[0][0], pts[0][1]), 3)
        else:
            nxt = None
        st.append({"name": nm, "next": nxt, "dwell_time": None, "city": "天津"})
    return {
        "id": "%s_%d" % (lid, idx),
        "start": names[0], "end": names[-1],
        "is_loop": loop, "is_fast": False, "direction_type": "",
        "station": st, "routings": [], "express_stops": [],
        "is_future": False, "is_future_removed": False,
        "connect_station": None, "via_directions": [], "waypoints": [],
    }


def build():
    """读取站点清单与 OSM 数据，构建并写出城市地图 JSON。"""
    # 复用站序缓存；OSM stop 没名字，需吸附到最近的带名车站。
    lists = json.load(open(CACHE, encoding="utf-8"))
    coord, rels = load_osm()
    with open(os.path.join(MAP_DIR, "上海地铁.json"), encoding="utf-8") as f:
        template = json.load(f)

    line_data = {}
    station_coords = collections.defaultdict(list)
    station_lines = collections.defaultdict(list)

    def add_dirs(lid, seq, meta):
        """把站序生成的正反方向追加到线路对象中。"""
        cur = line_data[lid]["direction"]
        fwd = make_direction(lid, len(cur), seq)
        rev = make_direction(lid, len(cur) + 1, list(reversed(seq)))
        line_data[lid]["direction"].extend([fwd, rev])
        for d in (fwd, rev):
            for s in d["station"]:
                nm = s["name"]
                station_lines[nm].append((lid, d["start"], d["end"]))
                xy = next((p for n, p in seq if n == nm), None)
                if xy:
                    station_coords[nm].append(xy)

    for key, meta in LINE_META.items():
        if key not in lists:
            print("高德缺线路：" + key, file=sys.stderr)
            continue
        lid, lname, ref, color, year, formation, speed, en = meta
        names = [clean(n) for n in lists[key]]
        rel, stops = pick_relation(ref, len(names), rels)
        if rel is None:
            print("OSM 找不到 relation：" + key, file=sys.stderr)
            continue
        seq = build_sequence(names, coord)
        hit = sum(1 for n in names if base(n) in coord)
        line_data[lid] = {
            "name": lname, "english_name": en, "city": "天津", "color": color,
            "open_year": year, "maxspeed": speed, "formation": formation,
            "power_kw": None, "brake": None, "special": None, "disabled": False,
            "pending": False, "image": None, "link": None, "resource_links": [],
            "direction": [], "fare_system": "tj9" if lid == "TJ9" else "metro",
        }
        add_dirs(lid, seq, meta)
        print("%-6s %2d 站 rel %-8s 坐标 %d/%d%s" % (
            key, len(seq), rel["id"], hit, len(names),
            "" if hit == len(names) else "  ← 有插值"))

    # 额外方向（4 号线南段）
    for lid, items in EXTRA_RELS.items():
        if lid not in line_data:
            continue
        for tag, rid in items:
            rel = next((r for r in rels if r["id"] == rid), None)
            if rel is None:
                print("额外 relation 缺失：%s %s" % (lid, rid), file=sys.stderr)
                continue
            stops = rel_stops(rel)
            names = names_by_snap(stops, coord)
            seq = build_sequence([n or "未知站" for n in names], coord)
            add_dirs(lid, seq, LINE_META["4号线"])
            print("%-6s %2d 站 rel %-8s 追加方向「%s」" % (lid, len(seq), rid, tag))

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            item = {"id": lid, "start": a, "end": b}
            if item not in lines:
                lines.append(item)
        stations.append({"name": nm, "lon": lo, "lat": la, "city": "天津",
                         "otherNames": [], "lines": lines, "link": []})
    stations.sort(key=lambda s: s["name"])

    transfers = []
    for nm, entries in station_lines.items():
        ids = sorted({e[0] for e in entries})
        for i, a in enumerate(ids):
            for b in ids[i + 1:]:
                transfers.append({"station": nm, "from": a, "to": b,
                                  "type": "HALL", "time": 240})

    price = json.loads(json.dumps(template["price"], ensure_ascii=False))
    price["default_fare"] = 2
    price["segments"] = [{"rangeStart": a, "rangeEnd": b, "fare": f}
                         for a, b, f in FARE_SEGMENTS]
    price["specialLines"] = []
    # 计价系统写进地图后，App 按 fare_system 分段结算票价。
    price["systems"] = [
        {"id": "metro", "name": "轨道交通", "mode": "ladder", "combine": True,
         "note": "天津按乘坐区间数计价：5 站 4 区间内 2 元、6~10 站 3 元、"
                 "11~16 站 4 元、16 站以上 5 元；本表按线网平均区间 1.35 km 折算为里程。"},
        {"id": "tj9", "name": "9号线（津滨轻轨）", "mode": "ladder", "combine": False,
         "segments": [{"rangeStart": a, "rangeEnd": b, "fare": f}
                      for a, b, f in FARE_TJ9],
         "note": "9 号线独立计价：天津站—中山门按区间（6 站 3 元），中山门—东海路按里程"
                 "（起步 2 元、递增 1 元、全程 6 元），全程 9 元。与其他线路换乘时两端"
                 "各自计价，最高 11 元。"},
    ]

    open_times = []
    headway_rules = []
    for lid in line_data:
        if lid == "TJ11":
            start, end = "06:00", "22:55"
        else:
            start, end = "06:00", "22:30"
        open_times.append({"line_id": lid, "start_time": start, "end_time": end})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 450,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "22:30", "seconds": 450,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    data = {
        "key_city": "天津", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-05", "other_cities": [],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [{
            "Id": "TJM", "Name": "天津市轨道交通集团有限公司", "ShortName": "天津地铁",
            "EnName": "Tianjin Rail Transit Group", "Country": "中国", "City": "天津",
            "Founded": 2000, "Website": "https://www.tjgdjt.com",
            "Hotline": "022-96596",
            "Description": "负责天津轨道交通 1、2、3、4、5、6、7、8、9、10、11 号线"
                           "及 Z4 线、津静线的运营。",
            "LogoBase64": None, "Lines": all_ids,
        }],
        "stations": stations, "lines": line_data, "transfers": transfers,
        "open_times": open_times, "headway_rules": headway_rules,
        "crowd_rules": [], "dwell_rules": [], "speed_limits": [],
        "special_line_rules": [], "virtual_transfers": [],
        "station_modes": [], "depots": [], "labels": [], "zones": [],
        "run_time_calibration": None, "basemap": None,
        "history": {
            "ops": [],
            "canon": {lid: line_data[lid]["direction"][0]["id"] for lid in all_ids},
            "lines": {},
        },
    }
    text = json.dumps(data, ensure_ascii=False, indent=1) + chr(10)
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print("写出 {}: {} 线 / {} 方向 / {} 站 / {} 换乘 / {:.0f} KB".format(
        OUT, len(line_data), sum(len(v["direction"]) for v in line_data.values()),
        len(stations), len(transfers), len(text.encode("utf-8")) / 1024))


if __name__ == "__main__":
    build()
