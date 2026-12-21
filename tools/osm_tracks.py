# -*- coding: utf-8 -*-
"""从 OSM route relation 生成 App 的**线级轨道图** `lines[id].geometry`。

结构
----
```jsonc
"lines": {
  "SD": {
    "geometry": {
      "tracks": [
        { "id": "T1", "path": [[lon, lat], ...], "length_km": 36.21 }
      ],
      "spans": [
        { "track": "T1", "from": "北新桥", "to": "东直门",
          "from_km": 0.0,  "to_km": 1.28 }
      ]
    }
  }
}
```

为什么是**线级**而不是 direction 级
-----------------------------------
OSM 的两个方向常常是**两套独立的 way**（首都机场线 20 vs 16 个 way，交集只有 1），
而且**站序会漏站**（首都机场线的 relation 漏了「望京南」，但 way 几何是全的）。
所以：
  · 轨道挂在**线**上，两个方向共用一份 → 渲染时同线只画一个方向；
  · 站序以 **App 自己的 direction 为准**，OSM 只提供「线位」；
  · 几何来自 OSM 的 way 成员，**比 App 的 waypoints 更真实**（OSM 是实测路网）。

三个关键的算法决策
------------------
1. **按 relation 成员顺序拼接，而不是几何贪心缝合。**
   OSM 的 route relation 里 way 成员**本来就是按线路顺序排的**，相邻成员首尾相接
   （间隙 0.0 m）。用几何贪心反而会把「站内联络线」（首都机场线北新桥往西的 1.26 km
   存车线）误当成主线开头，把一条连续的链切成两段。

2. **用 OSM stop 锚点算里程，而不是拿 App 站坐标去投影。**
   App 的站坐标有真实误差（首都机场线「北新桥」偏西 1360 m、「东直门」偏南 ~600 m），
   用它投影会导致正线链被判「离站太远」而丢弃，最后只剩那条 1.26 km 的支线。
   OSM 的 stop 成员自带坐标，是轨道里程的权威锚点。

3. **序列对齐（DP）App 站序 ↔ OSM stop 序。**
   两边都会漏站（OSM 漏未来站「望京南」，App 漏 OSM 多出的站）。
   用带间隙罚分的编辑距离对齐，才能既认出已对齐的站，又留出「未匹配站」的位置。

处理链
------
1. **关系匹配**：按 App 方向的站名集合与 OSM relation stop 名做软匹配 F1，
   再用颜色做二次确认（避免「1 号线」在城际/国铁里重名）。
2. **建轨道**：按 relation 成员顺序拼 way，接不上的 way 单独成链（站内联络线/存车线）。
3. **去重**：几何重合度 ≥85% 的链只保留长的那条
   （两个方向各画一套 way 时会产出近乎重合的双线）。
4. **抽稀**：Douglas-Peucker（默认 6 m）—— OSM way 顶点密度极高，不抽稀 JSON 会爆。
5. **平滑**：Chaikin 切角（默认 2 轮）—— 圆滑且**不产生过冲**，
   真实轨道用 Catmull-Rom 会甩出凸包。
6. **算 spans**：DP 对齐出的 OSM stop 锚点投影到轨道 → 沿线里程；
   未匹配的 App 站（如未来站「望京南」）取轨道上离它最近的点。
7. **写回** `lines[id].geometry`，`MetroGraph` / `MetroV2` 零改动。

用法
----
    python tools/osm_tracks.py --city 北京 --list        # 看 App 线 ↔ OSM relation 匹配
    python tools/osm_tracks.py --city 北京 --dry          # 只算不写
    python tools/osm_tracks.py --city 北京 --apply
    python tools/osm_tracks.py --city 北京 --lines SD --apply  # 只做某条线
    python tools/osm_tracks.py --city 北京 --apply --fix-stations  # 顺带修正站坐标
"""

from __future__ import annotations

import argparse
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
    "南京": "G:/上海地铁~江苏地铁.json", "徐州": "G:/上海地铁~江苏地铁.json",
    "成都": "G:/成都地铁.json", "重庆": "G:/重庆地铁.json",
    "郑州": "G:/郑州地铁_geom_full.json",
    "天津": "G:/天津地铁_geom_full.json",
    "苏州": "G:/苏州地铁_geom_full.json",
    "西安": "G:/西安地铁.json",
    "哈尔滨": "G:/哈尔滨地铁.json",
    "杭州": "G:/杭州地铁.json",
    "武汉": "G:/武汉地铁.json",
}
NET = {"上海": ["上海地铁", "上海市域", "上海磁浮", "松江有轨电车"], "北京": ["北京地铁", "北京市郊铁路"],
       "广州": ["广州地铁", "佛山地铁"], "深圳": ["深圳地铁", "东莞轨道交通", "深圳有轨电车"],
       "合肥": ["合肥轨道交通"], "南京": ["南京地铁", "南京有轨电车"],
       "徐州": ["徐州地铁"], "成都": ["成都地铁"],
       "重庆": ["重庆轨道交通", "重庆市郊铁路"],
       "郑州": ["郑州地铁", "河南郑许轨道"],
       "天津": ["天津地铁"],
       "苏州": ["苏州轨道交通"],
       "西安": ["西安地铁"],
       "哈尔滨": ["哈尔滨地铁"],
       # 杭州导出里混有宁波/绍兴/温州/台州等浙江其他城市，靠 network 前缀隔离
       "杭州": ["杭州地铁", "绍兴轨道交通"],
       "武汉": ["武汉地铁"]}
# 城际/市郊走 `waypoints` 手绘折线，不建线级轨道（折线模式会和 track 打架）。
SKIP_LINES = {
    "深圳": {"SS", "SSJQ", "SD", "SD2", "SH", "ZZ"},
    # 广州：6 条城际 + 28 号线（佛穗莞城际）都走 waypoints；广州东环城际的
    # `geometry: "polyline"` 是折线模式标记，不能被 track 对象覆盖。
    # （芳白城际 FB、广花城际 GH 已从数据里删除，不再列。）
    "广州": {"DH", "SSGZ", "GQ", "GFZ", "FD", "GFXH", "G28"},
}
URBAN = ("subway", "light_rail", "tram", "monorail", "metro")
# 有些 relation 的交路口径和 App 不一样，**只能当合成源，不能进候选**：
# 苏州 4 号线的「木里 ↔ 龙道浜」把主线（龙道浜—红庄）与支线（红庄—木里）
# 串成一条，选中它会让 SZ4 的支线轨道把整段干线再画一遍（轨道总长 71 km，
# 干线重影）。支线的真实线位用合成出来的「红庄 ↔ 木里」那条 relation。
SKIP_RELS = {
    "苏州": {8439220, 8439221},
}# 城际/快线有些是 route=railway（京雄城际）、route=subway（京雄快线），
# 名字明确时也收进来。
EXTRA_REL_NAMES = ("北京雄安R1线", "京雄快线")
EXTRA_REL_LINE = {"R1": "北京雄安R1线",
                  "CDS3": "成都市域铁路S3资阳线: 资阳北站 → 福田"}
GAP_KM = 0.6          # way 断口判定
RDP_EPS_M = 6.0       # 抽稀容差（米）
CHAIKIN = 2           # 平滑轮数
SNAP_M = 400.0        # OSM stop 吸附到车站要素的距离上限
APP_SNAP_M = 400.0    # OSM stop 吸附不到车站要素时，退而吸附到 App 站坐标的距离上限
MAX_OFFSET_KM = 0.35  # 站离轨道超过这个距离算没对上
MAX_ANCHOR_DM = 500.0 # OSM 锚点与 App 原坐标的最大允许偏差（超出视为误匹配）
ALIGN_GAP = 0.55      # 序列对齐的间隙罚分
ALIGN_BONUS = 2.0     # 序列对齐的匹配奖励
MIN_SIM = 0.30        # 站名相似度下限


# ------------------------------------------------------------------ 几何
def hav_m(lon1, lat1, lon2, lat2):
    """两点球面距离（米），按 WGS-84 经纬度近似。"""
    R = 6371008.8
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


def hav_km(lon1, lat1, lon2, lat2):
    """两点球面距离（km），按 WGS-84 经纬度近似。"""
    return hav_m(lon1, lat1, lon2, lat2) / 1000.0


def cumdist(pts):
    """计算折线各顶点的累计里程（km）。"""
    out = [0.0]
    for i in range(1, len(pts)):
        out.append(out[-1] + hav_km(pts[i - 1][0], pts[i - 1][1], pts[i][0], pts[i][1]))
    return out


def rdp(pts, eps_m):
    """Douglas-Peucker。pts = [(lon,lat),...]，eps 单位**米**。

    注意：垂距必须在**局部平面（米）**里算。
    直接拿经纬度差去和「米」比较，量纲差 10^5 倍，中间点会被全部删光。
    """
    if len(pts) < 3:
        return list(pts)
    lat0 = math.radians(sum(p[1] for p in pts) / len(pts))
    kx = 111320.0 * math.cos(lat0)
    ky = 110540.0
    q = [(p[0] * kx, p[1] * ky) for p in pts]
    keep = {0, len(pts) - 1}
    stack = [(0, len(pts) - 1)]
    while stack:
        i, j = stack.pop()
        if j <= i + 1:
            continue
        ax, ay = q[i]
        bx, by = q[j]
        dx, dy = bx - ax, by - ay
        L = math.hypot(dx, dy)
        best, idx = -1.0, -1
        for k in range(i + 1, j):
            px, py = q[k]
            if L < 1e-12:
                d = math.hypot(px - ax, py - ay)
            else:
                d = abs(dx * (py - ay) - dy * (px - ax)) / L
            if d > best:
                best, idx = d, k
        if best > eps_m:
            keep.add(idx)
            stack.append((i, idx))
            stack.append((idx, j))
    return [pts[k] for k in sorted(keep)]


