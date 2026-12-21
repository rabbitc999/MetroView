# -*- coding: utf-8 -*-
"""从高德 2026 西安线网站序 + 用户给的 OSM（WGS-84）生成西安地铁 JSON。

站名以高德线网页为准（12 条线、约 300 座车站），站点坐标与区间距离取自 OSM
relation 的 stop 成员；线路几何随后由 tools/osm_tracks.py 补进
lines[id].geometry，底图背景由 gpkg_roads.py / gpkg_background.py 补进 background。

用法：
    python tools/build_xian_map.py
"""

from __future__ import annotations

import collections
import json
import math
import os
import re
import sys

import requests

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
OUT = os.path.join(MAP_DIR, "西安地铁.json")
CACHE = os.path.join(HERE, "xian_gaode_stations.json")
OSM_FILE = "G:/西安地铁.json"
AMAP_URL = "https://gaode.com/ssr/subway/xian-6101"

# key: 高德线路名；value: (App lineId, 颜色, 开通年, 编组, 最高速, 英文名, OSM ref)
LINE_META = {
    "1号线":    ("XA1",  "#e60012", 2013, ["6B"], 80, "Line 1", "1"),
    "2号线":    ("XA2",  "#005bac", 2011, ["6B"], 80, "Line 2", "2"),
    "3号线":    ("XA3",  "#e5007d", 2016, ["6B"], 80, "Line 3", "3"),
    "4号线":    ("XA4",  "#007f6e", 2018, ["6B"], 80, "Line 4", "4"),
    "5号线":    ("XA5",  "#a78b00", 2020, ["6B"], 80, "Line 5", "5"),
    "6号线":    ("XA6",  "#c8a227", 2020, ["6B"], 80, "Line 6", "6"),
    "8号线":    ("XA8",  "#f39200", 2024, ["6A"], 80, "Line 8", "8"),
    "9号线":    ("XA9",  "#d21400", 2020, ["6B"], 80, "Line 9", "9"),
    "10号线":   ("XA10", "#c6007e", 2024, ["6B"], 80, "Line 10", "10"),
    "14号线":   ("XA14", "#6f2c91", 2021, ["6B"], 100, "Line 14", "14"),
    "15号线":   ("XA15", "#009c7b", 2025, ["6A"], 80, "Line 15", "15"),
    "16号线":   ("XA16", "#004f9e", 2023, ["6B"], 80, "Line 16", "16"),
}

# 西安地铁：0-6 km 2 元，6-12 3 元，12-18 4 元，18 km 以上 5 元（每 6km 加 1 元，封顶视里程）
FARE_SEGMENTS = [(0, 6, 2), (6, 12, 3), (12, 18, 4), (18, 200, 5)]


def fetch_station_lists() -> dict:
    """抓取高德线路页的站序，失败时读取本地缓存。"""
    try:
        text = requests.get(AMAP_URL, timeout=25).text
        result = {}
        for part in text.split('<article class="subway_line-card__Wg56Q">')[1:]:
            m = re.search(r'<h3 class="subway_line-name__d_dOQ">(.*?)</h3>', part)
            if not m:
                continue
            names = re.findall(r'<span class="subway_station__wh29v">(.*?)</span>', part)
            if names:
                label = m.group(1).replace("号(环)线", "号线").replace("号环线", "号线")
                result[label] = names
        if len(result) >= 10:
            with open(CACHE, "w", encoding="utf-8") as f:
                json.dump(result, f, ensure_ascii=False, indent=1)
            return result
    except Exception as exc:                                   # noqa: BLE001
        print("高德抓取失败，改用缓存：", exc, file=sys.stderr)  # noqa: F821
    if os.path.exists(CACHE):
        with open(CACHE, encoding="utf-8") as f:
            return json.load(f)
    raise SystemExit("没有站序数据：高德抓取失败且无本地缓存")


def hav_km(lon1, lat1, lon2, lat2) -> float:
    """两点球面距离（km），按 WGS-84 经纬度近似。"""
    r = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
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
            nm = t.get("name") or t.get("name:zh") or ""
            if nm:
                nodes[nm].append((e["lon"], e["lat"]))
    grid = collections.defaultdict(list)
    for nm, pts in nodes.items():
        for lo, la in pts:
            grid[(int(la * 20), int(lo * 20))].append((nm, lo, la))
    rels = [e for e in d["elements"] if e.get("type") == "relation"
            and (e.get("tags", {}).get("name") or "").startswith("西安地铁")]
    return grid, rels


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
    return best if bd <= 500 else None


def pick_relation(ref, count, rels, grid):
    """按参考值、站数和坐标重合度挑选最合适的 OSM relation。"""
    cands = []
    for r in rels:
        tags = r.get("tags", {})
        if tags.get("ref") != ref or tags.get("route") != "subway":
            continue
        stops = [m for m in r.get("members", []) if m.get("role") == "stop" and m.get("lat") is not None]
        # 环线（8号线）取成员数接近的；普通线按站数差
        cands.append((abs(len(stops) - count), r["id"], r, stops))
    if not cands:
        raise SystemExit("OSM 找不到线路 relation: " + ref)
    cands.sort(key=lambda x: x[0])
    return cands[0][2], cands[0][3]


