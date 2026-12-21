# -*- coding: utf-8 -*-
"""从 OSM route relation 的真实线位给城际/市郊线生成 `waypoints`（中间形状点）。

为什么：线网 JSON 只有站点坐标，map.js 用「站对 + Hermite 切向」插值，
站距 5~40 km 的城际线会被画成横穿城市的直线或急折。waypoints 是
map.js 现成的机制（`[{after:"站名", points:[[lon,lat],...]}]`），
把线位钉到真实铁路上，而且**只影响渲染**——里程、规划、票价都不读它。

做法：把 relation 的 way 几何首尾拼成一条折线 → 每个站投影到折线上取
沿线里程 → 相邻站之间的折线顶点用 Douglas-Peucker 抽稀 → 写成 waypoints。

用法：
    python tools/inject_waypoints.py --list          # 看内置线路表
    python tools/inject_waypoints.py 深圳 SS         # 注入单条
    python tools/inject_waypoints.py --all
    python tools/inject_waypoints.py 深圳 SS --dry   # 只检查站序是否顺着线位
"""

import argparse
import json
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import overpass as ov  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")

# (城市, 线 id) -> relation id。relation 的站序必须与 JSON 里方向站序同向或反向。
ROUTES = {
    ("深圳", "SS"): 21171640,        # 穗深城际：竹料=>深圳机场
    ("广州", "SSGZ"): 21171640,      # 穗深城际（竹料—新塘南段同在 21171640 上）
    ("广州", "DH"): 18529443,        # 广州东环-琶莲-佛莞城际：花都=>东莞西
    ("广州", "FD"): 18529443,
    ("广州", "GQ"): 7348708,         # 广清城际：广州白云=>飞霞
    ("上海", "JSR"): 8019733,        # 金山铁路：上海南=>金山卫
    ("北京", "S2"): 11494222,        # 市郊铁路 S2：黄土店=>延庆
    ("北京", "TMX"): 11286622,       # S601：通州西=>怀柔北
}


def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    return math.hypot((b[0] - a[0]) * 111.0,
                      (b[1] - a[1]) * 111.0 * math.cos(math.radians((a[0] + b[0]) / 2)))


def fetch_polyline(rel_id):
    """取 relation 的 way 几何，拼成折线 [(lat,lon),...]。

    relation 的 way 不保证按行驶顺序排列，也不保证首尾相接；直接按成员
    顺序 append 会出现「拼出 157 km 的 56 km 线路」这种重复兜圈。
    这里做贪心缝合：每次挑端点离当前末端最近的 way，必要时反向。
    """
    q = '[out:json][timeout:120];rel(%d);out body geom;' % rel_id
    els = ov.query(q, tries=3)
    rel = None
    for e in els:
        if e.get("type") == "relation":
            rel = e
            break
    if rel is None:
        raise RuntimeError("没取到 relation %d" % rel_id)

    ways = []
    for m in rel.get("members") or []:
        if m.get("type") != "way":
            continue
        seg = [(p["lat"], p["lon"]) for p in (m.get("geometry") or [])
               if p.get("lat") is not None]
        if len(seg) >= 2:
            ways.append(seg)
    if not ways:
        return [], (rel.get("tags") or {}), 0

    # 贪心缝合
    pts = list(ways.pop(0))
    gaps = 0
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
        if bd > 0.6:
            gaps += 1
        pts.extend(w)
    # 去重相邻重复点
    ded = [pts[0]]
    for p in pts[1:]:
        if hav(ded[-1], p) > 1e-5:
            ded.append(p)
    return ded, (rel.get("tags") or {}), gaps


def cumdist(pts):
    """计算折线各顶点的累计里程（km）。"""
    out = [0.0]
    for i in range(1, len(pts)):
        out.append(out[-1] + hav(pts[i - 1], pts[i]))
    return out


def rdp(pts, eps):
    """Douglas-Peucker，pts 为 [(lat,lon)]，eps 单位 km。"""
    if len(pts) < 3:
        return pts
    # 用等距投影的平面近似
    lat0 = sum(p[0] for p in pts) / len(pts)
    k = math.cos(math.radians(lat0))
    xy = [((p[1]) * 111.0 * k, p[0] * 111.0) for p in pts]

    def rec(i, j, keep):
        """递归处理区间或积分切分，累积中间结果。"""
        if j <= i + 1:
            return
        ax, ay = xy[i]
        bx, by = xy[j]
        dx, dy = bx - ax, by - ay
        L = math.hypot(dx, dy)
        best, idx = -1.0, -1
        for t in range(i + 1, j):
            px, py = xy[t]
            if L < 1e-9:
                d = math.hypot(px - ax, py - ay)
            else:
                d = abs(dx * (py - ay) - dy * (px - ax)) / L
            if d > best:
                best, idx = d, t
        if best > eps:
            keep.add(idx)
            rec(i, idx, keep)
            rec(idx, j, keep)

    keep = {0, len(pts) - 1}
    rec(0, len(pts) - 1, keep)
    return [pts[i] for i in sorted(keep)]


