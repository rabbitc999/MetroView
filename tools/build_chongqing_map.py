# -*- coding: utf-8 -*-
"""从高德 2026 重庆线网站序 + 用户给的 OSM（WGS-84）生成重庆轨道交通 JSON。

2/3 号线在 OSM 里是 route=monorail，不是 subway；3 号线空港支线、
6 号线国博支线/东站段都作为同一 App 线路的多个方向。
线路几何随后由 tools/osm_tracks.py 补进 lines[id].geometry，
底图背景由 tools/gpkg_background.py 补进 background。

用法：
    python tools/build_chongqing_map.py
"""

from __future__ import annotations

import collections
import difflib
import json
import math
import os
import re
import sys

import requests

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
OUT = os.path.join(MAP_DIR, "重庆地铁.json")
CACHE = os.path.join(HERE, "chongqing_gaode_stations.json")
OSM_FILE = "G:/重庆地铁.json"
AMAP_URL = "https://gaode.com/ssr/subway/chongqing-5000"

# key: 高德线路名；value: (App lineId, 显示名, ref, 颜色, 开通年, 编组, 最高速, 英文名, 是否环线)
LINE_META = {
    "1号线":             ("CQ1",  "1号线",  "1",  "#E4002B", 2011, ["6B"],   100, "Line 1", False),
    "2号线":             ("CQ2",  "2号线",  "2",  "#007A33", 2005, ["4节", "6节"], 80, "Line 2", False),
    "3号线":             ("CQ3",  "3号线",  "3",  "#003DA5", 2011, ["6节", "8节"], 80, "Line 3", False),
    "轨道交通3号线(空港线)": ("CQ3",  "3号线",  "3",  "#003DA5", 2016, ["6节"], 80, "Line 3 Airport Branch", False),
    "4号线":             ("CQ4",  "4号线",  "4",  "#DC8633", 2018, ["6As"], 100, "Line 4", False),
    "5号线":             ("CQ5",  "5号线",  "5",  "#00A3E0", 2017, ["6As"], 100, "Line 5", False),
    "6号线":             ("CQ6",  "6号线",  "6",  "#F67599", 2014, ["6B"],  100, "Line 6", False),
    "6号线东站段":        ("CQ6",  "6号线",  "6",  "#F67599", 2025, ["6B"],  100, "Line 6 East Station Branch", False),
    "轨道交通国博线":      ("CQ6",  "6号线",  "6",  "#F67599", 2013, ["6B"],  100, "Line 6 Guobo Branch", False),
    "9号线":             ("CQ9",  "9号线",  "9",  "#862041", 2021, ["6As"], 100, "Line 9", False),
    "10号线":            ("CQ10", "10号线", "10", "#3C1053", 2017, ["6As"], 100, "Line 10", False),
    "15号线":            ("CQ15", "15号线", "15", "#0057B8", 2025, ["6节快线"], 140, "Line 15", False),
    "18号线":            ("CQ18", "18号线", "18", "#2CD5C4", 2023, ["6As"], 100, "Line 18", False),
    "环线":              ("CQHB", "环线",   "环", "#F2A900", 2018, ["6As"], 100, "Loop Line", True),
    "江跳线":            ("CQJT", "江跳线", "JT", "#A87C4F", 2022, ["6As"], 120, "Jiang-Tiao Line", False),
    "璧铜线":            ("CQBT", "璧铜线", "BT", "#0057B8", 2024, ["4As"], 140, "Bi-Tong Line", False),
}

# 重庆中心城区统一里程计价：2 元起步、10 元封顶。
FARE_SEGMENTS = [
    (0, 4, 2), (4, 8, 3), (8, 12, 4),
    (12, 17, 5), (17, 23, 6), (23, 30, 7),
    (30, 40, 8), (40, 55, 9), (55, 75, 10),
    (75, 200, 10),
]

JIANGJIN_STATIONS = {"石林寺", "九龙园", "双福", "享堂", "江津高铁", "圣泉寺"}
TONGLIANG_STATIONS = {"河边", "大路", "庆隆", "科创新城", "铜梁龙城天街", "铜梁西"}

# 1 号线这 5 个站在 OSM 导出里没有带名节点，坐标按 relation stop 顺序补。
STATION_OVERRIDES = {
    "璧山": (106.2287644, 29.6148411),
    "尖顶坡": (106.2892252, 29.6099421),
    "赖家桥": (106.3774576, 29.6127061),
    "双碑": (106.4403366, 29.6082759),
    "石井坡": (106.4402667, 29.5919838),
}


