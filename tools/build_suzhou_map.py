# -*- coding: utf-8 -*-
"""从高德 2026 苏州线网站序 + OSM（WGS-84）生成苏州轨道交通 JSON。

三处与别的城市不同的处理
------------------------
1. **4 号线要拆成主线 + 支线两个运营交路**：主线「龙道浜 ↔ 同里」31 站，
   支线「红庄 ↔ 木里」8 站（红庄及其以南 7 站）。两者在红庄分叉、各自独立发车，
   App 里是同一个 `SZ4` 的 4 个方向（主线往返 + 支线往返）。高德没有支线卡片，
   支线站表直接取 7 号线「红庄」及其以南那 8 站（两条线共用这段走廊）。
2. **3/6/7/11 号线的 OSM relation 与官方口径对不上**，已由 `tools/synth_suzhou.py`
   合成过：3 号线东延段（戈巷街、唯亭）借用 11 号线 relation、7 号线红庄以南
   借用 4 号线支线走廊、6 号线把「南斜步 → 桑田岛」这段拼回来、11 号线从
   「花桥 → 横山」50 余站里截出唯亭—花桥。本脚本只认站数吻合的那条。
3. **票价是里程分段**：起步 2 元含 6 km，6~16 km 每 1 元乘 5 km，
   16~30 km 每 1 元乘 7 km，30 km 以上每 1 元乘 9 km —— 直接就是 App 的阶梯模型，
   不需要像天津那样折算。

用法：
    python tools/build_suzhou_map.py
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
OUT = os.path.join(MAP_DIR, "苏州地铁.json")
CACHE = os.path.join(HERE, "suzhou_gaode_stations.json")
OSM_FILE = "G:/苏州地铁_geom_full.json"

# key: 高德线路名；value: (App lineId, 显示名, ref, 颜色, 开通年, 编组, 最高速, 英文名)
# 颜色取 OSM relation 的 `colour` 标签（与官方标识色一致），11 号线 OSM 标的是
# 很淡的 #f1c6a6，地图上几乎看不见，按官方「香槟色」压深成 #C7A267。
LINE_META = {
    "1号线":  ("SZ1",  "1号线",  "1",  "#5CB439", 2012, ["4B"], 80,  "Line 1"),
    "2号线":  ("SZ2",  "2号线",  "2",  "#E60000", 2013, ["5B"], 80,  "Line 2"),
    "3号线":  ("SZ3",  "3号线",  "3",  "#F57B00", 2019, ["6B"], 80,  "Line 3"),
    "4号线":  ("SZ4",  "4号线",  "4",  "#0072CE", 2017, ["6B"], 80,  "Line 4"),
    "5号线":  ("SZ5",  "5号线",  "5",  "#E93CAC", 2021, ["6B"], 80,  "Line 5"),
    "6号线":  ("SZ6",  "6号线",  "6",  "#3FB9E4", 2024, ["6B"], 80,  "Line 6"),
    "7号线":  ("SZ7",  "7号线",  "7",  "#A77BCA", 2024, ["6B"], 80,  "Line 7"),
    "8号线":  ("SZ8",  "8号线",  "8",  "#A09200", 2024, ["6B"], 80,  "Line 8"),
    "11号线": ("SZ11", "11号线", "11", "#C7A267", 2023, ["6B"], 120, "Line 11"),
}

# 支线方向：高德缓存里的线路名 + 起始下标（红庄是 7 号线的第 20 站）
EXTRA_DIRS = {
    "SZ4": [("支线", "7号线", 20)],
}

# 苏州里程分段计价：起步 2 元含 6 km；6~16 km 每 1 元 5 km；16~30 km 每 1 元 7 km；
# 30 km 以上每 1 元 9 km。区间端点即「该段票价的上界」。
FARE_SEGMENTS = [
    (0, 6, 2), (6, 11, 3), (11, 16, 4), (16, 23, 5), (23, 30, 6),
    (30, 39, 7), (39, 48, 8), (48, 57, 9), (57, 66, 10), (66, 75, 11),
    (75, 84, 12), (84, 300, 13),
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
        # 苏州的站名挂在 `railway=station` / `public_transport=station` 上，
        # 合成脚本补的「群力」也按这两个标签写。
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
    """按「ref + 站数差」挑 relation：合成过的线站数完全吻合，自然排在第一位。"""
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
        st.append({"name": nm, "next": nxt, "dwell_time": None, "city": "苏州"})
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
    # 复用已缓存的高德站序，避免重复联网；几何仍以 OSM relation 为准。
    lists = json.load(open(CACHE, encoding="utf-8"))
    coord, rels = load_osm()
    with open(os.path.join(MAP_DIR, "上海地铁.json"), encoding="utf-8") as f:
        template = json.load(f)

    line_data = {}
    station_coords = collections.defaultdict(list)
    station_lines = collections.defaultdict(list)

    def add_dirs(lid, seq):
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
        if len(stops) != len(names):
            print("  警告：%s 高德 %d 站 / OSM rel %s %d 站"
                  % (key, len(names), rel["id"], len(stops)), file=sys.stderr)
        seq = build_sequence(names, coord)
        hit = sum(1 for n in names if base(n) in coord)
        line_data[lid] = {
            "name": lname, "english_name": en, "city": "苏州", "color": color,
            "open_year": year, "maxspeed": speed, "formation": formation,
            "power_kw": None, "brake": None, "special": None, "disabled": False,
            "pending": False, "image": None, "link": None, "resource_links": [],
            "direction": [], "fare_system": "metro",
        }
        add_dirs(lid, seq)
        print("%-6s %2d 站 rel %-10s 坐标 %d/%d%s" % (
            key, len(seq), rel["id"], hit, len(names),
            "" if hit == len(names) else "  ← 有插值"))

    # 4 号线支线：高德无卡片，站表取 7 号线红庄以南（与支线共走廊）
    for lid, items in EXTRA_DIRS.items():
        if lid not in line_data:
            continue
        for tag, src_line, start in items:
            names = [clean(n) for n in lists[src_line][start:]]
            seq = build_sequence(names, coord)
            add_dirs(lid, seq)
            print("%-6s %2d 站 追加方向「%s」（%s → %s）" % (
                lid, len(seq), tag, names[0], names[-1]))

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            item = {"id": lid, "start": a, "end": b}
            if item not in lines:
                lines.append(item)
        stations.append({"name": nm, "lon": lo, "lat": la, "city": "苏州",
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
    price["fare_cap"] = 13
    # 计价系统写进地图后，App 按 fare_system 分段结算票价。
    price["systems"] = [
        {"id": "metro", "name": "轨道交通", "mode": "ladder", "combine": True,
         "note": "苏州按里程分段计价：起步 2 元含 6 公里，6~16 公里每 1 元乘 5 公里，"
                 "16~30 公里每 1 元乘 7 公里，30 公里以上每 1 元乘 9 公里。"},
    ]

    open_times = []
    headway_rules = []
    for lid in line_data:
        start, end = ("06:00", "22:45") if lid == "SZ11" else ("06:00", "22:30")
        open_times.append({"line_id": lid, "start_time": start, "end_time": end})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 420,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "22:30", "seconds": 420,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    data = {
        "key_city": "苏州", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-05", "other_cities": [],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [{
            "Id": "SZG", "Name": "苏州市轨道交通集团有限公司", "ShortName": "苏州地铁",
            "EnName": "Suzhou Rail Transit Group", "Country": "中国", "City": "苏州",
            "Founded": 2002, "Website": "http://www.sz-mtr.com",
            "Hotline": "0512-69899000",
            "Description": "负责苏州轨道交通 1、2、3、4、5、6、7、8、11 号线的运营。",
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