def project(pts, cd, target):
    """station 投影到折线：返回沿线里程（取最近顶点）。"""
    best, bi = 1e9, 0
    for i, p in enumerate(pts):
        d = hav(p, target)
        if d < best:
            best, bi = d, i
    return cd[bi], best


def build(city, lid, rel_id, dry=False, eps_km=0.25, max_pts=12):
    """读取站点清单与 OSM 数据，构建并写出城市地图 JSON。"""
    path = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(path, encoding="utf-8"))
    stations = {s["name"]: s for s in data["stations"]}
    line = data["lines"].get(lid)
    if not line:
        print("  %s 无此线，跳过" % lid)
        return None

    pts, tags, gaps = fetch_polyline(rel_id)
    if len(pts) < 2:
        print("  relation %d 无线位" % rel_id)
        return None
    cd = cumdist(pts)
    total = cd[-1]
    print("  relation %d「%s」%d 个顶点 / %.1f km / %d 处断口"
          % (rel_id, tags.get("name", "")[:24], len(pts), total, gaps))

    dirs = line.get("direction") or []
    if not dirs:
        return None
    # 选方向：把「站贴线位 + 站对沿线里程递增」算成分数，取分高的
    cands = []
    for d in dirs:
        names = [x["name"] for x in d["station"]]
        ss, offs, ok = [], [], True
        for nm in names:
            st = stations.get(nm)
            if st is None:
                ok = False
                break
            s, off = project(pts, cd, (st["lat"], st["lon"]))
            ss.append(s)
            offs.append(off)
        if not ok:
            continue
        good = sum(1 for i in range(len(names) - 1)
                   if offs[i] < 1.5 and offs[i + 1] < 1.5 and ss[i + 1] > ss[i])
        cands.append(((good, -max(offs)), d, ss, offs))
    if not cands:
        print("  没有可用方向")
        return None
    cands.sort(key=lambda x: x[0], reverse=True)
    _, d, ss, offs = cands[0]
    names = [x["name"] for x in d["station"]]
    far = [(names[i], round(offs[i], 2)) for i in range(len(names)) if offs[i] > 1.5]
    print("  方向 %s（%s→%s）：%d/%d 个站对可贴线位"
          % (d.get("id"), names[0], names[-1],
             sum(1 for i in range(len(names) - 1)
                 if offs[i] < 1.5 and offs[i + 1] < 1.5 and ss[i + 1] > ss[i]),
             len(names) - 1))
    if far:
        print("    离轨 >1.5km（跳过该站相邻段）：%s" % far[:8])
    if dry:
        return None

    # 生成 waypoints：只处理「两端站都贴线位且沿线里程递增」的站对
    wps, skipped = [], 0
    for i in range(len(names) - 1):
        s0, s1 = ss[i], ss[i + 1]
        if offs[i] > 1.5 or offs[i + 1] > 1.5 or s1 - s0 < 0.15:
            skipped += 1
            continue
        seg = [p for j, p in enumerate(pts) if s0 < cd[j] < s1]
        if len(seg) < 2:
            skipped += 1
            continue
        simp = rdp(seg, eps_km)
        if len(simp) > max_pts:
            step = len(simp) / float(max_pts)
            simp = [simp[int(t * step)] for t in range(max_pts)] + [simp[-1]]
        wps.append({"after": names[i],
                    "points": [[round(p[1], 6), round(p[0], 6)] for p in simp]})

    if not wps:
        print("  没生成形状点（站距都太短？）")
        return None
    d["waypoints"] = wps
    # 另一方向清掉，让 map.js 自动镜像
    for other in dirs:
        if other is not d:
            other.pop("waypoints", None)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    npts = sum(len(w["points"]) for w in wps)
    print("  写入 %d 段 / %d 个形状点（跳过 %d 段）-> %s"
          % (len(wps), npts, skipped, os.path.basename(path)))
    return len(wps)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("city", nargs="?")
    ap.add_argument("lines", nargs="*")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--dry", action="store_true")
    a = ap.parse_args()
    if a.list or (not a.city and not a.all):
        for (c, l), r in ROUTES.items():
            print("  %-4s %-6s relation %d" % (c, l, r))
        sys.exit(0)
    todo = list(ROUTES) if a.all else [(a.city, l) for l in a.lines]
    for c, l in todo:
        if (c, l) not in ROUTES:
            print("未知线路 %s %s" % (c, l))
            continue
        print("== %s %s" % (c, l))
        build(c, l, ROUTES[(c, l)], dry=a.dry)