def clean(s: str) -> str:
    """规范化站名：去掉括号补充说明与首尾空白。"""
    return re.sub(r"[（(].*?[）)]", "", s or "").strip()


def fetch_station_lists() -> dict:
    """抓取高德线路页的站序，失败时读取本地缓存。"""
    try:
        text = requests.get(AMAP_URL, timeout=25).text
        cards = []
        for part in text.split('<article class="subway_line-card__Wg56Q">')[1:]:
            m = re.search(r'<h3 class="subway_line-name__d_dOQ">(.*?)</h3>', part)
            if not m:
                continue
            label = m.group(1)
            names = re.findall(r'<span class="subway_station__wh29v">(.*?)</span>', part)
            if names:
                cards.append((label, names))
        if len(cards) >= 16:
            result = dict(cards)
            with open(CACHE, "w", encoding="utf-8") as f:
                json.dump(result, f, ensure_ascii=False, indent=1)
            return result
    except Exception as exc:                                   # noqa: BLE001
        print("高德抓取失败，改用缓存：", exc, file=sys.stderr)
    if os.path.exists(CACHE):
        with open(CACHE, encoding="utf-8") as f:
            return json.load(f)
    raise SystemExit("没有站序数据：高德抓取失败且无本地缓存")


def hav_km(lon1, lat1, lon2, lat2) -> float:
    """两点球面距离（km），按 WGS-84 经纬度近似。"""
    r = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h))) / 1000.0


def load_osm():
    """读取 OSM 数据并建立站点与关系索引。"""
    with open(OSM_FILE, encoding="utf-8") as f:
        d = json.load(f)
    nodes = collections.defaultdict(list)
    for e in d["elements"]:
        if e.get("type") != "node" or e.get("lat") is None:
            continue
        t = e.get("tags") or {}
        if t.get("public_transport") == "station" or t.get("railway") in ("station", "halt", "platform"):
            nm = clean(t.get("name") or t.get("name:zh") or "")
            if nm:
                nodes[nm].append((e["lon"], e["lat"]))
    grid = collections.defaultdict(list)
    for nm, pts in nodes.items():
        for lo, la in pts:
            grid[(int(la * 20), int(lo * 20))].append((nm, lo, la))
    rels = [e for e in d["elements"]
            if e.get("type") == "relation"
            and (e.get("tags") or {}).get("route") in ("subway", "monorail", "light_rail")
            and ("重庆" in ((e.get("tags") or {}).get("network") or "")
                 or "重庆" in ((e.get("tags") or {}).get("name") or ""))]
    return nodes, grid, rels


def snap_name(m, grid):
    """把无名称的 OSM stop 吸附到最近的带名车站。"""
    if m.get("lat") is None:
        return None
    lat, lon = m["lat"], m["lon"]
    best, bd = None, 1e18
    for di in (-1, 0, 1):
        for dj in (-1, 0, 1):
            for nm, lo, la in grid.get((int(lat * 20) + di, int(lon * 20) + dj), ()):
                dd = hav_km(lon, lat, lo, la) * 1000
                if dd < bd:
                    best, bd = nm, dd
    return best if bd <= 400 else None


def pick_relation(ref, count, rels, grid):
    """按参考值、站数和坐标重合度挑选最合适的 OSM relation。"""
    cands = []
    for r in rels:
        t = r.get("tags", {})
        if t.get("ref") != ref:
            continue
        stops = [m for m in r.get("members", [])
                 if m.get("role") == "stop" and m.get("lat") is not None]
        snapped = [snap_name(m, grid) for m in stops]
        score = (abs(len(stops) - count),
                 0 if t.get("network") == "重庆轨道交通" else 1,
                 -len(stops))
        cands.append((score, r, stops, snapped))
    if not cands:
        raise SystemExit("OSM 找不到线路 relation: " + ref)
    cands.sort(key=lambda x: x[0])
    return cands[0][1], cands[0][2], cands[0][3]