def chaikin(pts, iters=1):
    """Chaikin 切角：每段替换成 1/4、3/4 两点。圆滑且不越出凸包。"""
    for _ in range(iters):
        if len(pts) < 3:
            break
        out = [pts[0]]
        for i in range(len(pts) - 1):
            ax, ay = pts[i]
            bx, by = pts[i + 1]
            out.append((ax * 0.75 + bx * 0.25, ay * 0.75 + by * 0.25))
            out.append((ax * 0.25 + bx * 0.75, ay * 0.25 + by * 0.75))
        out.append(pts[-1])
        pts = out
    return pts


def _local(chain, lon, lat):
    """以 (lon,lat) 为原点的局部平面坐标（米）。"""
    kx = 111320.0 * math.cos(math.radians(lat))
    ky = 110540.0
    return [((p[0] - lon) * kx, (p[1] - lat) * ky) for p in chain]


def project(chain, cd, lon, lat):
    """点到折线的**真实垂距投影**。

    返回 (沿线里程 km, 垂距 m, 顶点索引 i, 段内比例 t)。
    比「最近顶点」准得多 —— 抽稀后顶点间距可能上百米。
    """
    if not chain:
        return 0.0, 1e9, 0, 0.0
    pts = _local(chain, lon, lat)
    best = (1e18, 0, 0.0, 0.0)
    for i in range(len(chain) - 1):
        ax, ay = pts[i]
        bx, by = pts[i + 1]
        dx, dy = bx - ax, by - ay
        L2 = dx * dx + dy * dy
        if L2 < 1e-12:
            t = 0.0
        else:
            t = (-ax * dx - ay * dy) / L2
            t = 0.0 if t < 0 else (1.0 if t > 1 else t)
        px, py = ax + t * dx, ay + t * dy
        d = math.hypot(px, py)
        if d < best[0]:
            km = cd[i] + (cd[i + 1] - cd[i]) * t
            best = (d, i, t, km)
    d0 = math.hypot(pts[0][0], pts[0][1])
    if d0 < best[0]:
        best = (d0, 0, 0.0, cd[0])
    dn = math.hypot(pts[-1][0], pts[-1][1])
    if dn < best[0]:
        best = (dn, len(chain) - 1, 0.0, cd[-1])
    return best[3], best[0], best[1], best[2]


def dedupe_pts(pts):
    """删除相邻过近的点，保持折线顺序。"""
    out = [pts[0]]
    for p in pts[1:]:
        if hav_km(out[-1][0], out[-1][1], p[0], p[1]) > 1e-6:
            out.append(p)
    return out


# ------------------------------------------------------------------ 轨道构建
def ordered_ways(rel, ways, way_by_id):
    """按 relation 成员顺序取出 way 几何（成员顺序即线路顺序）。

    **不能按端点去重**：同一个 way 在 route relation 里出现两次是合法的
    （上/下行两个成员，方向相反），首都机场线的 3 号航站楼支线就靠这个
    表达「出去再回来」。按端点去重会把回程那一半丢掉。
    """
    out = []
    for mi, m in enumerate(rel.get("members") or []):
        if m.get("type") != "way":
            continue
        ref = m.get("ref")
        pts = ways.get((rel["id"], mi)) or way_by_id.get(ref)
        if not pts or len(pts) < 2:
            continue
        out.append(pts)
    return out


def stitch_ordered(way_list, gap_km=GAP_KM):
    """按成员顺序拼接 way，自动纠正方向。

    接不上的 way（间隙 > gap_km）单独成链 —— 通常是站内联络线、存车线、
    或者出站匝道。主线依然完整，只是多出几条短链。
    """
    chains, cur = [], []
    for w in way_list:
        if not cur:
            cur = list(w)
            continue
        d_fwd = hav_km(cur[-1][0], cur[-1][1], w[0][0], w[0][1])
        d_rev = hav_km(cur[-1][0], cur[-1][1], w[-1][0], w[-1][1])
        if min(d_fwd, d_rev) <= gap_km:
            cur.extend(w if d_fwd <= d_rev else w[::-1])
        else:
            chains.append(cur)
            cur = list(w)
    if cur:
        chains.append(cur)
    return [c for c in (dedupe_pts(x) for x in chains) if len(c) >= 2]


def simplify_chain(chain, tol_m=40.0, roundtrip_min_km=5.0):
    """把含**上下行双线**的链压成一条单向路径。

    市郊铁路的 OSM way 有些城市是**上下行分开**的两套，顺序拼接后会变成
    「A→…→Z→…→A」的往返；渲染只需要一条单向轨道，所以这里把往返段去掉。
    （北京实测 S501 是**单向** 146.8 km，与官方 144.6 km 吻合，不要误以为
    是往返翻倍 —— 怀密线单程就是 144.6 km。）

    两条必要的约束：
    · **环线要展开**：2 号线是环，首尾重合，若按往返处理会把整条线压成一个点。
      环线改成「展开成直线」（去掉末尾那个与起点重复的点），视觉上仍是完整的圈。
    · **只压「整链往返」**：市郊铁路的 way 是上下行两套，拼接后是
      「A→…→Z→…→A」，必须压掉后半段（否则里程翻倍，里程表全错）。
      但**局部的折返是真实几何**，不能压 —— 首都机场线去 3 号航站楼再折回来
      就是真实轨道（往返段只有 3.8 km，且在链的中部），压掉会丢掉整个航站楼支线。
      所以只有「重复段的起点就是链首、终点就是链尾」才判定为整链往返。
    """
    if len(chain) < 3:
        return list(chain)
    # 1) 环线展开
    if hav_m(chain[0][0], chain[0][1], chain[-1][0], chain[-1][1]) <= 150:
        chain = chain[:-1]
        if len(chain) < 3:
            return chain
    # 2) 去整链往返
    lat0 = sum(p[1] for p in chain) / len(chain)
    kx = 111320.0 * math.cos(math.radians(lat0))
    ky = 110540.0
    first = {}
    keep = [True] * len(chain)
    for i, (lon, lat) in enumerate(chain):
        ci, cj = int(lon * kx / tol_m), int(lat * ky / tol_m)
        hit = None
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for idx in first.get((ci + di, cj + dj), ()):
                    if abs(lon - chain[idx][0]) * kx <= tol_m and \
                            abs(lat - chain[idx][1]) * ky <= tol_m:
                        hit = idx
                        break
                if hit is not None:
                    break
            if hit is not None:
                break
        if hit is None:
            first.setdefault((ci, cj), []).append(i)
            continue
        seg_km = cumdist(chain[hit:i + 1])[-1]
        if hit == 0 and i == len(chain) - 1 and seg_km >= roundtrip_min_km:
            for m in range(hit + 1, i + 1):
                keep[m] = False
    return [p for p, k in zip(chain, keep) if k]


def _points_near_end(chain, end, within_km=1.0, max_pts=12):
    """从 chain 的某一端（0=链首、-1=链尾）往链内取 `within_km` 内的点。

    不含接口点本身 —— 接口点是两条链共用的，拿它比永远重合。
    """
    pts = chain if end == 0 else chain[::-1]
    out, acc = [], 0.0
    for i in range(1, len(pts)):
        acc += hav_km(pts[i - 1][0], pts[i - 1][1], pts[i][0], pts[i][1])
        if acc > within_km or len(out) >= max_pts:
            break
        out.append(pts[i])
    return out


def _same_corridor(a, ea, b, eb, tol_m=120.0, within_km=5.0, min_shared_km=1.5):
    """接口之后两条链是否还**长时间**共用同一条走廊（= Y 形分叉，不能缝成一条）。

    首都机场线的区间段（分叉点 → 北新桥）与主线在分叉点**各自走开**：一侧往西、
    一侧往东，接口之后没有重合 → 是断开的续接，应该缝起来。

    S2 线相反：「南口 → 沙城」和「南口 → 延庆」两支在接口（南口）之后还并线
    十几公里，缝起来会得到一条「延庆→南口→沙城」的假 103 km 链（里程虚高、
    沿线里程全错）。这种必须留成两条轨道。

    **判据看的是重合长度，不是「接口附近有点重合」**：两条同线区间接在拐角处时，
    拐角两侧 120 m 内会有少量点互相靠近，但只有几百米，不是 Y 形分叉。
    """
    pa = _points_near_end(a, ea, within_km, max_pts=100000)
    pb = _points_near_end(b, eb, within_km, max_pts=100000)
    if not pa or not pb:
        return False
    pa = sample_chain(pa, 50.0)
    kx = 111320.0 * math.cos(math.radians(pa[0][1]))
    ky = 110540.0
    cell = max(tol_m, 60.0)
    grid = defaultdict(list)
    for lon, lat in pb:
        grid[(int(lon * kx / cell), int(lat * ky / cell))].append((lon, lat))
    n = 0
    for lon, lat in pa:
        ci, cj = int(lon * kx / cell), int(lat * ky / cell)
        hit = False
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for plon, plat in grid.get((ci + di, cj + dj), ()):
                    if math.hypot((plon - lon) * kx, (plat - lat) * ky) <= tol_m:
                        hit = True
                        break
                if hit:
                    break
            if hit:
                break
        if hit:
            n += 1
    return n * 0.05 >= min_shared_km