def build():
    """读取站点清单与 OSM 数据，构建并写出城市地图 JSON。"""
    # 高德站序与 OSM relation 坐标融合，缺坐标的站按相邻站插值。
    lists = fetch_station_lists()
    grid, rels = load_osm()
    with open(os.path.join(MAP_DIR, "上海地铁.json"), encoding="utf-8") as f:
        template = json.load(f)

    station_coords = collections.defaultdict(list)
    line_data = {}
    station_lines = collections.defaultdict(list)

    for label, names in lists.items():
        if label not in LINE_META:
            print("跳过高德线路（无元数据）:", label)
            continue
        lid, color, year, formation, speed, en, ref = LINE_META[label]
        rel, stops = pick_relation(ref, len(names), rels, grid)
        snapped = [snap_name(m, grid) for m in stops]
        # 用 OSM stop 顺序与高德站名对齐，判断正反
        fwd = sum(1 for a, b in zip(snapped, names) if a == b)
        rev = sum(1 for a, b in zip(snapped, names[::-1]) if a == b)
        if rev > fwd:
            names = names[::-1]
        # 站数与 OSM 不一致时，用高德站序 + OSM 站点坐标按站名吸附；缺的站按相邻插值
        if len(names) != len(stops):
            print(f"  {label}: 高德{len(names)}站 / OSM{len(stops)}站，按站名吸附坐标")
            coord_by_name = {}
            for m, nm in zip(stops, snapped):
                if nm and nm not in coord_by_name:
                    coord_by_name[nm] = (m["lon"], m["lat"])
            coords = []
            for nm in names:
                coords.append(coord_by_name.get(nm, (None, None)))
            # 插值补缺
            for i, c in enumerate(coords):
                if c[0] is not None:
                    continue
                prev = next((coords[j] for j in range(i - 1, -1, -1) if coords[j][0] is not None), None)
                nxt = next((coords[j] for j in range(i + 1, len(coords)) if coords[j][0] is not None), None)
                if prev and nxt:
                    coords[i] = ((prev[0] + nxt[0]) / 2, (prev[1] + nxt[1]) / 2)
                elif prev:
                    coords[i] = prev
                elif nxt:
                    coords[i] = nxt
                else:
                    coords[i] = (109.0, 34.3)
        else:
            coords = [(m["lon"], m["lat"]) for m in stops]
        for nm, (lo, la) in zip(names, coords):
            station_coords[nm].append((lo, la))

        def direction(idx, seq, pts):
            """根据站点序列与坐标生成方向对象。"""
            st = []
            for i, nm in enumerate(seq):
                nxt = None
                if i + 1 < len(pts):
                    nxt = round(hav_km(pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1]), 3)
                st.append({"name": nm, "next": nxt, "dwell_time": None, "city": "西安"})
                station_lines[nm].append((lid, seq[0], seq[-1]))
            return {
                "id": "%s_%d" % (lid, idx),
                "start": seq[0], "end": seq[-1],
                "is_loop": False, "is_fast": False, "direction_type": "",
                "station": st, "routings": [], "express_stops": [],
                "is_future": False, "is_future_removed": False,
                "connect_station": None, "via_directions": [], "waypoints": [],
            }

        line_data[lid] = {
            "name": label, "english_name": en, "city": "西安", "color": color,
            "open_year": year, "maxspeed": speed, "formation": formation,
            "power_kw": None, "brake": None, "special": None, "disabled": False,
            "pending": False, "image": None, "link": None, "resource_links": [],
            "direction": [direction(0, names, coords),
                          direction(1, names[::-1], coords[::-1])],
            "fare_system": "metro",
        }
        print(f"{label:10} {len(names):3} 站  OSM relation {rel['id']}  "
              f"{'反向' if rev > fwd else '正向'}")

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            if {"id": lid, "start": a, "end": b} not in lines:
                lines.append({"id": lid, "start": a, "end": b})
        stations.append({"name": nm, "lon": lo, "lat": la, "city": "西安",
                         "otherNames": [], "lines": lines, "link": [],
                         "platform_coords": {lid: [lo, la] for lid in {e[0] for e in station_lines[nm]}}})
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
    price["systems"] = [{"id": "metro", "name": "地铁", "mode": "ladder",
                         "combine": True, "note": "西安地铁线网统一按里程分段计费"}]

    open_times = []
    headway_rules = []
    for lid in line_data:
        open_times.append({"line_id": lid, "start_time": "06:00", "end_time": "23:00"})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 480,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "23:00", "seconds": 420,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    data = {
        "key_city": "西安", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-20", "other_cities": [],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [{
            "Id": "XADT", "Name": "西安市轨道交通集团有限公司", "ShortName": "西安地铁",
            "EnName": "Xi'an Metro", "Country": "中国", "City": "西安",
            "Founded": 2006, "Website": "https://www.xametro.gov.cn",
            "Hotline": None,
            "Description": "负责西安地铁线网的运营。",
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
    text = json.dumps(data, ensure_ascii=False, indent=1) + "\n"
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print(f"写出 {OUT}: {len(line_data)} 线 / {len(stations)} 站 / "
          f"{len(transfers)} 换乘 / {len(text.encode('utf-8')) / 1024:.0f} KB")


if __name__ == "__main__":
    build()
