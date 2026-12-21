# -*- coding: utf-8 -*-
"""从高德 2026 郑州线网站序 + OSM（WGS-84）生成郑州地铁 JSON。

数据来源
--------
· **站序与站名**：高德 `https://gaode.com/ssr/subway/zhengzhou-4101` 的线路卡片。
  郑州 13 条线里 12 条卡片站数与官方一致；城郊线卡片漏了 2025 年新开的
  「3号航站楼」并把「新郑机场」写了两遍（18 站），改用高德公交页
  `busline/900000060882` 的 19 站权威站序覆盖。
· **站坐标**：OSM 的车站节点（`railway=station` + `station=subway`）。
  郑州的 route relation 里 stop 成员**全都没有 name 标签**，靠序号硬对齐很容易
  错位，所以反过来用「带名车站节点做坐标权威、relation stop 做线位锚点」。
· **轨道线位**：`tools/osm_tracks.py` 从 relation 的 way 成员生成 `lines[id].geometry`。
· **底图背景**：`tools/gpkg_background.py` 从河南天地图 GPKG 提取。

用法：
    python tools/build_zhengzhou_map.py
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
OUT = os.path.join(MAP_DIR, "郑州地铁.json")
CACHE = os.path.join(HERE, "zhengzhou_gaode_stations.json")
OSM_FILE = "G:/郑州地铁_geom_full.json"
AMAP_URL = "https://gaode.com/ssr/subway/zhengzhou-4101"
# 城郊线在总览页卡片上是 18 站（漏 3号航站楼、新郑机场重复），公交页是权威 19 站
AMAP_CJ_URL = "https://www.amap.com/ssr/search/busline/900000060882"

# key: 高德线路名；value: (App lineId, 显示名, ref, 颜色, 开通年, 编组, 最高速, 英文名, 是否环线)
LINE_META = {
    "1号线":  ("ZZ1",  "1号线",  "1",       "#E60012", 2013, ["6B"], 80,  "Line 1", False),
    "2号线":  ("ZZ2",  "2号线",  "2",       "#FFC20E", 2016, ["6B"], 80,  "Line 2", False),
    "3号线":  ("ZZ3",  "3号线",  "3",       "#F39939", 2020, ["6A"], 80,  "Line 3", False),
    "4号线":  ("ZZ4",  "4号线",  "4",       "#00A0E9", 2020, ["6B"], 80,  "Line 4", False),
    "5号线":  ("ZZ5",  "5号线",  "5",       "#006934", 2019, ["6A"], 80,  "Line 5", True),
    "6号线":  ("ZZ6",  "6号线",  "6",       "#920783", 2022, ["6A"], 80,  "Line 6", False),
    "7号线":  ("ZZ7",  "7号线",  "7",       "#D6A053", 2024, ["6A"], 100, "Line 7", False),
    "8号线":  ("ZZ8",  "8号线",  "8",       "#E5E289", 2024, ["6A"], 100, "Line 8", False),
    "10号线": ("ZZ10", "10号线", "10",      "#BE6254", 2023, ["6A"], 100, "Line 10", False),
    "12号线": ("ZZ12", "12号线", "12",      "#1A60A5", 2023, ["6B"], 100, "Line 12", False),
    # 14 号线在 OSM 里没有 ref 标签，只能按名字认
    "14号线": ("ZZ14", "14号线", None,      "#B289BC", 2019, ["6B"], 100, "Line 14", False),
    "城郊线": ("ZZ9",  "城郊线", "9",       "#A2AE73", 2017, ["6B"], 100, "Chengjiao Line", False),
    "郑许线": ("ZZX",  "郑许线", "Zhengxu", "#0B4355", 2023, ["4B"], 120, "Zhengxu Line", False),
}

# 郑州地铁线网统一按里程计价（2013 年票价政策，10/12 号线延续执行）：
# 起步 2 元含 6 km，6~13 加 1 元，13~21 加 1 元，21 km 以上每递增 9 km 加 1 元，
# 线网最高 12 元。
FARE_SEGMENTS = [
    (0, 6, 2), (6, 13, 3), (13, 21, 4),
    (21, 30, 5), (30, 39, 6), (39, 48, 7),
    (48, 57, 8), (57, 66, 9), (66, 75, 10),
    (75, 84, 11), (84, 93, 12), (93, 300, 12),
]

# 郑许线许昌段 11 站（郑州段 16 站，双庙李起属许昌）
XUCHANG_STATIONS = {"双庙李", "大周", "颍川路", "葛天源", "永和路",
                    "农大路", "体育中心", "电气谷", "芙蓉湖", "鹿鸣湖", "许昌东站"}

# OSM 里「郑州航空港站」被写成「郑州航空港站站」
NAME_ALIAS = {"郑州航空港站": "郑州航空港站站"}

# 没有带名车站节点的站：郑许线「长安路南」在 OSM 里既无名字节点也无 stop，
# 按相邻两站线性插值（翱翔路 → 新郑机场 的 1/2 处）。
STATION_OVERRIDES = {}


def clean(s: str) -> str:
    """显示名：去掉括号补充（「南四环(贾河)」「新郑机场(郑许线)」都是方向提示）。"""
    return re.sub(r"[（(].*?[）)]", "", s or "").strip()


def base(s: str) -> str:
    """匹配键：去括号 + 去「·」后缀（高德 2023 年给一批站加了医院后缀）。"""
    return clean(s).split("·")[0].strip()


def fetch_station_lists() -> dict:
    """抓取高德线路页的站序，失败时读取本地缓存。"""
    try:
        import requests
        text = requests.get(AMAP_URL, timeout=25,
                            headers={"User-Agent": "Mozilla/5.0"}).text
        cards = {}
        for part in text.split('<article class="subway_line-card__Wg56Q">')[1:]:
            m = re.search(r'<h3 class="subway_line-name__d_dOQ">(.*?)</h3>', part)
            if not m:
                continue
            label = m.group(1).strip()
            names = re.findall(r'<span class="subway_station__wh29v">(.*?)</span>', part)
            names = [clean(x) for x in names if clean(x) and clean(x) != "→"]
            ded = []
            for n in names:
                if not ded or ded[-1] != n:
                    ded.append(n)
            if ded:
                cards[label] = ded
        if len(cards) >= 12:
            # 城郊线用公交页的 19 站覆盖卡片
            try:
                page = requests.get(AMAP_CJ_URL, timeout=25,
                                    headers={"User-Agent": "Mozilla/5.0"}).text
                hit = re.findall(r'class="[^"]*(?:station|stop)[^"]*"[^>]*>([^<]{1,20})<', page)
                hit = [clean(x) for x in hit if clean(x)]
                if len(hit) >= 15:
                    cards["城郊线"] = hit
            except Exception as exc:                           # noqa: BLE001
                print("城郊线公交页抓取失败，用卡片站序：", exc, file=sys.stderr)
            with open(CACHE, "w", encoding="utf-8") as f:
                json.dump(cards, f, ensure_ascii=False, indent=1)
            return cards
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
    """返回 {站名: (lon,lat)} 车站坐标表、relation 列表、relation stop 坐标表。"""
    with open(OSM_FILE, encoding="utf-8") as f:
        d = json.load(f)
    pts = collections.defaultdict(list)
    for e in d["elements"]:
        if e.get("type") != "node" or e.get("lat") is None:
            continue
        t = e.get("tags") or {}
        if not (t.get("public_transport") == "station"
                or t.get("railway") in ("station", "halt", "platform")):
            continue
        nm = t.get("name") or t.get("name:zh")
        if nm:
            pts[nm].append((e["lon"], e["lat"]))
    coord = {}
    for nm, arr in pts.items():
        # 同一站常有 stop_position + station 两类节点，优先 railway=station 已在
        # 采集时混在一起，这里取经纬度中位数即可（差异 < 60 m）。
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


def pick_relation(ref, count, name_hint, rels):
    """按参考值、站数和坐标重合度挑选最合适的 OSM relation。"""
    cands = []
    for r in rels:
        t = r.get("tags") or {}
        if ref is not None:
            if str(t.get("ref") or "") != str(ref):
                continue
        elif name_hint not in (t.get("name") or ""):
            continue
        stops = rel_stops(r)
        if not stops:
            continue
        score = (abs(len(stops) - count), 0 if t.get("network") else 1, -len(stops))
        cands.append((score, r, stops))
    if not cands:
        raise SystemExit("OSM 找不到线路 relation: ref=%s name~%s" % (ref, name_hint))
    cands.sort(key=lambda x: x[0])
    return cands[0][1], cands[0][2]


def build_sequence(names, coord, stops, use_override=True):
    """高德站序 + 车站节点坐标；缺坐标的站按相邻站线性插值。"""
    entries = []
    for nm in names:
        key = base(nm)
        c = STATION_OVERRIDES.get(key)
        if c is None and use_override:
            c = coord.get(NAME_ALIAS.get(key, key))
            if c is None:
                c = coord.get(key)
        entries.append([nm, c])

    known = [i for i, e in enumerate(entries) if e[1] is not None]
    if not known:
        raise SystemExit("线路没有任何可用坐标：" + ",".join(names[:3]))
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


def make_direction(lid, idx, seq, city, loop=False):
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
        st.append({"name": nm, "next": nxt, "dwell_time": None,
                   "city": city(nm)})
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
    # 郑州与许昌站混在同一线网，需按站名清单给每站标注所属城市。
    lists = fetch_station_lists()
    coord, rels = load_osm()
    with open(os.path.join(MAP_DIR, "上海地铁.json"), encoding="utf-8") as f:
        template = json.load(f)

    def city_of(nm):
        """按站名清单判断站点所属城市。"""
        return "许昌" if nm in XUCHANG_STATIONS else "郑州"

    station_coords = collections.defaultdict(list)
    line_data = {}
    station_lines = collections.defaultdict(list)

    for key, meta in LINE_META.items():
        if key not in lists:
            print("高德缺线路：" + key, file=sys.stderr)
            continue
        lid, lname, ref, color, year, formation, speed, en, loop = meta
        names = [clean(n) for n in lists[key]]
        rel, stops = pick_relation(ref, len(names), key, rels)
        seq = build_sequence(names, coord, stops)
        hit = sum(1 for n in names if base(n) in coord
                  or NAME_ALIAS.get(base(n)) in coord)
        fwd = make_direction(lid, len(line_data.get(lid, {}).get("direction", [])),
                             seq, city_of, loop)
        rev_seq = list(reversed(seq))
        rev = make_direction(lid, len(line_data.get(lid, {}).get("direction", [])) + 1,
                             rev_seq, city_of, loop)

        if lid not in line_data:
            line_data[lid] = {
                "name": lname, "english_name": en, "city": "郑州", "color": color,
                "open_year": year, "maxspeed": speed, "formation": formation,
                "power_kw": None, "brake": None, "special": None, "disabled": False,
                "pending": False, "image": None, "link": None, "resource_links": [],
                "direction": [], "fare_system": "metro",
            }
        line_data[lid]["direction"].extend([fwd, rev])

        for d in (fwd, rev):
            for s in d["station"]:
                nm = s["name"]
                if nm not in station_lines:
                    station_lines[nm] = []
                station_lines[nm].append((lid, d["start"], d["end"]))
                xy = next((p for n, p in seq if n == nm), None)
                if xy:
                    station_coords[nm].append(xy)

        print("{:6s} {:3d} 站  rel {:<9} 坐标命中 {}/{}".format(
            key, len(seq), rel["id"], hit, len(names)))

    stations = []
    for nm, pts in station_coords.items():
        lo = round(sum(p[0] for p in pts) / len(pts), 6)
        la = round(sum(p[1] for p in pts) / len(pts), 6)
        lines = []
        for lid, a, b in station_lines[nm]:
            item = {"id": lid, "start": a, "end": b}
            if item not in lines:
                lines.append(item)
        stations.append({"name": nm, "lon": lo, "lat": la, "city": city_of(nm),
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
                         "combine": True,
                         "note": "郑州地铁线网统一按里程分段计价，起步 2 元含 6 公里，"
                                 "21 公里以上每递增 9 公里加 1 元，线网最高 12 元"}]

    open_times = []
    headway_rules = []
    for lid in line_data:
        if lid == "ZZ6":
            start, end = "06:00", "00:03"
        elif lid == "ZZ9":
            start, end = "06:00", "22:30"
        elif lid == "ZZX":
            start, end = "06:00", "22:00"
        else:
            start, end = "06:00", "23:00"
        open_times.append({"line_id": lid, "start_time": start, "end_time": end})
        headway_rules.append({"id": lid, "periods": [
            {"from": "07:00", "to": "09:00", "seconds": 325,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "09:00", "to": "17:00", "seconds": 480,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "17:00", "to": "19:00", "seconds": 325,
             "days": ["mon", "tue", "wed", "thu", "fri"]},
            {"from": "06:00", "to": "23:00", "seconds": 445,
             "days": ["sat", "sun"]},
        ]})

    all_ids = list(line_data)
    zz_ids = [x for x in all_ids if x != "ZZX"]
    data = {
        "key_city": "郑州", "author": "小兔糖糖_OvO", "version": "V1.0",
        "create_date": "", "update_date": "2026-12-05", "other_cities": ["许昌"],
        "operation_params": dict(template["operation_params"]),
        "price": price,
        "transfer_types": json.loads(json.dumps(template["transfer_types"], ensure_ascii=False)),
        "operator_companies": [
            {
                "Id": "ZZM", "Name": "郑州地铁集团有限公司", "ShortName": "郑州地铁",
                "EnName": "Zhengzhou Metro Group Co., Ltd.", "Country": "中国",
                "City": "郑州", "Founded": 2000, "Website": "https://www.zzmetro.cn",
                "Hotline": "0371-55166166",
                "Description": "负责郑州地铁 1、2、3、4、5、6、7、8、10、12、14 号线"
                               "及城郊线的运营。",
                "LogoBase64": None, "Lines": zz_ids,
            },
            {
                "Id": "ZZXG", "Name": "河南郑许轨道交通有限公司", "ShortName": "郑许轨道",
                "EnName": "Henan Zhengxu Rail Transit Co., Ltd.", "Country": "中国",
                "City": "郑州", "Founded": 2020, "Website": None,
                "Hotline": "0371-55166166",
                "Description": "负责郑许市域铁路（郑许线）的运营，与郑州地铁线网同网计价。",
                "LogoBase64": None, "Lines": ["ZZX"],
            },
        ],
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