def _chain_km(chain):
    """计算折线链的总长度（km）。"""
    return sum(hav_km(chain[i][0], chain[i][1], chain[i + 1][0], chain[i + 1][1])
               for i in range(len(chain) - 1))


def link_chains(chains, gap_km=0.35):
    """把**端点相接**的链串成完整轨道。

    首都机场线就是典型：relation 的第一个 way 是「分叉点 → 北新桥」的区间段
    （往西 1.26 km），后面的 way 是主线（往东）。两者共用分叉点，
    按成员顺序拼接时会切成两条链，但它们**本来是一条线**。

    两条约束：
    · 接口之后还共用走廊的（Y 形分叉）不缝 —— S2 的沙城/延庆两支在「南口」
      共点，缝起来会得到假的 103 km 链，判据见 `_same_corridor()`；
    · 但**短链**（≤1.5 km，站内联络线 / 存车线 / 站台股道）例外：它本来就会
      贴着主线走一段，是线路的一部分（怀密线古北口那条 0.69 km 就是站台股道，
      不缝的话「古北口」站会落在外面那条小链上，主线少掉终点）。
    """
    chains = [list(c) for c in chains]
    while True:
        best = None
        for i in range(len(chains)):
            for j in range(i + 1, len(chains)):
                for ei in (0, -1):
                    for ej in (0, -1):
                        d = hav_km(chains[i][ei][0], chains[i][ei][1],
                                   chains[j][ej][0], chains[j][ej][1])
                        if d > gap_km:
                            continue
                        if min(_chain_km(chains[i]), _chain_km(chains[j])) > 1.5 and \
                                _same_corridor(chains[i], ei, chains[j], ej):
                            continue
                        if best is None or d < best[0]:
                            best = (d, i, j, ei, ej)
        if best is None:
            return chains
        _, i, j, ei, ej = best
        a, b = chains[i], chains[j]
        ai = a if ei == -1 else a[::-1]     # 相接端变成 ai 的尾
        bj = b if ej == 0 else b[::-1]      # 相接端变成 bj 的头
        merged = dedupe_pts(ai + bj)
        chains = [c for k, c in enumerate(chains) if k not in (i, j)]
        chains.append(merged)


def sample_chain(chain, step_m=50.0):
    """按里程等距采样链上的点。

    不能直接用「抽稀后的顶点」做比对：OSM 的 way 顶点密度差异很大，
    抽稀后 28 km 的线只剩 21 个点，两条几乎重合的链也匹配不上
    （实测重合度 0.65，达不到 0.85 的判重阈值），于是回程链和主线都被保留，
    缝合后会串成 55 km 的往返假链。
    """
    cd = cumdist(chain)
    out = []
    for i in range(len(chain)):
        out.append(chain[i])
        if i + 1 >= len(chain):
            break
        seg_km = cd[i + 1] - cd[i]
        n = max(1, int(seg_km * 1000.0 / step_m))
        ax, ay = chain[i]
        bx, by = chain[i + 1]
        for k in range(1, n + 1):
            t = float(k) / n
            out.append((ax + (bx - ax) * t, ay + (by - ay) * t))
    return out


def chain_overlap(a_pts, b_pts, kx, ky, tol_m=150.0, q=0.90):
    """a 的采样点到 b 的最近距离的 q 分位数（米）。越小 = 越重合。

    用「90% 的采样点都在对方 150 m 内」来判重 —— 允许一条链比另一条
    短一截（回程链常常缺一段匝道），但不会把「共线但不同区间」误判成同一条。
    """
    cell = max(tol_m, 60.0)
    grid = defaultdict(list)
    for lon, lat in b_pts:
        grid[(int(lon * kx / cell), int(lat * ky / cell))].append((lon, lat))
    ds = []
    for lon, lat in a_pts:
        ci, cj = int(lon * kx / cell), int(lat * ky / cell)
        best = 1e18
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for plon, plat in grid.get((ci + di, cj + dj), ()):
                    ddx = (plon - lon) * kx
                    ddy = (plat - lat) * ky
                    d = ddx * ddx + ddy * ddy
                    if d < best:
                        best = d
        ds.append(math.sqrt(best))
    if not ds:
        return 1e9
    ds.sort()
    idx = min(len(ds) - 1, int(len(ds) * q))
    return ds[idx]


def dedupe_chains(chains, tol_m=150.0, q=0.90):
    """几何重合的链只保留长的那条（两个方向各画一套 way 会产出重影双线）。

    排序按**长度**而不是点数 —— 点数会被抽稀前的冗余顶点干扰。

    **Y 形支线不能当重影去掉**：上海 10 号线两条支线在龙溪路分叉后共用
    35 km 干线，短的那条 90% 的采样点都在干线 150 m 内，只看 q 分位数会被
    误判成重复。判据补一条：候选链还有 >1.5 km 的「对方附近找不到的点」
    就是真实分叉，保留。
    """
    if not chains:
        return []
    lat0 = sum(c[0][1] for c in chains) / len(chains)
    kx = 111320.0 * math.cos(math.radians(lat0))
    ky = 110540.0
    samples = [sample_chain(c, 50.0) for c in chains]
    order = sorted(range(len(chains)), key=lambda i: -cumdist(chains[i])[-1])
    kept, kept_idx = [], []
    for i in order:
        dup = False
        for ki in kept_idx:
            if chain_overlap(samples[i], samples[ki], kx, ky, tol_m, q) <= tol_m:
                # 候选链有一截明显不在对方附近：可能是真分叉（10 号线支线），
                # 也可能是同一对方向的局部线位偏差（深圳 7 号线上行线离下行
                # 4.5 km）。前者有一个端点根本不在这条走廊上，后者两个端点都贴着。
                if unique_km(samples[i], samples[ki], kx, ky, tol_m) > 1.5 and \
                        _far_end(chains[i], chains[ki]):
                    continue
                dup = True
                break
        if not dup:
            kept.append(chains[i])
            kept_idx.append(i)
    return kept


def _far_end(a_chain, b_chain, max_km=0.5):
    """a 的首/末点是否有一个离 b 超过 max_km（= 真分叉的终点，而不是走廊上的局部偏移）。"""
    cd = cumdist(b_chain)
    for p in (a_chain[0], a_chain[-1]):
        _, off, _, _ = project(b_chain, cd, p[0], p[1])
        if off > max_km * 1000.0:
            return True
    return False


def unique_km(a_pts, b_pts, kx, ky, tol_m=150.0):
    """a 的采样点里，离 b 超过 tol_m 的部分总长（采样间距 50 m）。"""
    cell = max(tol_m, 60.0)
    grid = defaultdict(list)
    for lon, lat in b_pts:
        grid[(int(lon * kx / cell), int(lat * ky / cell))].append((lon, lat))
    n = 0
    for lon, lat in a_pts:
        ci, cj = int(lon * kx / cell), int(lat * ky / cell)
        best = 1e18
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for plon, plat in grid.get((ci + di, cj + dj), ()):
                    ddx = (plon - lon) * kx
                    ddy = (plat - lat) * ky
                    d = ddx * ddx + ddy * ddy
                    if d < best:
                        best = d
        if math.sqrt(best) > tol_m:
            n += 1
    return n * 0.05


# ------------------------------------------------------------------ OSM 载入
# OSM 数据解析入口：节点、way、relation 分开索引，供后续几何缝合与站序对齐。
def load_osm(path):
    """读取 OSM 数据并建立站点与关系索引。"""
    d = json.load(open(path, encoding="utf-8"))
    ways = {}          # 合成 id -> [(lon,lat)]（way 成员的内联几何）
    way_by_id = {}     # 真实 way id -> [(lon,lat)]
    stations = defaultdict(list)   # name -> [(lon,lat)]
    relations = []
    for e in d.get("elements", []):
        if e.get("type") == "node":
            t = e.get("tags") or {}
            if e.get("lat") is None:
                continue
            is_station = (t.get("public_transport") == "station"
                          or t.get("railway") in ("station", "halt", "platform"))
            if is_station:
                nm = t.get("name") or t.get("name:zh") or ""
                if nm:
                    stations[nm].append((e["lon"], e["lat"]))
        elif e.get("type") == "way":
            g = e.get("geometry") or []
            pts = [(p["lon"], p["lat"]) for p in g if p.get("lon") is not None]
            if len(pts) >= 2:
                way_by_id[e["id"]] = pts
        elif e.get("type") == "relation":
            t = e.get("tags") or {}
            if t.get("type") != "route":
                continue
            route = t.get("route")
            net = t.get("network") or ""
            # 市郊铁路（S2/S6xx）在 OSM 里是 route=train，必须单独放进来；
            # 国铁的 train relation（network 为空）不要，否则会把京广线之类也捞进来。
            is_urban = route in URBAN
            is_suburban = route == "train" and ("市郊" in net or "市域" in net)
            is_extra = t.get("name") in EXTRA_REL_NAMES
            if is_urban or is_suburban or is_extra:
                relations.append(e)
    # relation 里的 way 成员带内联几何。
    # **key 必须带成员序号**：同一个 way 在 route relation 里可能出现两次
    # （上/下行两个成员，方向相反），用 ref 做 key 会让后一个成员
    # 覆盖前一个的方向，拼接出来的链方向就错了。
    for r in relations:
        for mi, m in enumerate(r.get("members") or []):
            if m.get("type") != "way":
                continue
            g = m.get("geometry") or []
            pts = [(p["lon"], p["lat"]) for p in g if p.get("lon") is not None]
            if len(pts) >= 2:
                ways[(r["id"], mi)] = pts
    return ways, way_by_id, stations, relations


