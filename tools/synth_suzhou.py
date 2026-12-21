# -*- coding: utf-8 -*-
"""给「OSM relation 比官方线短/长」的线路合成一条完整 relation。

苏州有三条线在 OSM 里和官方口径对不上，根源都是**贯通运营把两条线写进了一个
relation**，或者反过来只写了半条：

| 线 | 高德/官方 | OSM relation | 症结 |
|:--|:--|:--|:--|
| 3 号线 | 唯亭 ↔ 苏州新区火车站 37 站 | 葑亭大道 → 苏州新区火车站 35 站 | 东延段（戈巷街、唯亭）没写进 3 号线 relation，但 11 号线 relation 里**穿过**这段 |
| 7 号线 | 常楼 ↔ 木里 28 站 | 常楼 → 红庄 19 站 | 红庄—木里 走的是 4 号线**支线**的走廊，7 号线自己的 relation 只到红庄 |
| 11 号线 | 唯亭 ↔ 花桥 28 站 | 花桥 → 横山 **52 站** | 11 号线 relation 一路贯通到 3 号线的横山，多出 24 站 |

做法：从若干源 relation 里各截一段折线，拼成一条**新的 relation**，
成员 = 折线 way（带内联 geometry）+ 按高德站序摆好的 stop 节点。
`tools/osm_tracks.py` 认 relation 只看「ref + stop 站数差」，合成后站数完全吻合，
自然会选中它，不用改任何既有逻辑。

用法：
    python tools/synth_suzhou.py
"""

from __future__ import annotations

import json
import math
import re

OSM = "G:/苏州地铁_geom_full.json"
CACHE = "tools/suzhou_gaode_stations.json"
FAKE_REL = 7000000001
FAKE_WAY = 9000000001
FAKE_NODE = 8000000001
# **不要用 id 区间判断「合成元素」**：真实 OSM 节点 id 已经到 120 亿，
# 比任何手写阈值都大，按 `id >= FAKE_NODE` 过滤会把真实车站节点成片删掉。
# 合成元素统一打 `synth=suzhou` 标签，按标签清理。
SYNTH_TAG = {"synth": "suzhou"}

# (App ref, 合成名, [(源 relation, 起点站, 终点站), ...], 站表来源)
#   站点为 None 表示整条源 relation 都用；
#   站表来源 `("gaode", 线名)` 取高德全表，`("gaode", 线名, 起始下标)` 取切片。
SPEC = [
    ("3", "苏州轨道交通3号线(合成：唯亭 ↔ 苏州新区火车站)",
     [(10488910, None, None), (16097172, "葑亭大道", "唯亭")], ("gaode", "3号线")),
    # 4 号线支线：高德没有单独的线路卡片，站表就是 7 号线「红庄」及其以南那 8 站
    # （红庄 + 蠡墅 … 木里），几何来自 4 号线「龙道浜 → 木里」这条含支线的 relation。
    ("4", "苏州轨道交通4号线支线(合成：红庄 ↔ 木里)",
     [(8439221, "红庄", "木里")], ("gaode", "7号线", 20)),
    # 6 号线贯通段：OSM 拆成「苏州新区火车站 → 南斜步（28 站）」与
    # 「南斜步 → 桑田岛（3 站）」两条 relation，拼起来正好 30 站。
    # 第二段整个取用（它本身就是南斜步—桑田岛），不按站名切片 ——
    # 「南斜步」在 OSM 里没有具名节点，切片锚点会取不到坐标。
    ("6", "苏州轨道交通6号线(合成：苏州新区火车站 ↔ 桑田岛)",
     [(17876036, None, None), (18320304, None, None)], ("gaode", "6号线")),
    ("7", "苏州轨道交通7号线(合成：常楼 ↔ 木里)",
     [(18356558, None, None), (8439221, "红庄", "木里")], ("gaode", "7号线")),
    ("11", "苏州轨道交通11号线(合成：唯亭 ↔ 花桥)",
     [(16097172, "唯亭", "花桥")], ("gaode", "11号线")),
]


def clean(s):
    """规范化站名：去掉括号补充说明与首尾空白。"""
    return re.sub(r"[（(].*?[）)]", "", s or "").strip()


