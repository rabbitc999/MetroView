# -*- coding: utf-8 -*-
"""修正同名异地换乘站：用 OSM relation 的真实 stop 坐标统一吸附错位的站，
对真正的同名异地站（同一站名、OSM 真实坐标相距很远）按城市加后缀拆分。

参考深圳地铁的「市民中心 / 市民中心 (东莞)」消歧做法。

判据（避免误伤真实的老换乘站）：
  * 吸附错位：同一站名在各线的 OSM 真实坐标彼此一致（<1km），但 App station
    主坐标明显偏离 → 把 App 主坐标改到 OSM 真实值（不改站名、不拆站）。
  * 同名异地：同一站名在 OSM 里存在两个相距 >2km 的真实坐标簇 → 按线路所属
    网络拆成多个站，给非主城的站名加「 (城市)」后缀。

只改 stations[].lon/lat、direction[].station[].name 与 station 的 lines/platform；
线路几何和 background 不动，改完需重跑 osm_tracks.py --apply 刷新 platform_coords。

用法：
    python tools/fix_transfer_stations.py --city 杭州 [--apply]
    python tools/fix_transfer_stations.py --all [--apply]
"""
from __future__ import annotations

import argparse
import collections
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
sys.path.insert(0, HERE)
import osm_tracks as ot  # noqa: E402

CITY_OSM = {
    "杭州": "G:/杭州地铁.json",
    "武汉": "G:/武汉地铁.json",
}
# 同名异地站：主城站名 -> 需要加后缀的线路集合（线路所属其他城市线网）
# 杭州奥体中心：SX1 属绍兴线网，与杭州 6/7 号线异地同名
CROSS_CITY_LINES = {
    "杭州": {"SX1": "绍兴"},
    "武汉": {},
}
# 吸附错位修正阈值（米）：App 主坐标与 OSM 真实均值偏差超过它才改
FIX_M = 500.0
# 同名异地判定阈值（米）：OSM 真实坐标簇间距超过它才拆分
SPLIT_M = 2000.0


def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    return ot.hav_m(a[0], a[1], b[0], b[1])