# 未开通线路的线位在 OSM 里不是 route relation，而是**带线路名的
# railway=construction way**（2026-12 的北京截图里 22/28/M101/1 支线/3 号线/
# 大兴机场线北延/京雄快线都有）。名字和 App 线 id 的对照写在这里。
CONSTRUCTION_ALIASES = {
    "B22": ["北京地铁22号线"],
    "B28": ["北京地铁28号线"],
    "M101": ["北京地铁M101线"],
    "B1": ["北京地铁1号线支线"],
    "B3": ["北京地铁3号线"],
    "DXJ": ["北京地铁大兴机场线北延"],
    # 上海：19/20/21/22/23 号线只有施工线位；13 号线西/东延伸、12 号线、
    # 15 号线南延伸在 OSM 里也是 construction way（relation 只到已通段）。
    "S13": ["上海地铁13号线"],
    "S12": ["上海地铁12号线"],
    "S15": ["上海地铁15号线南延伸工程"],
    "S19": ["上海轨道交通19号线"],
    "S20": ["上海轨道交通20号线"],
    "S21": ["上海地铁21号线"],
    "S22": ["上海地铁22号线"],
    "S23": ["上海地铁23号线"],
    # 深圳：在建/规划线在 OSM 里只有 `railway=construction` 的 way；
    # 13 号线北延、20 号线二期也在里面。
    "SZ13": ["深圳地铁13号线"],
    "SZ15": ["深圳地铁15号线"],
    "SZ17": ["深圳地铁17号线"],
    "SZ19": ["深圳地铁19号线"],
    "SZ20": ["深圳地铁20号线二期"],
    "SZ22": ["深圳地铁22号线"],
    "SZ25": ["深圳地铁25号线"],
    "SZ27": ["深圳地铁27号线"],
    "SZ29": ["深圳地铁29号线"],
    "SZ32": ["深圳地铁32号线"],
    # 广州：8/12/13/18/22 号线的延伸段、24 号线、佛山 4/11 号线在 OSM 里是
    # `railway=construction` 的 way；relation 只覆盖已通段。
    "G8": ["广州地铁8号线", "广州地铁8号线北延段"],
    "G12": ["广州地铁12号线"],
    "G13": ["广州地铁13号线"],
    "G18": ["广州地铁18号线", "广州地铁18号线南延段"],
    "G22": ["广州地铁22号线"],
    "G24": ["广州地铁24号线"],
    "F4": ["佛山地铁4号线"],
    "F11": ["佛山地铁11号线"],
}
CONSTRUCTION_GAP_KM = 1.2   # 施工 way 常被车站/区间切开，接缝比 relation 的大

# 未来线借用别的线的实测线位（只给**未来方向**用）：
#   · 新 18 号线西段（车公庄—西直门—…—西二旗—龙泽西）走的是**老 13 号线**的走廊，
#     老 13 的 relation 就是它的实测线位；
#   · 新 13 号线西段（龙泽西—东北旺—上地软件园—马连洼）反过来走**18 号线一期**的走廊。
# 实测垂距：西直门 240 m、四道口 17 m、清华东路西口 193 m、龙泽西 132 m，
# 都在吸附阈值内；车公庄不在老 13 上（1.0 km），用 FUTURE_CONNECTORS 补一段。
BORROW_RELATIONS = {
    "B18": [1667375, 1667376],   # 地铁 13 号线（东直门 ↔ 西直门）
    "B13": [20010805, 20010820], # 北京地铁 18 号线一期（马连洼 ↔ 天通苑东）
}
FUTURE_CONNECTORS = {
    # 目的线: [(站A, 站B), ...] —— 借来的线位没有覆盖的短接段
    "B18": [("车公庄", "西直门")],
}


def load_construction_ways(path):
    """OSM 里 `railway=construction` 的 way，按 `name` 分组 → {名字: [折线, ...]}。"""
    d = json.load(open(path, encoding="utf-8"))
    groups = defaultdict(list)
    for e in d.get("elements", []):
        if e.get("type") != "way":
            continue
        t = e.get("tags") or {}
        if t.get("railway") != "construction" and not t.get("construction"):
            continue
        nm = t.get("name") or ""
        g = e.get("geometry") or []
        pts = [(p["lon"], p["lat"]) for p in g if p.get("lon") is not None]
        if not nm or len(pts) < 2:
            continue
        groups[nm].append(pts)
    return groups


def construction_chains(groups, aliases, gap_km=CONSTRUCTION_GAP_KM, closed_loop=False):
    """把某条线的施工 way 拼成链。

    施工 way 没有 relation 的成员顺序，只能**按端点贪心缝合**（link_chains 本来就
    是干这个的）；上下行分开画的两套会被 `_same_corridor` 判成共走廊而保持两条，
    后面 dedupe_chains 会去掉重影。
    """
    if not aliases:
        return []
    ways = []
    for nm, ws in groups.items():
        if any(a in nm for a in aliases):
            ways.extend(ws)
    if not ways:
        return []
    chains = [list(w) for w in ways]
    # 先展开环线（首尾重合）再按几何去重：上下行两条隧道各画一套时，
    # 直接 link 会把两个闭合环在共同起点串成 64 km 的假链（上海/深圳 15 号线）。
    chains = [simplify_chain(c) for c in chains]
    chains = dedupe_chains(chains)
    chains = link_chains(chains, gap_km=gap_km)
    # 环线（`is_loop`）不能按往返切：深圳 15 号线施工线位就是一个闭合环，
    # 切开后会变成两条半环（15.4 + 16.1 km），站点落在两条轨道上来回跳。
    if not closed_loop:
        chains = split_roundtrip(chains)
    return [simplify_chain(c) for c in chains]


def split_roundtrip(chains, near_km=1.5):
    """把「A→…→B→…→A'」的往返链在折返点切成两段。

    施工线位常是**上下行两条隧道各画一套**。link_chains 会在共同端点把
    两条接成一条 84 km 的链（上海 22 号线崇明线就是：35.5 + 42.2 km 两条
    约 40 km 的隧道接成 84 km，station pair 的 span 全是 2~30 倍的假绕行）。
    relation 里的往返靠 `simplify_chain` 的「整链往返」判据（首尾重合 <40 m），
    施工链的首尾常差几百米，所以这里按「首尾相近」单独处理：
    在离起点最远的点切开，两段交给 dedupe 去留一条。

    **首尾重合 <200 m 的是环线，不是往返**（深圳 15 号线施工线位就是一个
    32 km 的闭合环），不能切。
    """
    out = []
    for c in chains:
        if len(c) < 4:
            out.append(c)
            continue
        d_ends = hav_km(c[0][0], c[0][1], c[-1][0], c[-1][1])
        total = cumdist(c)[-1]
        if d_ends < 0.2:
            out.append(c)
            continue
        if d_ends <= near_km and total > 2 * max(d_ends, 0.5) + 1.0:
            best_i, best_d = 0, 0.0
            for i, p in enumerate(c):
                d = hav_km(c[0][0], c[0][1], p[0], p[1])
                if d > best_d:
                    best_i, best_d = i, d
            a, b = c[:best_i + 1], c[best_i:]
            if cumdist(a)[-1] > 0.3 and cumdist(b)[-1] > 0.3:
                out.extend([a, b])
                continue
        out.append(c)
    return out


def chains_from_relations(rids, rels, ways, way_by_id):
    """把指定 relation id 的 way 拼成链（用于给别的线借线位）。"""
    wanted = set(rids or [])
    chains = []
    for r in rels:
        if r["id"] not in wanted:
            continue
        for c in stitch_ordered(ordered_ways(r, ways, way_by_id)):
            chains.append(simplify_chain(c))
    return dedupe_chains(chains)


def build_station_grid(stations):
    """车站要素的空间索引（0.05° 网格）。"""
    grid = defaultdict(list)
    for nm, lst in stations.items():
        for lon, lat in lst:
            grid[(int(lat * 20), int(lon * 20))].append((nm, lon, lat))
    return grid