def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    lon1, lat1, lon2, lat2 = map(math.radians, [a[0], a[1], b[0], b[1]])
    h = math.sin((lat2 - lat1) / 2) ** 2 + \
        math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 2 * 6371008.8 * math.asin(min(1.0, math.sqrt(h)))


def rel_polyline(rel):
    """按成员顺序拼 way 几何，自动纠正方向（与 osm_tracks.stitch_ordered 同义）。"""
    pts = []
    for m in rel.get("members", []):
        if m.get("type") != "way" or not m.get("geometry"):
            continue
        w = [(g["lon"], g["lat"]) for g in m["geometry"]]
        if not w:
            continue
        if not pts:
            pts = list(w)
            continue
        d_fwd = hav(pts[-1], w[0])
        d_rev = hav(pts[-1], w[-1])
        pts.extend(w if d_fwd <= d_rev else w[::-1])
    out = [pts[0]]
    for p in pts[1:]:
        if hav(out[-1], p) > 0.5:
            out.append(p)
    return out


def cum(path):
    """计算折线上各顶点的累计里程。"""
    cd = [0.0]
    for i in range(1, len(path)):
        cd.append(cd[-1] + hav(path[i - 1], path[i]))
    return cd


def project(path, cd, pt):
    """返回 (沿线里程, 垂距米, 点)。"""
    best = (1e18, 0.0, None)
    kx = 111320.0 * math.cos(math.radians(pt[1]))
    ky = 110540.0
    tx, ty = pt[0] * kx, pt[1] * ky
    for i in range(len(path) - 1):
        px, py = path[i][0] * kx, path[i][1] * ky
        qx, qy = path[i + 1][0] * kx, path[i + 1][1] * ky
        dx, dy = qx - px, qy - py
        L2 = dx * dx + dy * dy
        t = 0.0 if L2 < 1e-9 else max(0.0, min(1.0, ((tx - px) * dx + (ty - py) * dy) / L2))
        dd = math.hypot(px + t * dx - tx, py + t * dy - ty)
        if dd < best[0]:
            best = (dd, cd[i] + t * (cd[i + 1] - cd[i]),
                    (path[i][0] + t * (path[i + 1][0] - path[i][0]),
                     path[i][1] + t * (path[i + 1][1] - path[i][1])))
    return best[1], best[0], best[2]


def slice_path(path, cd, k1, k2):
    """按里程截取 k1→k2 的子折线（k2 < k1 时自动反向）。"""
    rev = k2 < k1
    a, b = (k2, k1) if rev else (k1, k2)
    out = []
    for i, k in enumerate(cd):
        if a <= k <= b:
            out.append(path[i])
    def at(k):
        """在线上按里程定位并返回插值后的坐标。"""
        for i in range(len(cd) - 1):
            if cd[i] <= k <= cd[i + 1]:
                seg = cd[i + 1] - cd[i]
                t = 0.0 if seg <= 0 else (k - cd[i]) / seg
                return (path[i][0] + t * (path[i + 1][0] - path[i][0]),
                        path[i][1] + t * (path[i + 1][1] - path[i][1]))
        return path[-1]
    out = [at(a)] + out + [at(b)]
    ded = [out[0]]
    for p in out[1:]:
        if hav(ded[-1], p) > 0.3:
            ded.append(p)
    return ded[::-1] if rev else ded


