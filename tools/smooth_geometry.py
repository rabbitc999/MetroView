# -*- coding: utf-8 -*-
"""修锐角：去重复点 / 去尖刺 / Chaikin 切角，重投影 spans。

用法：python tools/smooth_geometry.py <城市> <线id> [...] [--iters 2] [--turn 120] [--dry]
"""
import argparse
import json
import math
import sys

sys.path.insert(0, r"D:\Desktop\Workspace\MetroAndroid\tools")
import osm_tracks as ot

ROOT = r"D:\Desktop\Workspace\MetroAndroid\app\src\main\assets\map"


def turn_deg(a, b, c):
    """计算三点形成的转折角（度）。"""
    ax, ay = b[0] - a[0], b[1] - a[1]
    bx, by = c[0] - b[0], c[1] - b[1]
    na, nb = math.hypot(ax, ay), math.hypot(bx, by)
    if na < 1e-12 or nb < 1e-12:
        return 180.0
    cosv = max(-1.0, min(1.0, (ax * bx + ay * by) / (na * nb)))
    return math.degrees(math.acos(cosv))


def max_turn(pts):
    """计算折线中的最大转折角，用于识别尖刺。"""
    return max((turn_deg(pts[i - 1], pts[i], pts[i + 1]) for i in range(1, len(pts) - 1)),
               default=0.0)


def dedupe(pts, eps=2e-7):
    """删除过近的重复点，保留端点。"""
    out = [pts[0]]
    for p in pts[1:]:
        if math.hypot(p[0] - out[-1][0], p[1] - out[-1][1]) > eps:
            out.append(p)
    return out


def despike(pts, limit=120.0, rounds=6):
    """反复删掉转折超过 limit 的点（尖刺/回头弯），保留端点。"""
    pts = [list(p) for p in pts]
    for _ in range(rounds):
        changed = False
        out = [pts[0]]
        for i in range(1, len(pts) - 1):
            if turn_deg(pts[i - 1], pts[i], pts[i + 1]) > limit:
                changed = True
                continue
            out.append(pts[i])
        out.append(pts[-1])
        pts = out
        if not changed:
            break
    return pts


def chaikin(pts, iters=2):
    """用 Chaikin 切角算法平滑折线，保持端点不变。"""
    for _ in range(iters):
        if len(pts) < 3:
            return pts
        out = [pts[0]]
        for a, b in zip(pts, pts[1:]):
            out.append([a[0] * 0.75 + b[0] * 0.25, a[1] * 0.75 + b[1] * 0.25])
            out.append([a[0] * 0.25 + b[0] * 0.75, a[1] * 0.25 + b[1] * 0.75])
        out.append(pts[-1])
        pts = out
    return pts


ap = argparse.ArgumentParser()
ap.add_argument("city")
ap.add_argument("lines", nargs="+")
ap.add_argument("--iters", type=int, default=1)
ap.add_argument("--turn", type=float, default=120.0)
ap.add_argument("--dry", action="store_true")
a = ap.parse_args()

path = ROOT + "\\" + a.city + "地铁.json"
data = json.load(open(path, encoding="utf-8"))
S = {s["name"]: (s["lon"], s["lat"]) for s in data["stations"]}

for lid in a.lines:
    ln = data["lines"].get(lid)
    if not ln or not isinstance(ln.get("geometry"), dict):
        print("跳过", lid)
        continue
    for tr in ln["geometry"]["tracks"]:
        orig = tr["path"]
        b = max_turn(orig)
        pts = despike(dedupe(orig), a.turn)
        pts = chaikin(pts, a.iters)
        tr["path"] = [[round(p[0], 7), round(p[1], 7)] for p in pts]
        print("%s %s：%d→%d 点，最大转折 %.0f°→%.0f°"
              % (lid, tr["id"], len(orig), len(pts), b, max_turn(tr["path"])))
    tracks = {t["id"]: t for t in ln["geometry"]["tracks"]}
    cd = {i: ot.cumdist(t["path"]) for i, t in tracks.items()}
    for i, t in tracks.items():
        t["length_km"] = round(cd[i][-1], 3)
    for sp in ln["geometry"].get("spans") or []:
        i = sp.get("track")
        if i not in tracks:
            continue
        an, bn = sp.get("from"), sp.get("to")
        if an not in S or bn not in S:
            continue
        ak, _, _, _ = ot.project(tracks[i]["path"], cd[i], *S[an])
        bk, _, _, _ = ot.project(tracks[i]["path"], cd[i], *S[bn])
        L = cd[i][-1]
        sp["from_km"] = round(min(max(ak, 0), L), 4)
        sp["to_km"] = round(min(max(bk, 0), L), 4)

if not a.dry:
    json.dump(data, open(path, "w", encoding="utf-8", newline="\n"),
              ensure_ascii=False, indent=1)
    print("已写入", path)
else:
    print("dry-run，未写盘")
