# -*- coding: utf-8 -*-
"""从高德 2026 南京线网站序 + 用户给的 OSM（WGS-84）生成南京地铁 JSON。

站名以高德线网页为准（15 条线、逐站顺序），站点坐标与区间距离取自 OSM
relation 的 stop 成员（实测坐标，WGS-84）；线路几何随后由 tools/osm_tracks.py
补进 lines[id].geometry，底图背景由 tools/gpkg_background.py 补进 background。

用法：
    python tools/build_nanjing_map.py            # 生成到 assets/map/南京地铁.json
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
OUT = os.path.join(MAP_DIR, "南京地铁.json")
CACHE = os.path.join(HERE, "nanjing_gaode_stations.json")
OSM_FILE = "G:/上海地铁~江苏地铁.json"

AMAP_URL = "https://gaode.com/ssr/subway/nanjing-3201"

# key: 高德线路名去括号后的 id；value: (App lineId, 颜色, 开通年, 编组, 最高速, 英文名)
LINE_META = {
    "1号线": ("NJ1", "#009ace", 2005, ["6A"], 80, "Line 1"),
    "2号线": ("NJ2", "#a6093d", 2010, ["6A"], 80, "Line 2"),
    "3号线": ("NJ3", "#009a44", 2015, ["6A"], 80, "Line 3"),
    "4号线": ("NJ4", "#7d55c7", 2017, ["6B"], 100, "Line 4"),
    "5号线": ("NJ5", "#f2da51", 2024, ["6A"], 80, "Line 5"),
    "6号线": ("NJ6", "#4bbbb4", 2026, ["6B"], 80, "Line 6"),
    "7号线": ("NJ7", "#4a7729", 2022, ["6B"], 80, "Line 7"),
    "10号线": ("NJ10", "#b9975b", 2005, ["6A"], 80, "Line 10"),
    "S1号线": ("NJS1", "#4bbbb4", 2014, ["6B"], 100, "Line S1 (Airport)"),
    "S2号线": ("NJS2", "#93282c", 2026, ["4B"], 120, "Line S2 (Ning-Ma)"),
    "S3号线": ("NJS3", "#ba84ac", 2017, ["6B"], 100, "Line S3 (Ning-He)"),
    "S6号线": ("NJS6", "#c98bdb", 2021, ["4B"], 120, "Line S6 (Ning-Ju)"),
    "S7号线": ("NJS7", "#b46b7a", 2018, ["4B"], 100, "Line S7 (Ning-Li)"),
    "S8号线": ("NJS8", "#ff8000", 2014, ["4B"], 100, "Line S8 (Ning-Tian)"),
    "S9号线": ("NJS9", "#ffc600", 2017, ["3B"], 100, "Line S9 (Ning-Gao)"),
}

# 南京地铁票价：2 元 4 km，之后每加 1 元的晋级里程 5/5/7/7/9/11/13/15 km。
FARE_SEGMENTS = [
    (0, 4, 2), (4, 9, 3), (9, 14, 4), (14, 21, 5), (21, 28, 6),
    (28, 37, 7), (37, 48, 8), (48, 61, 9), (61, 76, 10), (76, 91, 11),
    (91, 106, 12), (106, 121, 13), (121, 136, 14), (136, 151, 15),
]


def fetch_station_lists() -> dict:
    """抓高德线网页，解析每条线的逐站站序；失败时回退到本地缓存。"""
    try:
        text = requests.get(AMAP_URL, timeout=25).text
        result = {}
        for part in text.split('<article class="subway_line-card__Wg56Q">')[1:]:
            m = re.search(r'<h3 class="subway_line-name__d_dOQ">(.*?)</h3>', part)
            if not m:
                continue
            label = m.group(1)
            names = re.findall(r'<span class="subway_station__wh29v">(.*?)</span>', part)
            if names:
                result[label] = names
        if len(result) >= 15:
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
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h))) / 1000.0


def load_osm():
    """读取 OSM 数据并建立站点与关系索引。"""
    with open(OSM_FILE, encoding="utf-8") as f:
        d = json.load(f)
    nodes = collections.defaultdict(list)      # 站名 -> [(lon,lat)]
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
            and (e.get("tags", {}).get("name") or "").startswith("南京地铁")]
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
    return best if bd <= 400 else None


def pick_relation(ref, count, rels, grid):
    """按参考值、站数和坐标重合度挑选最合适的 OSM relation。"""
    cands = []
    for r in rels:
        tags = r.get("tags", {})
        if tags.get("ref") != ref or "S1-S7" in (tags.get("name") or ""):
            continue
        stops = [m for m in r.get("members", []) if m.get("role") == "stop" and m.get("lat") is not None]
        cands.append((abs(len(stops) - count), 0 if tags.get("network") == "南京地铁" else 1, r, stops))
    if not cands:
        raise SystemExit("OSM 找不到线路 relation: " + ref)
    cands.sort(key=lambda x: (x[0], x[1]))
    _, _, rel, stops = cands[0]
    return rel, stops


def build():
    """读取站点清单与 OSM 数据，构建并写出城市地图 JSON。"""
    # 高德站序 + OSM relation 几何；同编号线路要按站名集合挑对 relation。
    lists = fetch_station_lists()
    grid, rels = load_osm()
    with open(os.path.join(HERE, "..", "app", "src", "main", "assets", "map", "上海地铁.json"),
              encoding="utf-8") as f:
        template = json.load(f)

    station_coords = collections.defaultdict(list)
    line_data = {}
    station_lines = collections.defaultdict(list)

    for label, names in lists.items():
        base = label.split("(")[0]
        if base not in LINE_META:
            continue
        lid, color, year, formation, speed, en = LINE_META[base]
        ref = base.split("号线")[0]
        rel, stops = pick_relation(ref, len(names), rels, grid)
        snapped = [snap_name(m, grid) for m in stops]
        fwd = sum(1 for a, b in zip(snapped, names) if a == b)
        rev = sum(1 for a, b in zip(snapped, names[::-1]) if a == b)
        if rev > fwd:
            # OSM relation 的 stop 顺序对应高德站序的反向：只把站名反过来，
            # 坐标必须保持 OSM 原序（一起反会把整条线的首尾坐标对调）。
            names = names[::-1]
        assert len(names) == len(stops), (label, len(names), len(stops))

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
                st.append({"name": nm, "next": nxt, "dwell_time": None, "city": "南京"})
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
            "name": base, "english_name": en, "city": "南京", "color": color,
            "open_year": year, "maxspeed": speed, "formation": formation,
            "power_kw": None, "brake": None, "special": None, "disabled": False,
            "pending": False, "image": None, "link": None, "resource_links": [],
            "direction": [direction(0, names, coords),
                          direction(1, names[::-1], coords[::-1])],
            "fare_system": "metro",
        }
        print(f"{base:12} {len(names):3} 站  OSM relation {rel['id']}  "
              f"{'反向' if rev > fwd else '正向'}")

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            if {"id": lid, "start": a, "end": b} not in lines:
                lines.append({"id": lid, "start": a, "end": b})
        stations.append({"name": nm, "lon": lo, "lat": la, "city": "南京",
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
    price["systems"] = [{"id": "metro", "name": "地铁", "mode": "ladder",
                         "combine": True, "note": "南京地铁线网统一按里程分段计费"}]

    open_times = []
    headway_rules = []
    for lid in line_data:
        end = "22:00" if lid in ("NJS2", "NJS7", "NJS8", "NJS9") else "23:00"
        open_times.append({"line_id": lid, "start_time": "06:00", "end_time": end})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 180,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 300,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 180,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "22:00", "seconds": 360,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    data = {
        "key_city": "南京", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-05", "other_cities": [],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [{
            "Id": "NJM1", "Name": "南京地铁集团有限公司", "ShortName": "南京地铁",
            "EnName": "Nanjing Metro Group", "Country": "中国", "City": "南京",
            "Founded": 2012, "Website": "https://www.njmetro.com.cn",
            "Hotline": "025-51899999",
            "Description": "负责南京地铁 1、2、3、4、5、6、7、10 号线及 S1、S2、S3、S6、S7、S8、S9 号线的运营。",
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
