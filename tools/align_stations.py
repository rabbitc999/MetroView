# -*- coding: utf-8 -*-
"""把每个站的坐标「钉」到本线轨道上：全量站 × 线投影。

`tools/osm_tracks.py` 只在站点离轨道超过 20 m 时才写 `platform_coords`，
而且只对**参与 spans 的站**写。这一支补齐全量：

1. 遍历所有 `lines[].geometry.spans`，把 span 端点换算成轨道上的里程点，
   按 `(线路, 站名)` 聚合取平均 → 写进 `stations[].platform_coords[线路]`；
2. 只属于一条线的站、或者主坐标离轨道超过 400 m 的站，主坐标直接改成
   平台坐标（多线换乘站保留主坐标，靠 platform_coords 区分各线站台）。

用法：
    python tools/align_stations.py 郑州            # 只统计
    python tools/align_stations.py 郑州 --apply
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
APP_DIR = os.path.join(HERE, "..", "app", "src", "main", "assets", "map")


def hav_m(lon1, lat1, lon2, lat2):
    """两点球面距离（米），按 WGS-84 经纬度近似。"""
    R = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


def point_at_km(path, cd, km):
    """在线上按里程插值得到经纬度坐标。"""
    if km <= 0:
        return path[0]
    if km >= cd[-1]:
        return path[-1]
    lo, hi = 0, len(cd) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if cd[mid] <= km:
            lo = mid
        else:
            hi = mid
    seg = cd[hi] - cd[lo]
    t = (km - cd[lo]) / seg if seg > 0 else 0.0
    return (path[lo][0] + (path[hi][0] - path[lo][0]) * t,
            path[lo][1] + (path[hi][1] - path[lo][1]) * t)


def cumdist(pts):
    """计算折线各顶点的累计里程（km）。"""
    out = [0.0]
    for i in range(1, len(pts)):
        out.append(out[-1] + hav_m(pts[i - 1][0], pts[i - 1][1],
                                   pts[i][0], pts[i][1]) / 1000.0)
    return out


# 站点对齐：先按站名锁定候选，再用轨道垂距微调坐标。
def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("city")
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()

    path = os.path.join(APP_DIR, "%s地铁.json" % args.city)
    data = json.load(open(path, encoding="utf-8"))
    stations = {s["name"]: s for s in data["stations"]}

    projected = defaultdict(list)     # (lineId, name) -> [(lon, lat)]
    for lid, ln in data["lines"].items():
        geo = ln.get("geometry")
        if not isinstance(geo, dict) or "spans" not in geo:
            continue
        tracks = {t["id"]: (t["path"], cumdist(t["path"])) for t in geo["tracks"]}
        for sp in geo["spans"]:
            tk = tracks.get(sp["track"])
            if not tk:
                continue
            for key, kk in (("from", "from_km"), ("to", "to_km")):
                nm = sp.get(key)
                if not nm:
                    continue
                p = point_at_km(tk[0], tk[1], sp[kk])
                projected[(lid, nm)].append(p)

    plat = defaultdict(dict)          # name -> {lineId: (lon,lat)}
    for (lid, nm), pts in projected.items():
        lo = sum(p[0] for p in pts) / len(pts)
        la = sum(p[1] for p in pts) / len(pts)
        plat[nm][lid] = (lo, la)

    by_line = defaultdict(set)
    for lid, ln in data["lines"].items():
        for d in ln.get("direction") or []:
            for s in d.get("station") or []:
                by_line[s["name"]].add(lid)

    n_plat = n_move = 0
    moves = []
    for nm, per in plat.items():
        st = stations.get(nm)
        if not st:
            continue
        coords = st.setdefault("platform_coords", {})
        for lid, (lo, la) in per.items():
            coords[lid] = [round(lo, 6), round(la, 6)]
            n_plat += 1
        pts = list(per.values())
        avg = (sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts))
        d = hav_m(st["lon"], st["lat"], avg[0], avg[1])
        # 单线站：主坐标就是站台位置。
        # 多线换乘站：主坐标取各线站台的重心（>100 m 才动，避免把本来就准的站
        # 推开）—— 城郊线与郑许线在新郑机场相距 428 m（两个独立站台群），
        # 主坐标只认其中一侧的话，另一侧的站会持续报「离轨 428 m」。
        if len(by_line[nm]) == 1 or d > 100:
            st["lon"], st["lat"] = round(avg[0], 6), round(avg[1], 6)
            n_move += 1
            if d > 20:
                moves.append((nm, round(d, 1)))

    # 校验：所有站（按平台坐标）到本线所有轨道的最近距离
    # **必须做垂距投影，不能只比顶点**：RDP 会把长直段压成两个端点，
    # 直线区间的顶点间距可以到 500 m 以上，只比顶点会虚报几百米。
    def _min_off(path, lon, lat):
        """计算站点到折线的最小垂距（km），用于站点对齐。"""
        best = 1e18
        for i in range(len(path) - 1):
            ax, ay = path[i]
            bx, by = path[i + 1]
            kx = 111320.0 * math.cos(math.radians(lat))
            ky = 110540.0
            px, py = ax * kx, ay * ky
            qx, qy = bx * kx, by * ky
            tx, ty = lon * kx, lat * ky
            dx, dy = qx - px, qy - py
            L2 = dx * dx + dy * dy
            t = 0.0 if L2 < 1e-12 else max(0.0, min(1.0, ((tx - px) * dx + (ty - py) * dy) / L2))
            d = math.hypot(px + t * dx - tx, py + t * dy - ty)
            if d < best:
                best = d
        return best

    worst = []
    for lid, ln in data["lines"].items():
        geo = ln.get("geometry")
        if not isinstance(geo, dict):
            continue
        paths = [t["path"] for t in geo["tracks"]]
        for nm, per in plat.items():
            if lid not in per:
                continue
            lo, la = per[lid]
            best = min((_min_off(p, lo, la) for p in paths), default=1e18)
            worst.append((best, nm, lid))
    worst.sort(reverse=True)

    print("%s：平台坐标 %d 处 / 主坐标改写 %d 处" % (args.city, n_plat, n_move))
    if moves:
        print("  主坐标位移 >20 m 的站：", ", ".join("%s %.0fm" % m for m in moves[:12]))
    print("  站台到轨道最近距离 最大 %.1f m / 中位 %.1f m / >400 m 的 %d 个" % (
        worst[0][0], worst[len(worst) // 2][0],
        sum(1 for w in worst if w[0] > 400)))
    for w in worst[:6]:
        if w[0] > 100:
            print("    %-14s %-6s %.0f m" % (w[1], w[2], w[0]))

    if args.apply:
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print("已写回", path)


if __name__ == "__main__":
    sys.exit(main())
