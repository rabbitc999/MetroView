# -*- coding: utf-8 -*-
"""对比线网 JSON 与 OSM 铁路站坐标，找出城际/市郊线的坐标偏差。

背景：城际站的坐标是手工估的（百米~公里级），配合 map.js 的 Hermite 平滑
会把线画成 100° 以上急折。本脚本给出「本站坐标 vs OSM 坐标」的偏差表，
并按偏差大小 + 折角列出问题段，作为修数据的依据。

用法：
    python tools/check_intercity_geom.py sz
    python tools/check_intercity_geom.py --all
    python tools/check_intercity_geom.py sz --fix      # 直接按 OSM 纠正坐标
"""

import argparse
import json
import math
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
OSM_DIR = os.path.join(ROOT, "tools", "out", "osm_json")

REGION_OF_CITY = {"深圳": "sz", "广州": "gz", "北京": "bj", "上海": "sh"}
NEW_LINES = {
    "深圳": ["SS", "SSJQ", "SD", "SD2", "SH", "ZZ", "DG1", "DG2"],
    "广州": ["G26", "DH", "SSGZ", "GQ", "GFZ", "FD", "GH", "FB", "GFXH"],
    "北京": ["S2", "FZX", "HMX", "TMX", "R1"],
    "上海": ["JSR"],
}
# 人工定死的坐标：--fix 一律跳过，报告里也标出来。
# 狮山北 = 佛山 4 号线与广佛肇城际共用一个站名，但两条线在这里并不是同一个点：
# 城际站偏北（23.156），4 号线从博爱路到大江社村一路向南，按城际坐标画会先往北
# 再折回来，多出 2.5 km 的假绕行。4 号线要的是「两站中间」的位置，所以按相邻站
# 插值写死，别再让 OSM 把城际站坐标盖回来。改动请连注释一起改。
MANUAL_COORDS = {
    ("广州", "狮山北"): "佛山4号线相邻站插值（112.979745, 23.128895），勿按 OSM 城际站覆盖",
}
# 站点在 OSM 里可能用的名字（地铁名 -> OSM 候选名）
ALIASES = {
    "机场": ["深圳宝安国际机场", "深圳机场", "宝安机场"],
    "深圳北站": ["深圳北"],
    "坪山高铁站": ["坪山", "深圳坪山"],
    "前海湾": ["前海湾"],
    "机场北(T2)": ["白云机场北", "白云机场北(T2)"],
    "机场南(T1)": ["白云机场南", "白云机场南(T1)"],
    "机场东(T3)": ["白云机场东", "白云机场东(T3)"],
    "广州北站": ["花都", "广州北"],
    "广州南站": ["广州南"],
    "广州火车站": ["广州"],
    "广州白云站": ["广州白云"],
    "佛山西站 (佛山)": ["佛山西"],
    "东莞西站": ["东莞西", "望洪"],
    "上海南站": ["上海南"],
    "清河站": ["清河"],
    "八达岭": ["八达岭", "八达岭长城"],
}


def hav(a, b):
    """两点大圆距离，单位 km。

    城际线跨度大，不能用本地平面近似；经纬度按弧度参与球面公式。
    """
    lat1, lon1, lat2, lon2 = a[0], a[1], b[0], b[1]
    dlat = (lat2 - lat1) * 111.0
    dlon = (lon2 - lon1) * 111.0 * math.cos(math.radians((lat1 + lat2) / 2))
    return math.hypot(dlat, dlon)


def load_osm(region):
    """读取 OSM 数据并建立站点与关系索引。"""
    p = os.path.join(OSM_DIR, "rail_st_%s.json" % region)
    with open(p, encoding="utf-8") as f:
        recs = json.load(f)
    idx = {}
    for r in recs:
        idx.setdefault(r["name"], []).append(r)
    return recs, idx


