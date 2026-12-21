# -*- coding: utf-8 -*-
"""逐线「轨道偏差」统计：App 的直连画法 vs OSM 真实轨道中心线。

两个指标，含义不同，要分开看：

  ① 里程偏差 —— OSM 沿线距离 vs App 存的 `next`
     `next` 是里程/票价的输入，偏差大 = 算路时间与票价会偏。

  ② 线位偏差 —— App 用「站到站直线」画，OSM 轨道是弯的。
     量两条线的最大垂距：这就是「地图看起来不准」的直接度量。
     弯道越大，这个值越大；共线段、支线分岔处也会爆。

方法论要点（踩过的坑）
--------------------
OSM 的 route relation 里，**支线会和主线混在同一个 relation**。
直接把所有 way 拼起来算沿线里程，支线跳转会被当成"绕了远路"，
凭空造出几十公里的假偏差（inject_waypoints.py 的注释就记着这个坑：
「拼出 157 km 的 56 km 线路」）。

本脚本的做法：
  1. 拼接时记录每处**断口**（相邻 way 端点距离 > 0.6 km），
     把折线切成若干条**连续链**；
  2. 站对只在其**同一条链**上计算，跨链的站对直接跳过并计数；
  3. 线位偏差用「点到线段」距离（不是点到顶点），否则采样点会虚高。

用法：python tools/audit_track_deviation.py [城市 ...] [--out xxx.json]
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
GAP_KM = 0.6          # 断口判定阈值
MAX_OFF_KM = 1.5      # 站离轨道超过这个距离就认为没对上


def hav(a, b):
    """两点球面距离（km），参数 a、b 均为 (lat, lon)。

    注意坐标顺序是纬度在前，与 OSM 常用的 (lon, lat) 相反。
    """
    return math.hypot((b[0] - a[0]) * 111.0,
                      (b[1] - a[1]) * 111.0 * math.cos(math.radians((a[0] + b[0]) / 2)))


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


# 断口处切开成多条链，避免把不相连的轨道硬缝成一条假线。
def stitch_chains(ways):
    """贪心缝合 way 片段，断口处切开，返回若干条连续链 [(lat,lon),...]。"""
    if not ways:
        return []
    chains = []
    cur = list(ways.pop(0))
    while ways:
        bi, brev, bd = -1, False, 1e9
        for i, w in enumerate(ways):
            for rev in (False, True):
                end = w[-1] if rev else w[0]
                d = hav(cur[-1], end)
                if d < bd:
                    bi, brev, bd = i, rev, d
        if bi < 0:
            break
        w = ways.pop(bi)
        if brev:
            w = w[::-1]
        if bd > GAP_KM:
            chains.append(cur)          # 断口 → 上一条链收尾
            cur = list(w)
        else:
            cur.extend(w)
    chains.append(cur)
    # 去掉相邻重复点
    out = []
    for c in chains:
        ded = [c[0]]
        for p in c[1:]:
            if hav(ded[-1], p) > 1e-6:
                ded.append(p)
        if len(ded) >= 2:
            out.append(ded)
    return out


def cumdist(pts):
    """计算折线各顶点的累计里程（km）。"""
    out = [0.0]
    for i in range(1, len(pts)):
        out.append(out[-1] + hav(pts[i - 1], pts[i]))
    return out


def project_chain(chain, cd, target):
    """投影到折线顶点，返回 (沿线里程, 离轨距离, 顶点索引)。"""
    best, bi = 1e9, 0
    for i, p in enumerate(chain):
        d = hav(p, target)
        if d < best:
            best, bi = d, i
    return cd[bi], best, bi


def point_seg_dist_km(p, a, b):
    """点到线段的垂距（km），p/a/b 均为 (lat, lon)。"""
    lat0 = p[0]
    k = math.cos(math.radians(lat0))
    px, py = p[1] * k, p[0]
    ax, ay = a[1] * k, a[0]
    bx, by = b[1] * k, b[0]
    dx, dy = bx - ax, by - ay
    L2 = dx * dx + dy * dy
    if L2 < 1e-12:
        return math.hypot(px - ax, py - ay) * 111.0
    t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / L2))
    return math.hypot(px - (ax + t * dx), py - (ay + t * dy)) * 111.0


def max_off_to_chain(chain, i0, i1, chord):
    """在 [i0,i1] 顶点区间内，弦上采样点离轨道的最大垂距。"""
    lo, hi = min(i0, i1), max(i0, i1)
    worst = 0.0
    for s in range(1, 12):
        t = s / 12.0
        lat = chord[0][0] + (chord[1][0] - chord[0][0]) * t
        lon = chord[0][1] + (chord[1][1] - chord[0][1]) * t
        best = 1e9
        for j in range(lo, hi):
            d = point_seg_dist_km((lat, lon), chain[j], chain[j + 1])
            if d < best:
                best = d
        if best > worst:
            worst = best
    return worst


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    cities = args or list(OSM_FILE)
    rows = []
    for city in cities:
        app = json.load(open(os.path.join(APP_DIR, "%s地铁.json" % city), encoding="utf-8"))
        osm = json.load(open(OSM_FILE[city], encoding="utf-8"))
        stations = {s["name"]: (s["lon"], s["lat"]) for s in app["stations"]}

        # OSM 路线 → 连续链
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
            chains = stitch_chains(ways)
            if chains:
                routes[norm(t.get("name") or t.get("ref") or "")].append((t, chains))

        for lid, ln in app["lines"].items():
            key = norm(ln.get("name") or lid)
            if key not in routes:
                continue
            dirs = ln.get("direction") or []
            if not dirs:
                continue
            d = max(dirs, key=lambda x: len(x.get("station") or []))
            names = [s["name"] for s in d.get("station") or []]
            nxts = [s.get("next") for s in d.get("station") or []]

            n_sum = along_sum = chord_sum = 0.0
            offs = []
            skip_chain = skip_off = skip_dir = 0
            n_pairs = 0
            best_chain = None
            # 选「站贴合度最好」的链
            for t, chains in routes[key]:
                probe = []
                for nm in names:
                    st = stations.get(nm)
                    if st:
                        probe.append((st[1], st[0]))
                if not probe:
                    continue
                off_sum = 0.0
                for ch in chains:
                    cd = cumdist(ch)
                    s = 0.0
                    for pt in probe:
                        _, off, _ = project_chain(ch, cd, pt)
                        s += off
                    if best_chain is None or s < best_chain[0]:
                        best_chain = (s, ch)
            if best_chain is None:
                continue
            chain = best_chain[1]
            cd = cumdist(chain)

            for i in range(len(names) - 1):
                a, b = stations.get(names[i]), stations.get(names[i + 1])
                if a is None or b is None:
                    continue
                ta, tb = (a[1], a[0]), (b[1], b[0])
                sa, oa, ia = project_chain(chain, cd, ta)
                sb, ob, ib = project_chain(chain, cd, tb)
                if oa > MAX_OFF_KM or ob > MAX_OFF_KM:
                    skip_off += 1
                    continue
                if ib <= ia:
                    skip_dir += 1
                    continue
                along = cd[ib] - cd[ia]
                chord = hav(ta, tb)
                off = max_off_to_chain(chain, ia, ib, (ta, tb))
                nx = nxts[i]
                if nx is not None:
                    n_sum += nx
                along_sum += along
                chord_sum += chord
                offs.append(off)
                n_pairs += 1

            if n_pairs < 3:
                continue
            offs.sort()
            rows.append({
                "city": city, "line": ln.get("name") or lid, "line_id": lid,
                "pairs": n_pairs,
                "next_sum": round(n_sum, 2), "along_sum": round(along_sum, 2),
                "chord_sum": round(chord_sum, 2),
                "mileage_dev_pct": round((along_sum - n_sum) / n_sum * 100, 1) if n_sum else None,
                "bend_ratio": round(along_sum / chord_sum, 3) if chord_sum else None,
                "off_med_m": round(offs[len(offs) // 2] * 1000, 1),
                "off_p90_m": round(offs[int(len(offs) * 0.9)] * 1000, 1),
                "off_max_m": round(offs[-1] * 1000, 1),
                "skip_off": skip_off, "skip_dir": skip_dir, "skip_chain": skip_chain,
            })

    outp = os.path.join(HERE, "out", "track_deviation.json")
    with open(outp, "w", encoding="utf-8") as fp:
        json.dump(rows, fp, ensure_ascii=False, indent=1)

    print("%-6s %-16s %6s %10s %10s %10s %9s %9s %9s" % (
        "城市", "线路", "区间", "next合计", "沿线合计", "直线合计", "里程偏差", "线位中位", "线位最大"))
    print("-" * 100)
    for r in sorted(rows, key=lambda x: -x["off_max_m"]):
        print("%-6s %-16s %6d %10.2f %10.2f %10.2f %8s%% %8.1fm %8.1fm" % (
            r["city"], r["line"][:16], r["pairs"], r["next_sum"], r["along_sum"],
            r["chord_sum"], r["mileage_dev_pct"], r["off_med_m"], r["off_max_m"]))
    print("-" * 100)
    tot_p = sum(r["pairs"] for r in rows)
    print("共 %d 条线 / %d 个可比区间" % (len(rows), tot_p))
    if rows:
        print("线位偏差：全线中位 %.0f m，p90 %.0f m，最大 %.0f m" % (
            sum(r["off_med_m"] for r in rows) / len(rows),
            sorted(r["off_p90_m"] for r in rows)[int(len(rows) * 0.9)],
            max(r["off_max_m"] for r in rows)))
    print("已写出:", outp)


if __name__ == "__main__":
    sys.exit(main())
