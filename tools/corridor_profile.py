# -*- coding: utf-8 -*-
"""把「双拥街 → 黄阁坑」走廊按 OSM 节点图串成一条单调折线，按里程列沿线路口与公交站。

官方对 10 号线东延的表述是「沿龙平路敷设」，所以规划站位必然落在走廊上；
沿线公交站名（油甘埔 / 官井头 / 宏盈 / 沙岭 …）是判断村口位置最可靠的现成锚点。

用法：
    python tools/corridor_profile.py
"""

import heapq
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import osm_geom as G  # noqa: E402

CORRIDOR = {"平龙西路", "平龙东路", "平龙路", "龙平西路", "清林路", "龙平路"}
ORIGIN = (22.701151, 114.127723)          # 双拥街
END = (22.722058, 114.213283)             # 黄阁坑


def dist(p, q):
    """计算两点距离（米），经纬度按局部平面近似。"""
    dx = (p[1] - q[1]) * 111320.0 * math.cos(math.radians((p[0] + q[0]) / 2))
    dy = (p[0] - q[0]) * 110574.0
    return math.hypot(dx, dy)


def build(nodes, ways):
    """读取站点清单与 OSM 数据，构建并写出城市地图 JSON。"""
    graph = {}
    for tags, refs in ways:
        if tags.get("name") not in CORRIDOR:
            continue
        refs = [r for r in refs if r in nodes]
        for a, b in zip(refs, refs[1:]):
            w = dist(nodes[a], nodes[b])
            graph.setdefault(a, []).append((b, w))
            graph.setdefault(b, []).append((a, w))

    def nearest(pt):
        """在网格索引中查找离给定坐标最近的站点。"""
        return min(graph, key=lambda n: dist(nodes[n], pt))

    src, dst = nearest(ORIGIN), nearest(END)
    # Dijkstra
    best = {src: 0.0}
    prev = {}
    pq = [(0.0, src)]
    while pq:
        d, u = heapq.heappop(pq)
        if d > best.get(u, 1e18):
            continue
        if u == dst:
            break
        for v, w in graph.get(u, []):
            nd = d + w
            if nd < best.get(v, 1e18):
                best[v] = nd
                prev[v] = u
                heapq.heappush(pq, (nd, v))
    if dst not in best:
        raise SystemExit("走廊不连通：%s → %s" % (src, dst))
    path = [dst]
    while path[-1] != src:
        path.append(prev[path[-1]])
    path.reverse()
    return [nodes[n] for n in path]


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    nodes, ways = G.load()
    line = build(nodes, ways)
    cum = [0.0]
    for i in range(1, len(line)):
        cum.append(cum[-1] + dist(line[i - 1], line[i]))
    print("走廊 %d 点，长 %.2f km" % (len(line), cum[-1] / 1000))
    print("起 %.6f,%.6f   终 %.6f,%.6f   终点距黄阁坑 %.0f m"
          % (line[0][0], line[0][1], line[-1][0], line[-1][1], dist(line[-1], END)))

    def km_of(pt):
        """把点投影到折线上，返回里程、垂距与最近顶点。"""
        i = min(range(len(line)), key=lambda k: dist(line[k], pt))
        return cum[i], dist(line[i], pt), line[i]

    print("\n=== 沿线公交站（距走廊 120 m 内）===")
    import glob
    import xml.etree.ElementTree as ET
    stops = []
    for p in sorted(glob.glob(os.path.join(G.OSM_DIR, "*.osm"))):
        for nd in ET.parse(p).getroot().findall("node"):
            t = {x.get("k"): x.get("v") for x in nd.findall("tag")}
            if t.get("public_transport") != "platform" and t.get("highway") != "bus_stop":
                continue
            pt = (float(nd.get("lat")), float(nd.get("lon")))
            km, d, on = km_of(pt)
            if d < 120:
                stops.append((km, t.get("name", "?"), d, pt))
    for km, nm, d, pt in sorted(set(stops)):
        print("  %.2f km  %-22s 距 %.0f m  %.6f,%.6f" % (km / 1000, nm, d, pt[0], pt[1]))

    print("\n=== 沿线路口（tertiary 以上，距走廊 60 m 内）===")
    seen = set()
    for tags, refs in ways:
        nm = tags.get("name")
        if not nm or tags.get("highway") not in ("primary", "secondary", "tertiary"):
            continue
        if nm in CORRIDOR:
            continue
        pts = [nodes[r] for r in refs if r in nodes]
        if len(pts) < 2:
            continue
        for p in (pts[0], pts[-1]):
            km, d, on = km_of(p)
            if d < 60:
                key = (round(km / 100) , nm)
                if key in seen:
                    continue
                seen.add(key)
                print("  %.2f km  %-14s %.6f,%.6f" % (km / 1000, nm, on[0], on[1]))


if __name__ == "__main__":
    main()