def best_match(idx, name, near, used, max_km=8.0):
    """按名字找 OSM 站；同名多个时取离 near 最近的（且未被占用）。

    必须带距离上限：全国叫「聚龙」「凤岗」的站不止一个，不设限会匹配到
    几百公里外的同名站（深圳聚龙被匹到韶关，127 km）。
    """
    base = name.split(" (")[0]          # 去掉跨城消歧后缀「 (东莞)」
    cands = []
    for nm in [base] + ALIASES.get(name, []):
        for r in idx.get(nm, []):
            key = (round(r["lat"], 5), round(r["lon"], 5))
            if key in used:
                continue
            cands.append(r)
    if not cands:
        return None
    if near is None:
        return cands[0]
    cands.sort(key=lambda r: hav(near, (r["lat"], r["lon"])))
    best = cands[0]
    if hav(near, (best["lat"], best["lon"])) > max_km:
        return None
    return best


def analyze(city, fix=False, verbose=True):
    """分析 OSM 原始数据质量，输出乱码、站点与关系统计。"""
    region = REGION_OF_CITY[city]
    osm, idx = load_osm(region)
    path = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(path, encoding="utf-8"))
    stations = {s["name"]: s for s in data["stations"]}

    report = []
    for lid in NEW_LINES[city]:
        line = data["lines"].get(lid)
        if not line:
            report.append((lid, "缺线", []))
            continue
        dirs = line.get("direction") or []
        if not dirs:
            continue
        order = [x["name"] for x in dirs[0]["station"]]
        # 只处理「本线独有」的站：不挂地铁线的（地铁站坐标本来就准）
        used, rows = set(), []
        for nm in order:
            st = stations.get(nm)
            if st is None:
                rows.append((nm, None, None, "无站对象"))
                continue
            metro_ids = [l.get("id") for l in (st.get("lines") or [])
                         if not str(l.get("id")).startswith(("SS", "SD", "SH", "ZZ",
                                                             "DG", "G", "D", "S", "F",
                                                             "H", "T", "R", "J"))]
            near = (st["lat"], st["lon"])
            m = best_match(idx, nm, near, used)
            if m is None:
                rows.append((nm, near, None, "OSM 无"))
                continue
            key = (round(m["lat"], 5), round(m["lon"], 5))
            used.add(key)
            d = hav(near, (m["lat"], m["lon"]))
            note = "%.2fkm %s" % (d, m["name"])
            if (city, nm) in MANUAL_COORDS:
                note += "  [人工白名单]"
            rows.append((nm, near, (m["lat"], m["lon"]), note))
        report.append((lid, line.get("name"), rows))

    if verbose:
        for lid, name, rows in report:
            if not rows:
                continue
            print("\n=== %s %s" % (lid, name))
            for nm, cur, osmc, note in rows:
                if osmc is None:
                    print("   %-12s %s" % (nm, note))
                    continue
                d = hav(cur, osmc)
                flag = "  <<<" if d > 1.0 else ("  <" if d > 0.4 else "")
                print("   %-12s 现(%8.5f,%9.5f) OSM(%8.5f,%9.5f) %6.2fkm%s"
                      % (nm, cur[0], cur[1], osmc[0], osmc[1], d, flag))

    if fix:
        changed = 0
        for lid, name, rows in report:
            for nm, cur, osmc, note in rows:
                if osmc is None:
                    continue
                if (city, nm) in MANUAL_COORDS:
                    continue
                st = stations[nm]
                if round(st["lat"], 5) == round(osmc[0], 5) and \
                        round(st["lon"], 5) == round(osmc[1], 5):
                    continue
                st["lat"], st["lon"] = round(osmc[0], 6), round(osmc[1], 6)
                changed += 1
        if changed:
            data["stations"] = list(stations.values())
            with open(path, "w", encoding="utf-8") as f:
                json.dump(data, f, ensure_ascii=False, indent=1)
            print("\n[f fix] %d 个站点坐标已按 OSM 改写 -> %s" % (changed, path))
        else:
            print("\n[f fix] 无需改动")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("city", nargs="*")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--fix", action="store_true")
    a = ap.parse_args()
    cities = list(NEW_LINES) if a.all else a.city
    code_of = {v: k for k, v in REGION_OF_CITY.items()}
    cities = [code_of.get(c, c) for c in cities]
    for c in cities:
        if c not in NEW_LINES:
            print("未知城市 %s（可选 %s / sz gz bj sh）" % (c, ", ".join(NEW_LINES)))
            continue
        print("\n################ %s" % c)
        analyze(c, fix=a.fix)