def relation_stops(rel, grid, app_grid=None):
    """relation 的 stop 成员 → [(站名, lon, lat)]，**保持成员顺序**。

    OSM 的 stop 成员顺序就是线路顺序，是里程锚点的权威来源。
    stop 节点本身通常没有 name，要按坐标吸附到附近的车站要素。

    `app_grid`：App 站坐标的兜底索引。上海那份导出只有 488 个带名车站要素，
    3 号线 29 个 stop 里只有 11 个能吸到（中位距离 719 m），relation 因此匹配
    不上（覆盖率闸门过不了）。App 站坐标与 OSM stop 的实测偏差中位 0 m、
    最大 307 m，作为**命名**兜底足够可靠；线位/里程仍用 OSM stop 坐标。
    """
    out = []
    for m in rel.get("members") or []:
        if m.get("type") != "node":
            continue
        role = (m.get("role") or "")
        if not (role.startswith("stop") or role == "platform"):
            continue
        if m.get("lat") is None:
            continue
        lat, lon = m["lat"], m["lon"]
        best, bd = None, 1e18
        gi, gj = int(lat * 20), int(lon * 20)
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for nm, lo, la in grid.get((gi + di, gj + dj), ()):
                    d = hav_m(lon, lat, lo, la)
                    if d < bd:
                        best, bd = (nm, lo, la), d
        if best and bd <= SNAP_M:
            out.append((best[0], best[1], best[2]))
            continue
        if app_grid:
            for di in (-1, 0, 1):
                for dj in (-1, 0, 1):
                    for nm, lo, la in app_grid.get((gi + di, gj + dj), ()):
                        d = hav_m(lon, lat, lo, la)
                        if d < bd:
                            best, bd = (nm, lo, la), d
            if best and bd <= APP_SNAP_M:
                # 名字来自 App，坐标仍用 OSM stop（线位锚点不能被 App 误差带偏）
                out.append((best[0], lon, lat))
                continue
        out.append((None, lon, lat))
    return out


# ------------------------------------------------------------------ 站名匹配
INVIS = re.compile(r"[-‎‏﻿]")
BRACKET = re.compile(r"[（(].*?[)）]")


def name_key(s):
    """站名规范化键：去不可见字符、去括号补充、去尾部「站/地铁站」。

    OSM 常带前缀（「首都机场2号航站楼」），App 不带（「2号航站楼」），
    所以匹配要靠包含关系，不能靠严格相等。
    """
    if not s:
        return ""
    s = INVIS.sub("", s)
    s = BRACKET.sub("", s)
    s = re.sub(r"(地铁站|火车站|机场站|站)$", "", s.strip())
    return s.strip()


def soft_sim(a, b):
    """两个站名的相似度（0~1）。"""
    ak, bk = name_key(a), name_key(b)
    if not ak or not bk:
        return 0.0
    if ak == bk:
        return 1.0
    if len(ak) >= 2 and len(bk) >= 2 and (ak in bk or bk in ak):
        # 长度比惩罚：包含但长度差很多，可信度下降
        return 0.15 + 0.85 * min(len(ak), len(bk)) / max(len(ak), len(bk))
    return 0.0


def soft_overlap(app_names, osm_names):
    """两边做贪心软匹配，返回命中数。"""
    used = set()
    hits = 0
    for a in app_names:
        ak = name_key(a)
        if not ak:
            continue
        for i, b in enumerate(osm_names):
            if i in used:
                continue
            if soft_sim(a, b) >= MIN_SIM:
                used.add(i)
                hits += 1
                break
    return hits


def soft_f1(app_names, osm_names):
    """软匹配的 F1：既看 App 的召回率，也看 OSM 的精确率。"""
    if not app_names or not osm_names:
        return 0.0
    hits = soft_overlap(app_names, osm_names)
    if not hits:
        return 0.0
    return 2.0 * hits / (len(app_names) + len(osm_names))


def seq_align(app_names, osm_names):
    """序列对齐：App 站序 ↔ OSM stop 序。

    带间隙罚分的编辑距离 DP，返回 {app_index: osm_index}。
    两边都可能漏站（OSM 漏未来站，App 漏 OSM 多出的站），
    所以「未匹配」必须是合法结果，不能硬凑。

    返回 (pairs, app_unmatched, osm_unmatched)
    """
    n, m = len(app_names), len(osm_names)
    NEG = -1e18
    dp = [[NEG] * (m + 1) for _ in range(n + 1)]
    bt = [[None] * (m + 1) for _ in range(n + 1)]
    dp[0][0] = 0.0
    for i in range(n + 1):
        for j in range(m + 1):
            base = dp[i][j]
            if base == NEG:
                continue
            if i < n and j < m:
                s = soft_sim(app_names[i], osm_names[j])
                if s >= MIN_SIM:
                    v = base + s * ALIGN_BONUS - 0.25
                    if v > dp[i + 1][j + 1]:
                        dp[i + 1][j + 1] = v
                        bt[i + 1][j + 1] = ("M", i, j)
            if i < n:      # App 的站 OSM 没有 → 跳过
                v = base - ALIGN_GAP
                if v > dp[i + 1][j]:
                    dp[i + 1][j] = v
                    bt[i + 1][j] = ("A", i, j)
            if j < m:      # OSM 的站 App 没有 → 跳过
                v = base - ALIGN_GAP
                if v > dp[i][j + 1]:
                    dp[i][j + 1] = v
                    bt[i][j + 1] = ("O", i, j)
    pairs = {}
    i, j = n, m
    while (i, j) != (0, 0):
        b = bt[i][j]
        if b is None:
            break
        k, pi, pj = b
        if k == "M":
            pairs[pi] = pj
        i, j = pi, pj
    app_unmatched = [i for i in range(n) if i not in pairs]
    osm_unmatched = [j for j in range(m) if j not in set(pairs.values())]
    return pairs, app_unmatched, osm_unmatched


def align_both(app_names, osm_names):
    """考虑 OSM 站序与 App **正序或反序**一致。

    OSM relation 的方向常与 App 的方向相反（首都机场线 rel 2062998 是
    「北新桥 → 2号航站楼」，App 的 SD_0 是「2号航站楼 → 北新桥」），
    单向 DP 对齐会把整条线错开，所以两种都试，取覆盖更多 App 站的。
    """
    p1 = seq_align(app_names, osm_names)
    m = len(osm_names) - 1
    rev = list(reversed(osm_names))
    p2 = seq_align(app_names, rev)
    p2b = ({ai: (m - oj) for ai, oj in p2[0].items()}, p2[1], p2[2])
    return p1 if len(p1[0]) >= len(p2b[0]) else p2b


def color_dist(c1, c2):
    """计算 OSM 线路颜色与 App 颜色的差异，用于线路匹配。"""
    def parse(c):
        """解析 OSM 颜色字符串为 RGB 三元组。"""
        if not c:
            return None
        c = c.strip().lstrip("#")
        if len(c) == 3:
            c = "".join(ch * 2 for ch in c)
        try:
            return (int(c[0:2], 16), int(c[2:4], 16), int(c[4:6], 16))
        except ValueError:
            return None
    a, b = parse(c1), parse(c2)
    if not a or not b:
        return 999
    return sum((x - y) ** 2 for x, y in zip(a, b)) ** 0.5


# ------------------------------------------------------------------ 主流程
def match_relations(app_line, dirs, osm_rels, stops_cache, grid, min_f1=0.45, min_cov=0.5,
                    app_grid=None):
    """给一条 App 线（或**某一个方向**）找出对应的 OSM relation 列表。

    `min_cov` 是**覆盖率闸门**：候选 relation 的停靠站必须至少有这么大比例
    能按顺序对上某个 App 方向。只靠站名集合的 F1 会把「18 号线 ↔ 13 号线」
    这种共走廊线路配在一起（18 号线只跟 13 号线共用几个站，几何却是 13 号线的），
    加上顺序对齐的覆盖率就能挡掉。
    """
    scored = []
    for r in osm_rels:
        t = r.get("tags") or {}
        key = r["id"]
        if key not in stops_cache:
            stops_cache[key] = relation_stops(r, grid, app_grid)
        stops = [s[0] for s in stops_cache[key] if s[0]]
        if not stops:
            continue
        # F1 按**最匹配的那个方向**算，不按全方向并集：18 号线「现在 11 站 + 未来
        # 19 站」的并集是 22 站，对 OSM 的 6 个 stop 只有 0.43 会被直接筛掉，
        # 但它跟单个方向比是 0.71、几何就是这条线。
        j = max((soft_f1(d["names"], stops) for d in dirs if d["names"]), default=0.0)
        if j < min_f1:
            continue
        cov = 0.0
        for d in dirs:
            if not d["names"]:
                continue
            pairs, _, _ = align_both(d["names"], stops)
            cov = max(cov, float(len(pairs)) / len(d["names"]))
        if cov < min_cov:
            continue
        cdist = color_dist(t.get("colour"), app_line.get("color"))
        # 颜色是二次确认：站名 F1 不高、颜色又差很远的，基本是**共走廊的另一条线**。
        # 典型：18 号线（紫 #5652A0）只剩 13 号线（黄 #F9E700）可配，F1 0.51、
        # 颜色距离 273 —— 不挡掉就会把 13 号线的轨道写到 18 号线上。
        if cdist != 999 and cdist > 160 and j < 0.8:
            continue
        scored.append((j - cdist / 255.0 * 0.15, j, cdist, r))
    scored.sort(key=lambda x: -x[0])
    return scored