def point_at(path, cd, km):
    """折线上里程 km 处的点（线性插值）。"""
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


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    d = json.load(open(OSM, encoding="utf-8"))
    rels = {e["id"]: e for e in d["elements"] if e.get("type") == "relation"}
    coord = {}
    for e in d["elements"]:
        if e.get("type") == "node" and e.get("lat") is not None:
            nm = (e.get("tags") or {}).get("name")
            if nm:
                coord.setdefault(clean(nm), []).append((e["lon"], e["lat"]))
    coord = {k: (sorted(p[0] for p in v)[len(v) // 2], sorted(p[1] for p in v)[len(v) // 2])
             for k, v in coord.items()}
    gaode = json.load(open(CACHE, encoding="utf-8"))

    elements = [e for e in d["elements"]
                if (e.get("tags") or {}).get("synth") != "suzhou"]
    made = 0
    made_nodes = 0
    for ref, name, parts, src in SPEC:
        stations = [clean(x) for x in gaode[src[1]]]
        if len(src) > 2:
            stations = stations[src[2]:]
        ways, total = [], 0.0
        for rid, a, b in parts:
            src = rels.get(rid)
            if src is None:
                raise SystemExit("源 relation 不存在：%s" % rid)
            path = rel_polyline(src)
            cd = cum(path)
            if a is None:
                seg = path
            else:
                k1, da, _ = project(path, cd, coord[a])
                k2, db, _ = project(path, cd, coord[b])
                if da > 400 or db > 400:
                    raise SystemExit("%s：%s 离源线 %.0fm / %s 离源线 %.0fm"
                                     % (rid, a, da, b, db))
                seg = slice_path(path, cd, k1, k2)
            total += sum(hav(seg[i], seg[i + 1]) for i in range(len(seg) - 1)) / 1000
            ways.append({"type": "way", "ref": FAKE_WAY + len(ways), "role": "",
                         "geometry": [{"lon": round(p[0], 7), "lat": round(p[1], 7)}
                                      for p in seg]})
            print("  %s号线 %s 段 %s→%s：%d 点 / %.1f km" % (
                ref, rid, a or "起点", b or "终点", len(seg),
                sum(hav(seg[i], seg[i + 1]) for i in range(len(seg) - 1)) / 1000))

        # 站表里 OSM 连节点都没有的站（7 号线「群力」）：按前后两站的里程中点
        # 投影到合成线位上，补一个**具名车站节点**。不补的话 App 侧只能线性插值，
        # 那一段区间会离轨几百米，`osm_tracks` 建不出 span。
        full, cd = [], [0.0]
        for w in ways:
            for g in w["geometry"]:
                p = (g["lon"], g["lat"])
                if full:
                    cd.append(cd[-1] + hav(full[-1], p) / 1000.0)
                full.append(p)
        known = {}
        for nm in stations:
            c = coord.get(nm)
            if c and full:
                known[nm] = project(full, cd, c)[0]
        filled = []
        for i, nm in enumerate(stations):
            if nm in coord or not full:
                continue
            pi = next((j for j in range(i - 1, -1, -1) if stations[j] in known), None)
            ni = next((j for j in range(i + 1, len(stations)) if stations[j] in known), None)
            if pi is None or ni is None:
                continue
            km = (known[stations[pi]] + known[stations[ni]]) / 2.0
            coord[nm] = point_at(full, cd, km)
            known[nm] = km
            filled.append(nm)

        stops = []
        for nm in stations:
            c = coord.get(nm)
            if c is None:
                stops.append(None)
                continue
            stops.append({"type": "node", "ref": FAKE_WAY + 1000 + len(stops), "role": "stop",
                          "lat": round(c[1], 7), "lon": round(c[0], 7)})
        n_miss = sum(1 for s in stops if s is None)
        for nm in filled:
            c = coord[nm]
            elements.append({
                "type": "node", "id": FAKE_NODE + made_nodes,
                "lat": round(c[1], 7), "lon": round(c[0], 7),
                "tags": {"name": nm, "railway": "station", "station": "subway",
                         "subway": "yes", "public_transport": "station",
                         "synth": "suzhou"},
            })
            made_nodes += 1
        members = [s for s in stops if s]
        members.extend(ways)
        # colour 沿用源 relation：`osm_tracks.match_relations` 会拿它做二次确认，
        # 缺了虽然不扣分，但同走廊的两条线（7 号线与 4 号线支线）就少一道区分。
        src_tags = (rels.get(parts[0][0]) or {}).get("tags") or {}
        tags = {"type": "route", "route": "subway", "ref": ref, "name": name,
                "network": "苏州轨道交通", "synth": "suzhou"}
        if src_tags.get("colour"):
            tags["colour"] = src_tags["colour"]
        elements.append({
            "type": "relation", "id": FAKE_REL + made,
            "tags": tags,
            "members": members,
        })
        print("  合成 rel %d：%s，%d 站（缺坐标 %d），%d 段 way，%.1f km\n"
              % (FAKE_REL + made, name, len([s for s in stops if s]), n_miss,
                 len(ways), total))
        made += 1

    out = {"version": 0.6, "generator": d.get("generator", "") + "+synth",
           "elements": elements}
    json.dump(out, open(OSM, "w", encoding="utf-8"), ensure_ascii=False)
    print("写回 %s：新增 %d 条合成 relation" % (OSM, made))


if __name__ == "__main__":
    main()
