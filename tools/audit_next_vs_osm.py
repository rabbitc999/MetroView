# -*- coding: utf-8 -*-
"""审计：App 的 `direction[].station[].next` 与 OSM 真实线位沿距离的差异。

`next` 是里程与票价的输入（AGENTS.md §4.3），App 里它跟站点直线距离存在矛盾。
OSM 的 route relation 带真实轨道几何，可以算出「沿线距离」，用来判断：
  · App 的 next 是错的（该改）
  · 还是只是线路有弯道，直线距离本来就更短（不用改）

用法：python tools/audit_next_vs_osm.py [城市 ...]
"""
from __future__ import annotations

import json
import math
import os
import re
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
APP_DIR = os.path.join(HERE, "..", "app", "src", "main", "assets", "map")

OSM_FILE = {
    "上海": "G:/上海地铁~江苏地铁.json", "北京": "G:/北京地铁.json",
    "广州": "G:/广州地铁.json", "深圳": "G:/深圳地铁.json", "合肥": "G:/合肥地铁.json",
}
NET = {"上海": "上海地铁", "北京": "北京地铁", "广州": "广州地铁",
       "深圳": "深圳地铁", "合肥": "合肥轨道交通"}
URBAN = ("subway", "light_rail", "tram", "monorail", "metro")


def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    return math.hypot((b[0] - a[0]) * 111.0,
                      (b[1] - a[1]) * 111.0 * math.cos(math.radians((a[0] + b[0]) / 2)))


def cumdist(pts):
    """计算折线各顶点的累计里程（km）。"""
    out = [0.0]
    for i in range(1, len(pts)):
        out.append(out[-1] + hav(pts[i - 1], pts[i]))
    return out


# way 片段按端点贪心缝合：OSM 成员顺序不等于行驶顺序。
def stitch(ways):
    """贪心缝合 way 片段成一条折线。"""
    if not ways:
        return []
    pts = list(ways.pop(0))
    while ways:
        bi, brev, bd = -1, False, 1e9
        for i, w in enumerate(ways):
            for rev in (False, True):
                end = w[-1] if rev else w[0]
                d = hav(pts[-1], end)
                if d < bd:
                    bi, brev, bd = i, rev, d
        if bi < 0:
            break
        w = ways.pop(bi)
        if brev:
            w = w[::-1]
        pts.extend(w)
    return pts


def norm(s):
    """规范化字符串或记录结构，消除格式差异。"""
    if not s:
        return ""
    s = s.split(":")[0].split("：")[0].split("(")[0].split("（")[0]
    m = re.search(r"(\d+)\s*号?线", s)
    if m:
        return m.group(1) + "号线"
    s = re.sub(r"^(地铁|轻轨|有轨电车|市域铁路|市域轨道交通|云巴|智轨|有轨|快速公交)\s*", "", s.strip())
    return s.strip()


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    cities = sys.argv[1:] or list(OSM_FILE)
    print("%-6s %-14s %8s %10s %10s %10s %8s" % (
        "城市", "线路", "区间数", "next合计", "线位合计", "偏差", "偏差率"))
    print("-" * 78)
    grand = {"n": 0, "bad": 0, "worst": []}
    for city in cities:
        app = json.load(open(os.path.join(APP_DIR, "%s地铁.json" % city), encoding="utf-8"))
        osm = json.load(open(OSM_FILE[city], encoding="utf-8"))
        stations = {s["name"]: (s["lon"], s["lat"]) for s in app["stations"]}

        # OSM 路线 → 折线
        routes = defaultdict(list)
        for e in osm["elements"]:
            if e.get("type") != "relation":
                continue
            t = e.get("tags") or {}
            if t.get("type") != "route" or t.get("route") not in URBAN:
                continue
            net = t.get("network") or ""
            if not (net.startswith(NET[city]) or
                    (not net and (t.get("name") or "").startswith(city))):
                continue
            ways = []
            for m in e.get("members") or []:
                if m.get("type") != "way":
                    continue
                seg = [(p["lat"], p["lon"]) for p in (m.get("geometry") or [])
                       if p.get("lat") is not None]
                if len(seg) >= 2:
                    ways.append(seg)
            pts = stitch(ways) if ways else []
            if len(pts) >= 2:
                routes[norm(t.get("name") or t.get("ref") or "")].append((t, pts, cumdist(pts)))

        for lid, ln in app["lines"].items():
            key = norm(ln.get("name") or lid)
            if key not in routes or not routes[key]:
                continue
            # 取站最多的 OSM 方向
            _, pts, cd = max(routes[key], key=lambda r: len(r[1]))
            dirs = ln.get("direction") or []
            if not dirs:
                continue
            d = max(dirs, key=lambda x: len(x.get("station") or []))
            names = [s["name"] for s in d.get("station") or []]
            # 站投影到折线 → 沿线里程
            ss, offs = [], []
            for nm in names:
                st = stations.get(nm)
                if st is None:
                    ss.append(None)
                    offs.append(1e9)
                    continue
                best, bi = 1e9, 0
                for i, p in enumerate(pts):
                    d2 = hav(p, (st[1], st[0]))
                    if d2 < best:
                        best, bi = d2, i
                ss.append(cd[bi])
                offs.append(best)
            n_sum = o_sum = 0
            n_n = 0
            bad = 0
            for i in range(len(names) - 1):
                nxt = (d.get("station") or [])[i].get("next")
                if nxt is None or ss[i] is None or ss[i + 1] is None:
                    continue
                if offs[i] > 1.5 or offs[i + 1] > 1.5:
                    continue          # 站没贴上线，跳过
                if ss[i + 1] < ss[i]:
                    continue          # 站序反了，跳过
                o = ss[i + 1] - ss[i]
                n_sum += nxt
                o_sum += o
                n_n += 1
                if abs(o - nxt) > max(0.12, nxt * 0.15):
                    bad += 1
                    if len(grand["worst"]) < 25:
                        grand["worst"].append((city, lid, names[i], names[i + 1],
                                               round(nxt, 3), round(o, 3)))
            if n_n < 3:
                continue
            dev = (o_sum - n_sum) / n_sum * 100 if n_sum else 0
            flag = "  <<<" if abs(dev) > 3 else ""
            print("%-6s %-14s %8d %10.2f %10.2f %9.1f%% %7.1f%%%s" % (
                city, ln.get("name") or lid, n_n, n_sum, o_sum, dev,
                100.0 * bad / n_n, flag))
            grand["n"] += n_n
            grand["bad"] += bad
    print("-" * 78)
    print("合计 %d 个可比区间，其中偏差 >15%% 的 %d 个（%.1f%%）" % (
        grand["n"], grand["bad"], 100.0 * grand["bad"] / max(1, grand["n"])))
    print("\n偏差最大的区间：")
    for row in sorted(grand["worst"], key=lambda r: -abs(r[5] - r[4]))[:15]:
        print("   %s %s  %s→%s   next=%.3f  线位=%.3f  差 %+.3f km" % (
            row[0], row[1], row[2], row[3], row[4], row[5], row[5] - row[4]))


if __name__ == "__main__":
    sys.exit(main())
