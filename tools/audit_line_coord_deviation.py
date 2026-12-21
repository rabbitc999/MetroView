# -*- coding: utf-8 -*-
"""逐线坐标偏差：App 内置站点坐标  vs  OSM 站点要素坐标。

与 compare_app_vs_osm.py 的区别：这里**按线路**出结果，并且用了正确的匹配规则
（前面踩过的三个坑）：

  ① 候选筛选：只要 `public_transport=station` / `railway=station|halt`，
     排除 `highway=bus_stop`（上海的「人民广场」在 OSM 里只有公交站台，
     按名字直连会偏 525 km）；
  ② 多候选取最近：北京的「杨庄/九龙山/王佐」同时存在同名国铁站，
     必须取离 App 坐标最近的那个，不能取第一个；
  ③ 站名规范化：去 U+200E/U+200F/U+FEFF 等不可见字符、去尾部「站」。

输出：tools/out/line_coord_deviation.json（每条线一行的偏差统计）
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
APP_DIR = os.path.join(HERE, "..", "app", "src", "main", "assets", "map")

OSM_FILE = {
    "上海": "G:/上海地铁~江苏地铁.json", "北京": "G:/北京地铁.json",
    "广州": "G:/广州地铁.json", "深圳": "G:/深圳地铁.json", "合肥": "G:/合肥地铁.json",
}
NET = {"上海": "上海地铁", "北京": "北京地铁", "广州": "广州地铁",
       "深圳": "深圳地铁", "合肥": "合肥轨道交通"}

# 不可见字符 / 零宽字符
INVIS = re.compile(r"[-‏‪-‮⁠-⁤﻿]")
TRAIL_ST = re.compile(r"站$")


def clean(s):
    """规范化站名：去掉括号补充说明与首尾空白。"""
    if not s:
        return ""
    s = unicodedata.normalize("NFKC", s)
    s = INVIS.sub("", s)
    return s.strip()


def key_of(s):
    """站名匹配键：去不可见字符、去尾部「站」、去括号补充说明。"""
    s = clean(s)
    s = re.sub(r"[（(].*?[)）]", "", s)
    s = TRAIL_ST.sub("", s)
    return s.strip()


def hav(lon1, lat1, lon2, lat2):
    """两点球面大圆距离，单位 km。"""
    R = 6371.0088
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


# 网格索引按 0.05° 分块；全国数据逐站全表扫描会慢到不可用。
def load_osm_stations(path):
    """name_key -> [(lon, lat, raw_name, tags)]"""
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


def best_match(app_lon, app_lat, cands):
    """在同名候选里取离 App 坐标最近的站点，并考虑要素类型偏好。

    同名站点可能分布在多个城市，必须同时用距离与类型约束，
    否则会把车站匹配成同名公交站或道路节点。
    """
    if not cands:
        return None
    scored = []
    for lon, lat, raw, t in cands:
        d = hav(app_lon, app_lat, lon, lat)
        # 类型偏好：subway 站点优先于普通铁路站
        bonus = 0.0
        if t.get("station") == "subway" or t.get("subway") == "yes":
            bonus -= 0.001
        if t.get("public_transport") == "no":
            bonus += 0.5      # 明确非客运的（如货运站）排后面
        scored.append((d + bonus, d, lon, lat, raw))
    scored.sort()
    return scored[0]


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    out = []
    for city, osm_file in OSM_FILE.items():
        if not os.path.exists(osm_file):
            continue
        app = json.load(open(os.path.join(APP_DIR, "%s地铁.json" % city), encoding="utf-8"))
        osm_st = load_osm_stations(osm_file)
        stations = {s["name"]: (s["lon"], s["lat"]) for s in app["stations"]}

        for lid, ln in app["lines"].items():
            dirs = ln.get("direction") or []
            if not dirs:
                continue
            d = max(dirs, key=lambda x: len(x.get("station") or []))
            names = [s["name"] for s in d.get("station") or []]
            devs, detail = [], []
            for nm in names:
                if nm not in stations:
                    continue
                alon, alat = stations[nm]
                cands = osm_st.get(key_of(nm))
                if not cands:
                    continue
                b = best_match(alon, alat, cands)
                if b is None:
                    continue
                _, raw_d, olon, olat, raw_name = b
                devs.append(raw_d * 1000)
                detail.append({"app": nm, "osm": raw_name, "m": round(raw_d * 1000, 1)})
            if not devs:
                continue
            devs.sort()
            n = len(devs)
            out.append({
                "city": city, "line_id": lid, "line": ln.get("name") or lid,
                "stations": len(names), "matched": n,
                "coverage": round(100.0 * n / len(names), 1),
                "med": round(devs[n // 2], 1),
                "p90": round(devs[int(n * 0.9)], 1),
                "max": round(devs[-1], 1),
                "gt100": sum(1 for x in devs if x > 100),
                "gt300": sum(1 for x in devs if x > 300),
                "detail": sorted(detail, key=lambda x: -x["m"])[:5],
            })

    with open(os.path.join(HERE, "out", "line_coord_deviation.json"), "w", encoding="utf-8") as fp:
        json.dump(out, fp, ensure_ascii=False, indent=1)

    print("%-6s %-16s %6s %7s %9s %9s %9s %8s %8s" % (
        "城市", "线路", "站数", "覆盖", "中位m", "p90 m", "最大m", ">100m", ">300m"))
    print("-" * 84)
    for r in out:
        print("%-6s %-16s %6d %6.1f%% %9.1f %9.1f %9.1f %8d %8d" % (
            r["city"], r["line"][:16], r["stations"], r["coverage"], r["med"],
            r["p90"], r["max"], r["gt100"], r["gt300"]))
    print("-" * 84)
    print("共 %d 条线；最大偏差 >300m 的线：%d 条" % (
        len(out), sum(1 for r in out if r["max"] > 300)))
    worst = sorted(out, key=lambda r: -r["max"])[:12]
    print("\n最大偏差最大的线路：")
    for r in worst:
        print("  %s %s  max=%.0fm  p90=%.0fm  %s" % (
            r["city"], r["line"], r["max"], r["p90"],
            ", ".join("%s↔%s(%.0fm)" % (d["app"], d["osm"], d["m"]) for d in r["detail"][:2])))


if __name__ == "__main__":
    sys.exit(main())