def _stations_on_track(tk, name, anchor, app_station, loose_anchor=None):
    """把一个站投影到轨道上，**所有候选坐标取垂距最小的那个**。

    候选有三个：通过闸门的 OSM 锚点、没通过闸门的 OSM 锚点（`loose`）、App 原坐标。
    OSM 的 stop 节点一般更权威（App 坐标有 6~400 m 误差），但反过来也成立：
    App 的「八达岭」偏东 845 m、OSM stop 却在轨道旁 13 m —— 只因为与 App 坐标
    相差超过 `MAX_ANCHOR_DM` 就被闸门丢掉，这一段 span 就没了。三个都算、取更近的，
    既有「雁栖湖」（OSM 有个同名点远在 3.7 km 外，App 坐标反而贴着轨道）也不会被带偏。
    """
    best = None
    for src in (anchor, loose_anchor, app_station):
        if not src:
            continue
        lon, lat = src[0], src[1]
        km, off, i, t = project(tk["path"], tk["_cd"], lon, lat)
        if best is None or off < best[1]:
            best = (km, off, i, t, (lon, lat))
    return best


def build_line_geometry(app_line, dirs, rels, ways, way_by_id, stations,
                        stops_cache, grid,
                        rdp_eps=RDP_EPS_M, chaikin_iters=CHAIKIN,
                        extra_chains=None, borrowed_chains=None, line_id=None):
    """生成 tracks + spans，同时给出站坐标修正建议。

    `extra_chains`：OSM 里没有 route relation 的线（未来线）从
    `railway=construction` way 拼出来的链；有它时**未来方向也生成 spans**。
    `borrowed_chains`：从别的线借来的实测线位（新 18 借老 13、新 13 借 18 一期），
    单独成轨且**只给未来方向用**，不会让现在的运营方向误吸附到别人的轨道上。
    """
    extra_chains = list(extra_chains or [])
    borrowed_chains = list(borrowed_chains or [])
    has_future_track = bool(extra_chains or borrowed_chains)

    # 1. 收集所有 relation 的 way —— **每个 relation 按成员顺序单独拼接**！
    #    两个方向的 way 混在一起缝，会把「A 去 + A 回」接成一条 54 km 的假链
    #    （inject_waypoints.py 的注释就记着这个坑：拼出 157 km 的 56 km 线路）。
    chains = []
    for r in rels:
        # 先在**单个 relation 内部**把断头接回去：深圳 7/9 号线的两个方向
        # 各自在终点处断成「主线 + 末端一小段」（深大丽湖 2.65 km、太安 3.9 km），
        # 断口 0.35~0.6 km。如果先跨 relation 去重，这两截末端会被当成
        # 「只出现在一个方向」的重影删掉，剩下两条半截主线拼不成整条线。
        cs = [simplify_chain(c) for c in stitch_ordered(ordered_ways(r, ways, way_by_id))]
        chains.extend(link_chains(cs))
    chains.extend(extra_chains)
    # 1b. 先去重：两个方向各一套 way 会产出近乎重合的双线
    #     （必须在缝合之前，否则回程链会跟主线+区间段串成 55 km 的往返假链）
    chains = dedupe_chains(chains)
    # 1c. 再缝合：把**不同 relation 之间**被切开的区间段（联络线 / 首末段）接回主线
    chains = link_chains(chains)
    # 1d. 缝合后可能产生新的重影，再去一次
    chains = dedupe_chains(chains)
    if not chains:
        return None

    # 2. 抽稀 + 平滑
    tracks = []
    for i, ch in enumerate(chains):
        simp = rdp(ch, rdp_eps)
        sm = chaikin(simp, chaikin_iters)
        cd = cumdist(sm)
        tracks.append({"id": "T%d" % (i + 1), "path": sm, "length_km": round(cd[-1], 3),
                       "_cd": cd, "_raw": ch})

    # 2b. 借来的线位：单独成轨并打 `_borrowed`，只给未来方向当候选
    for ch in dedupe_chains([list(c) for c in borrowed_chains]):
        simp = rdp(ch, rdp_eps)
        sm = chaikin(simp, chaikin_iters)
        cd = cumdist(sm)
        tracks.append({"id": "T%d" % (len(tracks) + 1), "path": sm,
                       "length_km": round(cd[-1], 3), "_cd": cd, "_raw": ch,
                       "_borrowed": True})

    # 3. 站锚点：DP 对齐 App 站序与 OSM stop 序（双向）
    #    anchor[app_name] = (lon, lat, 来源)
    #    **距离闸门**：锚点与 App 原坐标相差 >MAX_ANCHOR_DM 的不采用 ——
    #    规划站（如「上地软件园」「龙泽西」）在 OSM 里还没有自己的 station 要素，
    #    stop 节点会被吸附到相邻的已建站（实测偏差 800~3100 m），采信就会把
    #    App 的站坐标拽到别的站上去。
    anchors = {}
    loose = {}      # 全部 OSM 锚点（不过闸门）；只给**投影**用，不给站坐标修正用
    rejected = {}
    for r in rels:
        stops = stops_cache.get(r["id"]) or []
        stop_names = [s[0] for s in stops]
        for d in dirs:
            if d.get("future"):
                continue
            pairs, app_un, _ = align_both(d["names"], stop_names)
            for ai, oj in pairs.items():
                nm = d["names"][ai]
                lon, lat = stops[oj][1], stops[oj][2]
                a = stations.get(nm)
                # 松散锚点：App 坐标本身有 6~400 m 误差（八达岭偏东 845 m），
                # 被 500 m 闸门挡掉的锚点未必是错的，投影时还要用（见 _stations_on_track）。
                lp = loose.get(nm)
                if lp is None or (a and hav_m(a[0], a[1], lon, lat) < hav_m(a[0], a[1], lp[0], lp[1])):
                    loose[nm] = (lon, lat)
                if a:
                    dist = hav_m(a[0], a[1], lon, lat)
                    if dist > MAX_ANCHOR_DM:
                        prev = rejected.get(nm)
                        if prev is None or dist > prev:
                            rejected[nm] = dist
                        continue
                prev = anchors.get(nm)
                if prev is None:
                    anchors[nm] = (lon, lat, "osm")
                else:
                    # 同一站多个锚点：取与 App 原坐标更接近的那个
                    if a:
                        d1 = hav_m(a[0], a[1], lon, lat)
                        d0 = hav_m(a[0], a[1], prev[0], prev[1])
                        if d1 < d0:
                            anchors[nm] = (lon, lat, "osm")

    # 3.9 端点补站：OSM 链常止于站场咽喉，离站台几百米（密云北离链端 831 m），
    # 不补的话终点站会因「离轨太远」丢掉 span。只挪链的首末点，不动中间线位。
    line_stations = {nm for d in dirs for nm in d["names"]}
    for tk in tracks:
        path = tk["path"]
        changed = False
        for idx in (0, len(path) - 1):
            pt = path[idx]
            best = None
            for nm in line_stations:
                c = stations.get(nm)
                if not c:
                    continue
                dd = hav_m(pt[0], pt[1], c[0], c[1])
                if dd <= 1200 and (best is None or dd < best[0]):
                    best = (dd, c)
            if best:
                path[idx] = best[1]
                changed = True
        if changed and "_cd" in tk:
            tk["_cd"] = cumdist(path)

    # 4. 每个方向：给每个站找一条轨道 + 里程
    spans = []
    used_tracks = set()
    dir_report = []
    for d in dirs:
        names = d["names"]
        # 未来方向只有在 OSM 里找到实体线位（施工 way）时才出 spans；
        # 没有实体轨道的规划方向继续跳过，免得区间高亮画到主线上。
        # 有实体 relation 的线（京雄快线在建但已入 OSM）即使未来方向也出 spans；
        # 只有「纯规划、OSM 无实体轨道」的方向才跳过。
        if d.get("future") and not has_future_track and not rels:
            dir_report.append((d.get("id"), None, 0, 0.0, "规划方向，OSM 无实体轨道"))
            continue
        # 借来的线位只服务未来方向；现在运营的方向不能拿别人的轨道做候选。
        cand_tracks = tracks if d.get("future") else [t for t in tracks if not t.get("_borrowed")]
        # 4a. 逐站找最佳轨道（覆盖率最高、垂距最小）
        per_station = []
        for nm in names:
            st = stations.get(nm)
            a = anchors.get(nm)
            cands = []
            for tk in cand_tracks:
                r = _stations_on_track(tk, nm, a[:2] if a else None, st, loose.get(nm))
                if r is None:
                    continue
                km, off, vi, t, _ = r
                cands.append((off, tk["id"], km, vi))
            if not cands:
                per_station.append(None)
                continue
            cands.sort(key=lambda c: c[0])
            per_station.append(cands)
        # 4b. 站落在轨道上（垂距 ≤ 阈值）才算数。
        #     未来线只有规划站坐标（OSM 没有 stop），施工线位与规划站常差几百米，
        #     阈值放宽到 1.5 km；运营线仍是 350 m。
        off_limit = 1.5 * 1000 if d.get("future") else MAX_OFFSET_KM * 1000
        # 有施工线位的线（延伸段/规划线）：规划站坐标本身就是近似值，
        # 施工线位与站坐标差几百米是常态（13 号线芳乐路 471 m），放宽到 1.5 km。
        if has_future_track:
            off_limit = max(off_limit, 1.5 * 1000)
        if line_id in EXTRA_REL_LINE:
            # 这两条线 OSM 里只有线位，站点坐标是规划/近似值，放宽到 6 km
            off_limit = 6000.0
        ok = [c[0] is not None and c[0][0] <= off_limit for c in per_station]
        if not any(ok):
            # relation 只有几何、没有 stop 名字时，退化为按 App 站坐标投影
            ok = [True] * len(names)
        # 4c. 逐**站对**出 span：一条线可能有多条轨道（支线 / Y 形分叉 / 上下行分离），
        #     相邻两站必须落在**同一条**轨道上才算一段，换轨处留白。
        #     旧做法是「连续站段挑一条轨道覆盖整段」——S2 线这种 Y 形线
        #     （南口→沙城 / 南口→延庆）没有任何一条轨道能覆盖「延庆→康庄→沙城」，
        #     整段会被丢掉，于是整条线出不了 spans。
        # 环线方向的站表是「开到最后一站」，不会把起点再写一遍；闭合段
        # （末站→首站）以前不生成 span，渲染时只能用直线补，和真实轨道围出
        # 一个小环（2 号线 车公庄→西直门 就是这么来的）。这里补上闭合站对。
        pair_idx = [(i, i + 1) for i in range(len(names) - 1)]
        if d.get("loop") and len(names) >= 3:
            pair_idx.append((len(names) - 1, 0))
        total_pairs = len(pair_idx)
        covered = 0
        for i, j in pair_idx:
            if not (ok[i] and ok[j]):
                continue
            best = None
            for tk in cand_tracks:
                a1, a2 = anchors.get(names[i]), anchors.get(names[j])
                r1 = _stations_on_track(tk, names[i], a1[:2] if a1 else None,
                                        stations.get(names[i]), loose.get(names[i]))
                r2 = _stations_on_track(tk, names[j], a2[:2] if a2 else None,
                                        stations.get(names[j]), loose.get(names[j]))
                if r1 is None or r2 is None:
                    continue
                if r1[1] > off_limit or r2[1] > off_limit:
                    continue
                if abs(r2[0] - r1[0]) < 0.005:
                    continue
                score = -(r1[1] + r2[1])
                if best is None or score > best[0]:
                    best = (score, tk, r1[0], r2[0])
            if best is None:
                continue
            _, tk, k1, k2 = best
            used_tracks.add(tk["id"])
            covered += 1
            spans.append({"track": tk["id"], "from": names[i], "to": names[j],
                          "from_km": round(k1, 4), "to_km": round(k2, 4),
                          "_i1": _vertex_at(tk, k1), "_i2": _vertex_at(tk, k2)})
        dir_report.append((d.get("id"), None, covered, 0.0,
                           "" if covered == total_pairs else "覆盖 %d/%d 段" % (covered, total_pairs)))

    if not spans:
        return None

    # 5. **不再把轨道顶点吸到站坐标上**：站坐标偏 100~400 m 时，吸附会在站前
    #    拉出一个尖角/回头弯。改成反向的：把「本线在站台上的实际位置」算成
    #    轨道上对应里程的点，写进 stations[].platform_coords，渲染时站点落到
    #    线上、轨道保持原样。
    platform = {}
    for sp in spans:
        tk = next(t for t in tracks if t["id"] == sp["track"])
        for key, km in (("from", sp["from_km"]), ("to", sp["to_km"])):
            nm = sp[key]
            if not nm:
                continue
            lon, lat = _point_at_km(tk["path"], tk["_cd"], km)
            platform[nm] = (lon, lat)

    out_tracks = []
    for tk in tracks:
        if tk["id"] not in used_tracks:
            continue
        out_tracks.append({"id": tk["id"],
                           "path": [[round(p[0], 6), round(p[1], 6)] for p in tk["path"]],
                           "length_km": round(cumdist(tk["path"])[-1], 3)})
    out_spans = [{k: v for k, v in sp.items() if not k.startswith("_")} for sp in spans]

    # 6. 站坐标修正建议
    fixes = {}
    for nm, (lon, lat, src) in anchors.items():
        st = stations.get(nm)
        if not st:
            continue
        dist = hav_m(st[0], st[1], lon, lat)
        if dist >= 20:
            fixes[nm] = {"old": [round(st[0], 6), round(st[1], 6)],
                         "new": [round(lon, 6), round(lat, 6)],
                         "dist_m": round(dist, 1), "src": src}

    # 7. 本线平台坐标：与站点原坐标差 >20 m 才有必要写
    platform_out = []
    for nm, (lon, lat) in platform.items():
        st = stations.get(nm)
        if not st:
            continue
        if hav_m(st[0], st[1], lon, lat) <= 20:
            continue
        platform_out.append({"station": nm, "line": line_id,
                             "lon": round(lon, 6), "lat": round(lat, 6)})

    return {"tracks": out_tracks, "spans": out_spans,
            "_fixes": fixes, "_dirs": dir_report, "_rejected": rejected,
            "_platform": platform_out}