def build_line_real_stops(city, app):
    """给每条 App 线找 OSM relation，返回 {lid: {站名: 真实(lon,lat)}}。"""
    osm = CITY_OSM[city]
    ways, wby, st, rels = ot.load_osm(osm)
    grid = ot.build_station_grid(st)
    appgrid = ot.build_station_grid(
        {s["name"]: [(s["lon"], s["lat"])] for s in app["stations"]})
    prefixes = ot.NET[city]
    city_rels = [r for r in rels
                 if any((r.get("tags", {}).get("network") or "").startswith(p)
                        for p in prefixes)]
    stops_cache = {}
    line_real = {}
    for lid, ln in app["lines"].items():
        dirs = [{"id": d.get("id"), "future": bool(d.get("is_future")),
                 "loop": bool(d.get("is_loop")),
                 "names": [s["name"] for s in d.get("station") or []]}
                for d in ln.get("direction") or []]
        scored = ot.match_relations(ln, dirs, city_rels, stops_cache, grid,
                                    app_grid=appgrid)
        real = {}
        for sc in scored:
            r = sc[3]
            if r["id"] not in stops_cache:
                stops_cache[r["id"]] = ot.relation_stops(r, grid, appgrid)
            for nm, lo, la in stops_cache[r["id"]]:
                if nm and nm not in real:
                    real[nm] = (lo, la)
        line_real[lid] = real
    return line_real


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--city", help="城市名；--all 时省略")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()

    cities = list(CITY_OSM) if args.all else ([args.city] if args.city else [])
    if not cities:
        ap.error("需给出 --city 或 --all")

    for city in cities:
        jp = os.path.join(MAP_DIR, city + "地铁.json")
        app = json.load(open(jp, encoding="utf-8"))
        line_real = build_line_real_stops(city, app)
        cross = CROSS_CITY_LINES.get(city, {})

        # 每个站名下，各线拿到的 OSM 真实坐标
        by_name = collections.defaultdict(dict)   # name -> {lid: (lon,lat)}
        for lid, ln in app["lines"].items():
            for d in ln.get("direction") or []:
                for s in d.get("station") or []:
                    nm = s["name"]
                    if nm in line_real[lid]:
                        by_name[nm][lid] = line_real[lid][nm]

        print("=== %s：%d 站有名实坐标 ===" % (city, len(by_name)))

        # 1) 吸附错位修正：站名下各线真实坐标一致，但 App 主坐标偏离
        fixed = []
        for s in app["stations"]:
            nm = s["name"]
            reals = list(by_name.get(nm, {}).values())
            if len(reals) < 2:
                continue
            # 真实坐标簇必须彼此一致（取中位数点附近的均值）
            cx = sorted(p[0] for p in reals)[len(reals) // 2]
            cy = sorted(p[1] for p in reals)[len(reals) // 2]
            near = [p for p in reals if hav(p, (cx, cy)) < 1000]
            if len(near) < 2:
                continue  # 真同名异地，另作拆分
            mx = sum(p[0] for p in near) / len(near)
            my = sum(p[1] for p in near) / len(near)
            old = (s["lon"], s["lat"])
            d = hav(old, (mx, my))
            if d > FIX_M:
                fixed.append((nm, round(d), old, (round(mx, 6), round(my, 6))))
                s["lon"], s["lat"] = round(mx, 6), round(my, 6)
        for nm, d, old, new in sorted(fixed, key=lambda x: -x[1]):
            print("  修正 %-14s 偏 %5dm  %s -> %s" % (nm, d, old, new))
        print("  吸附错位修正：%d 站" % len(fixed))

        # 2) 同名异地拆分：站名下 OSM 真实坐标分成 >2km 的簇
        #    只对在 CROSS_CITY_LINES 里声明过的线路加后缀，避免误伤
        renamed = 0
        for s in app["stations"]:
            nm = s["name"]
            reals = by_name.get(nm, {})
            if len(reals) < 2:
                continue
            pts = list(reals.values())
            # 找最大间距
            maxd = max(hav(a, b) for i, a in enumerate(pts) for b in pts[i + 1:])
            if maxd <= SPLIT_M:
                continue
            # 主城簇 = 站点当前主坐标附近的簇
            anchor = (s["lon"], s["lat"])
            main_lids = {lid for lid, p in reals.items() if hav(p, anchor) < SPLIT_M}
            for lid, p in reals.items():
                if lid in main_lids or lid not in cross:
                    continue
                suffix = cross[lid]
                newname = "%s (%s)" % (nm, suffix)
                # 改该线所有方向的站名
                for d in app["lines"][lid].get("direction") or []:
                    for st in d.get("station") or []:
                        if st["name"] == nm:
                            st["name"] = newname
                print("  拆分 %-14s %s -> %s" % (nm, lid, newname))
                renamed += 1
        print("  同名异地拆分：%d 处" % renamed)

        if args.apply:
            # 重建 stations 的 lines/platform（站名改动后）
            station_lines = collections.defaultdict(list)
            for lid, ln in app["lines"].items():
                for d in ln.get("direction") or []:
                    for st in d.get("station") or []:
                        station_lines[st["name"]].append(
                            (lid, d.get("start"), d.get("end")))
            # 删掉因改名而空掉的旧站，补上新站
            want = set(station_lines)
            old_stations = {s["name"]: s for s in app["stations"]}
            new_stations = []
            for nm, entry in old_stations.items():
                if nm not in want:
                    continue
                new_stations.append(entry)
            for nm in want - set(old_stations):
                pts = [p for lid, _, _ in station_lines[nm]
                       if lid in line_real and nm in line_real[lid]
                       for p in [line_real[lid][nm]]]
                if not pts:
                    continue
                lo = sum(p[0] for p in pts) / len(pts)
                la = sum(p[1] for p in pts) / len(pts)
                new_stations.append({
                    "name": nm, "lon": round(lo, 6), "lat": round(la, 6),
                    "city": city, "otherNames": [], "lines": [], "link": [],
                    "platform_coords": {},
                })
            # 重建每个站的 lines / platform_coords
            for s in new_stations:
                nm = s["name"]
                seen = set()
                lines = []
                for lid, a, b in station_lines[nm]:
                    key = (lid, a, b)
                    if key not in seen:
                        seen.add(key)
                        lines.append({"id": lid, "start": a, "end": b})
                s["lines"] = lines
                pc = dict(s.get("platform_coords") or {})
                for lid, p in by_name.get(nm, {}).items():
                    pc[lid] = [round(p[0], 6), round(p[1], 6)]
                s["platform_coords"] = pc
            app["stations"] = sorted(new_stations, key=lambda s: s["name"])
            # 重建 transfers
            transfers = []
            for nm, entries in station_lines.items():
                ids = sorted({e[0] for e in entries})
                for i, a in enumerate(ids):
                    for b in ids[i + 1:]:
                        transfers.append({"station": nm, "from": a, "to": b,
                                          "type": "HALL", "time": 240})
            app["transfers"] = transfers
            with open(jp, "w", encoding="utf-8", newline="\n") as f:
                json.dump(app, f, ensure_ascii=False, indent=1)
            print("  已写回", jp)
        else:
            print("  (dry，未写盘；加 --apply 生效)")


if __name__ == "__main__":
    main()