def build_sequence(names, stops, snapped, nodes):
    """按 OSM 站序拼接站点坐标，缺失项用相邻站插值补齐。"""
    high = [clean(n) for n in names]
    osm = [clean(n) if n else "" for n in snapped]
    entries = []
    if stops and any(osm):
        matcher = difflib.SequenceMatcher(None, high, osm, autojunk=False)
        for tag, i1, i2, j1, j2 in matcher.get_opcodes():
            if tag == "equal":
                for k in range(i2 - i1):
                    j = j1 + k
                    entries.append([high[i1 + k], (stops[j]["lon"], stops[j]["lat"])])
            else:
                for i in range(i1, i2):
                    nm = high[i]
                    coord = STATION_OVERRIDES.get(nm)
                    pts = nodes.get(nm)
                    if coord is None and pts:
                        coord = (sum(p[0] for p in pts) / len(pts),
                                 sum(p[1] for p in pts) / len(pts))
                    entries.append([nm, coord])
    else:
        for nm in high:
            coord = STATION_OVERRIDES.get(nm)
            pts = nodes.get(nm)
            if coord is None and pts:
                coord = (sum(p[0] for p in pts) / len(pts),
                         sum(p[1] for p in pts) / len(pts))
            entries.append([nm, coord])

    known = [i for i, e in enumerate(entries) if e[1] is not None]
    if not known:
        if not stops:
            raise SystemExit("线路没有任何可用坐标：" + ",".join(high[:3]))
        fallback = (stops[0]["lon"], stops[0]["lat"])
        for e in entries:
            e[1] = fallback
    else:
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
    return [(nm, (round(x, 6), round(y, 6))) for nm, (x, y) in entries]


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
        st.append({"name": nm, "next": nxt, "dwell_time": None, "city": "重庆"})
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
    # 高德站序为准，OSM relation 只供几何；支线要保留两份站序变体。
    lists = fetch_station_lists()
    nodes, grid, rels = load_osm()
    with open(os.path.join(MAP_DIR, "上海地铁.json"), encoding="utf-8") as f:
        template = json.load(f)

    station_coords = collections.defaultdict(list)
    line_data = {}
    station_lines = collections.defaultdict(list)

    for key, meta in LINE_META.items():
        if key not in lists:
            print("高德缺线路：" + key, file=sys.stderr)
            continue
        lid, lname, ref, color, year, formation, speed, en, loop = meta
        names = lists[key]
        rel, stops, snapped = pick_relation(ref, len(names), rels, grid)
        seq = build_sequence(names, stops, snapped, nodes)
        fwd = make_direction(lid, len(line_data.get(lid, {}).get("direction", [])), seq, loop)
        rev_seq = list(reversed(seq))
        rev = make_direction(lid, len(line_data.get(lid, {}).get("direction", [])) + 1, rev_seq, loop)

        if lid not in line_data:
            line_data[lid] = {
                "name": lname, "english_name": en, "city": "重庆", "color": color,
                "open_year": year, "maxspeed": speed, "formation": formation,
                "power_kw": None, "brake": None, "special": None, "disabled": False,
                "pending": False, "image": None, "link": None, "resource_links": [],
                "direction": [], "fare_system": "metro",
            }
        line_data[lid]["direction"].extend([fwd, rev])

        for d in (fwd, rev):
            for s in d["station"]:
                nm = s["name"]
                xy = next((p for n, p in seq if n == nm), None) or \
                     next((p for n, p in rev_seq if n == nm), None)
                if xy:
                    station_coords[nm].append(xy)
                station_lines[nm].append((lid, d["start"], d["end"]))

        print("{:18s} {:3d} 站  OSM relation {}  站点坐标 {}/{} 命中".format(
            key, len(seq), rel["id"],
            sum(1 for n in (clean(x) for x in names) if n in nodes), len(names)))

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            if {"id": lid, "start": a, "end": b} not in lines:
                lines.append({"id": lid, "start": a, "end": b})
        city = "江津" if nm in JIANGJIN_STATIONS else ("铜梁" if nm in TONGLIANG_STATIONS else "重庆")
        stations.append({"name": nm, "lon": lo, "lat": la, "city": city,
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
    price["systems"] = [{"id": "metro", "name": "轨道交通", "mode": "ladder",
                         "combine": True, "note": "重庆中心城区轨道交通统一按里程分段计费"}]

    open_times = []
    headway_rules = []
    for lid in line_data:
        if lid == "CQ15":
            start, end = "07:30", "20:30"
        elif lid in ("CQ18", "CQHB"):
            start, end = "06:30", "23:00"
        else:
            start, end = "06:30", "22:30"
        open_times.append({"line_id": lid, "start_time": start, "end_time": end})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 420,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "22:00", "seconds": 480,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    data = {
        "key_city": "重庆", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-05", "other_cities": ["江津", "铜梁"],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [{
            "Id": "CQRT", "Name": "重庆市轨道交通（集团）有限公司", "ShortName": "重庆轨道",
            "EnName": "Chongqing Rail Transit", "Country": "中国", "City": "重庆",
            "Founded": 1992, "Website": "https://www.cqmetro.cn",
            "Hotline": "023-68002222",
            "Description": "负责重庆轨道交通 1、2、3、4、5、6、9、10、15、18 号线、环线及江跳线、璧铜线的运营。",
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