def _point_at_km(path, cd, km):
    """折线上里程 km 处的经纬度（线性插值）。"""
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


def _vertex_at(tk, km):
    """里程 → 最近顶点索引。"""
    cd = tk["_cd"]
    bi, bd = 0, 1e18
    for i, c in enumerate(cd):
        d = abs(c - km)
        if d < bd:
            bd, bi = d, i
    return bi


def apply_platform_coords(app, platform_all, station_lines, stations_old):
    """把本线平台坐标写进 `stations[].platform_coords`，并让单线站的坐标落线。

    **不要写进 `stations[].lines[]`**：MetroGraph 只要有 lines 条目就不再走
    「按方向站点表补全」的兜底，一条 StationLine 只能带一组 start/end，
    反向方向的换乘边会丢。平台坐标只是渲染用，放独立字段最安全。

    多线共站（西直门这类）只写平台坐标，主坐标不动——每条线在各平台显示
    自己的点；只属于一条线的站（新线的新站、市郊独有站）直接把 `lon/lat`
    挪到轨道上，免得站点标记离线路几百米。
    """
    by_name = {s["name"]: s for s in app.get("stations") or []}
    n_plat = n_move = 0
    for nm, per_line in platform_all.items():
        st = by_name.get(nm)
        if not st:
            continue
        coords = st.setdefault("platform_coords", {})
        for lid, (lon, lat) in per_line.items():
            coords[lid] = [round(lon, 6), round(lat, 6)]
            n_plat += 1
        pts = list(per_line.values())
        if len(station_lines.get(nm, ())) != 1 or not pts:
            continue
        avg = (sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts))
        old = stations_old.get(nm)
        if not old:
            continue
        d = hav_m(old[0], old[1], avg[0], avg[1])
        if 25 <= d <= 1500:
            st["lon"], st["lat"] = round(avg[0], 6), round(avg[1], 6)
            stations_old[nm] = (st["lon"], st["lat"])
            n_move += 1
    return n_plat, n_move


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser(description="从 OSM 生成 App 的线级轨道图")
    ap.add_argument("--city", required=True)
    ap.add_argument("--lines", nargs="*", help="只处理这些线 id")
    ap.add_argument("--apply", action="store_true", help="真正写回 App JSON")
    ap.add_argument("--dry", action="store_true", help="只统计不写")
    ap.add_argument("--list", action="store_true", help="列出匹配情况")
    ap.add_argument("--eps", type=float, default=RDP_EPS_M)
    ap.add_argument("--chaikin", type=int, default=CHAIKIN)
    ap.add_argument("--fix-stations", action="store_true",
                    help="同时把 stations[].lon/lat 修正到 OSM 锚点")
    ap.add_argument("--report", help="把详细报告写成 JSON")
    ap.add_argument("--osm", help="改用指定的 OSM 导出文件（默认用内置的 G:/北京地铁.json）")
    args = ap.parse_args()

    app_path = os.path.join(APP_DIR, "%s地铁.json" % args.city)
    osm_path = args.osm or OSM_FILE[args.city]
    app = json.load(open(app_path, encoding="utf-8"))
    ways, way_by_id, osm_stations, osm_rels = load_osm(osm_path)
    construction = load_construction_ways(osm_path)
    grid = build_station_grid(osm_stations)

    # 只保留本市 network 的 relation。
    # 注意：**network 为空的也要收**（亦庄T1、京雄 R1 这类没有 network 标签），
    # 以前靠「名字以城市开头」兜底，结果「有轨电车 亦庄T1线」被漏掉。
    prefixes = NET[args.city]
    rels = []
    skip = SKIP_RELS.get(args.city, set())
    for r in osm_rels:
        if r["id"] in skip:
            continue
        t = r.get("tags") or {}
        net = t.get("network") or ""
        route = t.get("route")
        if any(net.startswith(p) for p in prefixes) or \
                (not net and route in URBAN) or \
                (not net and (t.get("name") or "").startswith(args.city)) or \
                (t.get("name") in EXTRA_REL_NAMES):
            rels.append(r)

    stations = {s["name"]: (s["lon"], s["lat"]) for s in app["stations"]}
    # App 站坐标兜底索引：OSM 导出缺带名车站要素时，用它给 stop 成员命名
    # （只取名字，坐标仍用 OSM stop，见 relation_stops）。
    app_grid = build_station_grid({s["name"]: [(s["lon"], s["lat"])]
                                   for s in app["stations"]})
    # 每个站被哪些线服务（含未来方向），用来判断「能不能把站坐标直接挪到线上」：
    # 只有该站只属于一条线时才挪；多线共站必须保留原坐标，靠 platform_coord 区分。
    station_lines = defaultdict(set)
    for _lid, _ln in app["lines"].items():
        for _d in _ln.get("direction") or []:
            for _s in _d.get("station") or []:
                station_lines[_s["name"]].add(_lid)
    stops_cache = {}
    todo = args.lines or list(app["lines"].keys())

    print("%s：App %d 线，OSM %d relation" % (args.city, len(app["lines"]), len(rels)))
    ok = fail = 0
    report = {"city": args.city, "lines": {}, "station_fixes": {}}
    platform_all = defaultdict(dict)   # station -> {lineId: (lon,lat)}
    for lid in todo:
        ln = app["lines"].get(lid)
        if not ln:
            continue
        if lid in SKIP_LINES.get(args.city, ()):
            print("  %-14s 城际/市郊走 waypoints，不建 geometry" % (ln.get("name") or lid))
            continue
        dirs = []
        for d in ln.get("direction") or []:
            dirs.append({"id": d.get("id"), "future": bool(d.get("is_future")),
                         "loop": bool(d.get("is_loop")),
                         "names": [s["name"] for s in d.get("station") or []]})
        scored = match_relations(ln, dirs, rels, stops_cache, grid, app_grid=app_grid)
        # 未来线在 OSM 里没有 route relation，但有带线路名的 railway=construction way
        extra = construction_chains(construction, CONSTRUCTION_ALIASES.get(lid, []),
                                    closed_loop=any(d.get("loop") for d in dirs))
        if not scored and not extra and lid not in EXTRA_REL_LINE:
            print("  %-14s 无匹配" % (ln.get("name") or lid))
            fail += 1
            continue
        if scored:
            top = scored[0]
            used = [s for s in scored if s[1] >= top[1] - 0.15]
            # 按**方向**再各自匹配一次：一条 App 线可能有支线方向
            # （1 号线八通支线、13 号线西二环支线），只靠整条线匹配会把它塞到主线上，
            # 表现为该方向平均垂距上千米。线级轨道图本来就该有多条轨道。
            rel_objs = {s[3]["id"]: s[3] for s in used}
            for d in dirs:
                sd = match_relations(ln, [d], rels, stops_cache, grid, min_f1=0.32,
                                     app_grid=app_grid)
                if sd:
                    r = sd[0][3]
                    if r["id"] not in rel_objs:
                        rel_objs[r["id"]] = r
            rel_list = list(rel_objs.values())
            rel_ids = list(rel_objs.keys())
        else:
            rel_list, rel_ids = [], []
        if not scored and lid in EXTRA_REL_LINE:
            want = EXTRA_REL_LINE[lid]
            cand = [r for r in rels if (r.get("tags") or {}).get("name") == want]
            if cand:
                rel_list, rel_ids = cand, [r["id"] for r in cand]
        # 借别的线的实测线位（只给未来方向）：新 18 借老 13、新 13 借 18 一期；
        # 车公庄—西直门这段谁都没有，用一条短接线补上。
        borrowed = []
        borrowed_rels = []
        if BORROW_RELATIONS.get(lid):
            borrowed += chains_from_relations(BORROW_RELATIONS[lid], rels, ways, way_by_id)
            ids = set(BORROW_RELATIONS[lid])
            borrowed_rels = [r for r in rels if r["id"] in ids]
        for a, b in FUTURE_CONNECTORS.get(lid, []):
            ca, cb = stations.get(a), stations.get(b)
            if not (ca and cb):
                continue
            # 接线终点必须和后续 span 的锚点用**同一个坐标**：span 用 OSM 的 stop
            # 坐标（西直门在 13 号线上偏 240 m），接线如果用 App 站坐标，投影出来
            # 会差 100 多米，两段在站台处对不上，拼出一个小环。
            target = cb
            for r in borrowed_rels:
                if r["id"] not in stops_cache:
                    stops_cache[r["id"]] = relation_stops(r, grid, app_grid)
                hit = next((s for s in stops_cache[r["id"]] if s[0] == b), None)
                if hit:
                    target = (hit[1], hit[2])
                    break
            end = target
            best = None
            for ch in borrowed:
                cd = cumdist(ch)
                km, off, i, t = project(ch, cd, target[0], target[1])
                if off <= 600 and (best is None or off < best[0]):
                    best = (off, _point_at_km(ch, cd, km))
            if best:
                end = best[1]
            borrowed.append([ca, end])
        g = build_line_geometry(ln, dirs, rel_list, ways, way_by_id,
                                stations, stops_cache, grid, args.eps, args.chaikin,
                                extra_chains=extra, borrowed_chains=borrowed,
                                line_id=lid)
        if not g:
            print("  %-14s 匹配 rel %s 但没建出轨道" % (ln.get("name") or lid, rel_ids))
            fail += 1
            continue
        fixes = g.pop("_fixes")
        dirs_rep = g.pop("_dirs")
        rejected = g.pop("_rejected")
        plat = g.pop("_platform", [])
        for item in plat:
            platform_all[item["station"]][item["line"]] = (item["lon"], item["lat"])
        # 只有施工线位的规划线：OSM 里常常只有一小段碎片（M101 只有 1.6 km / 3 段），
        # 写进去会在地图上画出一条断线，宁可跳过并如实报告。
        if not rel_ids:
            total_pairs = sum(max(1, len(d["names"]) - 1) for d in dirs)
            covered = sum(r[2] for r in dirs_rep)
            if covered < total_pairs * 0.5:
                print("  %-14s 施工线位只覆盖 %d/%d 段，跳过（OSM 里只有碎片）"
                      % (ln.get("name") or lid, covered, total_pairs))
                fail += 1
                continue
        npts = sum(len(t["path"]) for t in g["tracks"])
        src = ("rel " + ",".join(str(x) for x in rel_ids)) if rel_ids else "施工线位"
        print("  %-14s %-20s 轨道 %d 条 / %d 点 / %.1f km / spans %d%s" % (
            ln.get("name") or lid, src,
            len(g["tracks"]), npts, sum(t["length_km"] for t in g["tracks"]), len(g["spans"]),
            ("  站修正 %d" % len(fixes)) if fixes else ""))
        for did, tid, nst, avg_off, note in dirs_rep:
            if tid:
                print("        %-8s → %s  %d 站%s" % (did, tid, nst, ("  " + note) if note else ""))
            elif note:
                print("        %-8s  %s" % (did, note))
        for nm, fx in fixes.items():
            report["station_fixes"].setdefault(nm, fx)
        for nm, dist in rejected.items():
            report.setdefault("rejected_anchors", {}).setdefault(nm, dist)
        report["lines"][lid] = {"name": ln.get("name"), "rels": rel_ids,
                                "tracks": [(t["id"], len(t["path"]), t["length_km"]) for t in g["tracks"]],
                                "spans": len(g["spans"]), "fixes": fixes}
        ok += 1
        if args.apply:
            # 兼容旧字段：S2/怀密/通密三线原来用 `geometry: "polyline"` 表示折线模式，
            # 新结构是对象，直接覆盖会把「折线」这个语义丢掉（城际跨度大，改回
            # Hermite 会被甩出弯）。转存成 geometry.polyline = true。
            old_geom = ln.get("geometry")
            if (isinstance(old_geom, str) and old_geom == "polyline") or \
                    (isinstance(old_geom, dict) and old_geom.get("polyline")):
                # 首次是字符串，之后再跑就是带 polyline 标志的对象，两种都要保住
                g["polyline"] = True
            ln["geometry"] = g
            if args.fix_stations and fixes:
                for s in app["stations"]:
                    fx = fixes.get(s["name"])
                    if fx:
                        s["lon"], s["lat"] = fx["new"][0], fx["new"][1]
        elif args.list:
            print("      tracks:", [(t["id"], len(t["path"]), t["length_km"]) for t in g["tracks"]])
            print("      spans[:4]:", g["spans"][:4])

    if args.apply:
        n_plat, n_move = apply_platform_coords(app, platform_all, station_lines, stations)
        with open(app_path, "w", encoding="utf-8", newline="\n") as fp:
            json.dump(app, fp, ensure_ascii=False, indent=1)
        print("已写回 %s（成功 %d 条，失败 %d 条%s）" % (
            app_path, ok, fail,
            "，平台坐标 %d 处 / 站坐标落线 %d 处" % (n_plat, n_move)))
        report["platform_coords"] = n_plat
        report["stations_moved"] = n_move
    else:
        print("匹配成功 %d 条，失败 %d 条（未写盘，加 --apply 生效）" % (ok, fail))

    if args.report:
        with open(args.report, "w", encoding="utf-8", newline="\n") as fp:
            json.dump(report, fp, ensure_ascii=False, indent=1)
        print("报告：%s（站坐标修正 %d 处）" % (args.report, len(report["station_fixes"])))


if __name__ == "__main__":
    sys.exit(main())
