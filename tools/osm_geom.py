# -*- coding: utf-8 -*-
"""解析本地缓存的 OSM XML（tools/out/osm/*.osm），查地名与道路交点。

数据来源：https://api.openstreetmap.org/api/0.6/map?bbox=... （免费、无需 key）
全是 WGS-84，与线网 JSON 同坐标系。

用法：
    python tools/osm_geom.py names 宏盈 油甘埔 官井头 大运城邦 梅塘 长安汽车
    python tools/osm_geom.py roads 龙平西路 龙平东路
    python tools/osm_geom.py cross 龙平西路 宏盈路
"""

import glob
import os
import sys
import xml.etree.ElementTree as ET

OSM_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm")


def load():
    """读取本地 OSM 文件，建立节点与 way 索引。"""
    nodes, ways = {}, []
    for path in sorted(glob.glob(os.path.join(OSM_DIR, "*.osm"))):
        root = ET.parse(path).getroot()
        for nd in root.findall("node"):
            nodes[nd.get("id")] = (float(nd.get("lat")), float(nd.get("lon")))
        for wy in root.findall("way"):
            tags = {t.get("k"): t.get("v") for t in wy.findall("tag")}
            refs = [r.get("ref") for r in wy.findall("nd")]
            ways.append((tags, refs))
    return nodes, ways


def show_names(nodes, ways, keys):
    """打印命中指定名称键的节点与道路。"""
    print("=== 节点/道路命中 ===")
    hit_nodes = []
    for nid, (lat, lon) in nodes.items():
        # 节点自身标签没有解析，这里只按道路/面要素统计
        pass
    # 节点标签：重新扫一遍 node 的 tag
    for path in sorted(glob.glob(os.path.join(OSM_DIR, "*.osm"))):
        root = ET.parse(path).getroot()
        for nd in root.findall("node"):
            tags = {t.get("k"): t.get("v") for t in nd.findall("tag")}
            name = tags.get("name", "")
            if not name or not any(k in name for k in keys):
                continue
            hit_nodes.append((name, float(nd.get("lat")), float(nd.get("lon")),
                              tags.get("place") or tags.get("railway")
                              or tags.get("public_transport") or tags.get("highway")
                              or tags.get("amenity") or tags.get("landuse") or ""))
    for row in sorted(set(hit_nodes)):
        print("  N %-22s %-14s (%.6f, %.6f)" % (row[0], row[3], row[1], row[2]))

    print("--- 道路 ---")
    for tags, refs in ways:
        name = tags.get("name", "")
        if not name or not any(k in name for k in keys):
            continue
        pts = [nodes[r] for r in refs if r in nodes]
        if len(pts) < 2:
            continue
        lats = [p[0] for p in pts]
        lons = [p[1] for p in pts]
        print("  W %-16s %-10s pts=%-4d lat %.5f~%.5f lon %.5f~%.5f" % (
            name, tags.get("highway") or tags.get("railway") or "?", len(pts),
            min(lats), max(lats), min(lons), max(lons)))


def lines_of(ways, nodes, key):
    """按名称键筛选线路要素并返回坐标序列。"""
    out = []
    for tags, refs in ways:
        if key not in tags.get("name", ""):
            continue
        pts = [nodes[r] for r in refs if r in nodes]
        if len(pts) >= 2:
            out.append((tags.get("name"), tags.get("highway") or tags.get("railway"), pts))
    return out


def seg_cross(p1, p2, p3, p4):
    """两条线段交点（经纬度当平面算，小范围足够）。"""
    x1, y1, x2, y2 = p1[1], p1[0], p2[1], p2[0]
    x3, y3, x4, y4 = p3[1], p3[0], p4[1], p4[0]
    d = (x2 - x1) * (y4 - y3) - (y2 - y1) * (x4 - x3)
    if abs(d) < 1e-12:
        return None
    t = ((x3 - x1) * (y4 - y3) - (y3 - y1) * (x4 - x3)) / d
    u = ((x3 - x1) * (y2 - y1) - (y3 - y1) * (x2 - x1)) / d
    if -0.001 <= t <= 1.001 and -0.001 <= u <= 1.001:
        return (y1 + t * (y2 - y1), x1 + t * (x2 - x1))
    return None


def cross(ways, nodes, key_a, key_b):
    """输出两组线路要素的交叉点，用于发现共线或错配。"""
    A, B = lines_of(ways, nodes, key_a), lines_of(ways, nodes, key_b)
    print("=== %s × %s ===  A 段数 %d / B 段数 %d" % (key_a, key_b, len(A), len(B)))
    hits = []
    for na, ka, pa in A:
        for nb, kb, pb in B:
            for i in range(len(pa) - 1):
                for j in range(len(pb) - 1):
                    p = seg_cross(pa[i], pa[i + 1], pb[j], pb[j + 1])
                    if p:
                        hits.append((p[0], p[1], na, nb))
    for lat, lon, na, nb in sorted(set(hits)):
        print("  交点 (%.6f, %.6f)  %s × %s" % (lat, lon, na, nb))
    if not hits:
        print("  无交点")
    return hits


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "names"
    nodes, ways = load()
    print("节点 %d / 道路 %d" % (len(nodes), sum(1 for _, r in ways
                                                if len([x for x in r if x in nodes]) >= 2)))
    if cmd == "names":
        show_names(nodes, ways, sys.argv[2:])
    elif cmd == "roads":
        show_names(nodes, ways, sys.argv[2:])
    elif cmd == "cross":
        cross(ways, nodes, sys.argv[2], sys.argv[3])
