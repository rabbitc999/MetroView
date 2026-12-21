# -*- coding: utf-8 -*-
"""全量普查：App 站点坐标的坐标系体检（逐线）。

对每个站点做三分类：
  ✓ WGS-84    —— App 坐标与 OSM(WGS) 直接吻合（≤30m）
  ⚠ GCJ-02   —— App 坐标 ≈ GCJ-02(OSM(WGS))，即「高德坐标没转回来」
  ✗ 其他偏差 —— 既不是 WGS 也不是 GCJ，且偏差 >30m（多半是 OSM 侧缺站/异地同名）

用法：python tools/audit_coord_system.py [--out xxx.json]
"""
from __future__ import annotations

import json
import math
import os
import re
import sys
import unicodedata
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
APP_DIR = os.path.join(HERE, "..", "app", "src", "main", "assets", "map")
from verify_station_coords import wgs2gcj  # noqa: E402

OSM_FILE = {
    "上海": "G:/上海地铁~江苏地铁.json", "北京": "G:/北京地铁.json",
    "广州": "G:/广州地铁.json", "深圳": "G:/深圳地铁.json", "合肥": "G:/合肥地铁.json",
}
INVIS = re.compile(r"[-‏‪-‮⁠-⁤﻿]")
TOL = 30.0        # 米，判「吻合」的容差


def clean(s):
    """规范化站名：去掉括号补充说明与首尾空白。"""
    return INVIS.sub("", unicodedata.normalize("NFKC", s or "")).strip()


def key_of(s):
    """生成站名匹配键：去括号补充与尾部「站」。"""
    s = re.sub(r"[（(].*?[)）]", "", clean(s))
    return re.sub(r"站$", "", s).strip()


def hav(lon1, lat1, lon2, lat2):
    """两点球面大圆距离，单位 km。"""
    return math.hypot((lon2 - lon1) * 111.0 * math.cos(math.radians((lat1 + lat2) / 2)),
                      (lat2 - lat1) * 111.0) * 1000


# OSM 站名常带括号说明，先建规范化索引再做坐标比对，避免误报偏移。
def load_osm(path):
    """读取 OSM 数据并建立站点与关系索引。"""
    d = json.load(open(path, encoding="utf-8"))
    out = defaultdict(list)
    for e in d.get("elements", []):
        if e.get("type") != "node" or e.get("lat") is None:
            continue
        t = e.get("tags") or {}
        if t.get("public_transport") != "station" and t.get("railway") not in ("station", "halt"):
            continue
        raw = t.get("name") or t.get("name:zh") or ""
        if not raw:
            continue
        out[key_of(raw)].append((e["lon"], e["lat"], raw, t))
    return out


def classify(app_lon, app_lat, cands):
    """对单个 App 站点做坐标审计，返回（类别, 偏差米, OSM原名, 备注）。

    先按规范化站名找候选，再按球面距离判断是"吻合"还是"偏移"，
    类别用于区分坐标错误、站名别名与 OSM 缺失等不同问题。
    """
    if not cands:
        return ("无对照", None, None, "OSM 无同名站")
    scored = []
    for lon, lat, raw, t in cands:
        d = hav(app_lon, app_lat, lon, lat)
        bonus = -1.0 if (t.get("station") == "subway" or t.get("subway") == "yes") else 0.0
        if t.get("public_transport") == "no":
            bonus += 500
        scored.append((d + bonus, d, lon, lat, raw))
    scored.sort()
    _, d_wgs, olon, olat, raw = scored[0]
    glon, glat = wgs2gcj(olon, olat)
    d_gcj = hav(app_lon, app_lat, glon, glat)
    if d_wgs <= TOL:
        return ("WGS-84", d_wgs, raw, "")
    if d_gcj <= TOL:
        return ("GCJ-02", d_gcj, raw, "存的是高德坐标，未转 WGS-84")
    return ("其他偏差", d_wgs, raw, "")


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    city_lines = []
    city_tot = defaultdict(lambda: defaultdict(int))
    for city, osm_file in OSM_FILE.items():
        if not os.path.exists(osm_file):
            continue
        app = json.load(open(os.path.join(APP_DIR, "%s地铁.json" % city), encoding="utf-8"))
        osm = load_osm(osm_file)
        stations = {s["name"]: (s["lon"], s["lat"]) for s in app["stations"]}

        for lid, ln in app["lines"].items():
            dirs = ln.get("direction") or []
            if not dirs:
                continue
            d = max(dirs, key=lambda x: len(x.get("station") or []))
            names = [s["name"] for s in d.get("station") or []]
            cnt = defaultdict(int)
            devs = []
            gcj_list, other_list = [], []
            for nm in names:
                if nm not in stations:
                    continue
                alon, alat = stations[nm]
                cat, dv, raw, note = classify(alon, alat, osm.get(key_of(nm)))
                cnt[cat] += 1
                city_tot[city][cat] += 1
                if cat in ("GCJ-02", "其他偏差") and dv is not None:
                    (gcj_list if cat == "GCJ-02" else other_list).append(
                        {"station": nm, "osm": raw, "m": round(dv, 1)})
                if cat in ("WGS-84", "GCJ-02") and dv is not None:
                    devs.append(dv)
            total = sum(cnt.values())
            if not total:
                continue
            devs.sort()
            city_lines.append({
                "city": city, "line_id": lid, "line": ln.get("name") or lid,
                "total": total, "wgs": cnt["WGS-84"], "gcj": cnt["GCJ-02"],
                "other": cnt["其他偏差"], "nocmp": cnt["无对照"],
                "med_m": round(devs[len(devs) // 2], 1) if devs else None,
                "max_m": round(max(devs), 1) if devs else None,
                "gcj_stations": gcj_list[:20],
                "other_stations": other_list[:8],
            })

    with open(os.path.join(HERE, "out", "coord_system_audit.json"), "w", encoding="utf-8") as fp:
        json.dump({"lines": city_lines, "city": {k: dict(v) for k, v in city_tot.items()}},
                  fp, ensure_ascii=False, indent=1)

    print("%-6s %-16s %5s %7s %7s %8s %8s" % ("城市", "线路", "站数", "WGS", "GCJ-02", "其他", "无对照"))
    print("-" * 70)
    for r in city_lines:
        flag = "  <<<" if r["gcj"] else ""
        print("%-6s %-16s %5d %7d %7d %8d %8d%s" % (
            r["city"], r["line"][:16], r["total"], r["wgs"], r["gcj"],
            r["other"], r["nocmp"], flag))
    print("-" * 70)
    print("按城市汇总：")
    for c, cnt in city_tot.items():
        tot = sum(cnt.values())
        print("  %-4s 共 %4d 站：WGS %d / GCJ-02 %d / 其他 %d / 无对照 %d" % (
            c, tot, cnt["WGS-84"], cnt["GCJ-02"], cnt["其他偏差"], cnt["无对照"]))
    allg = sum(c["GCJ-02"] for c in city_tot.values())
    allo = sum(c["其他偏差"] for c in city_tot.values())
    print("\n⚠ 坐标系污染（GCJ-02 冒充 WGS-84）：%d 站" % allg)
    print("✗ 其他偏差（>30m 且非 GCJ）：%d 站" % allo)


if __name__ == "__main__":
    sys.exit(main())
