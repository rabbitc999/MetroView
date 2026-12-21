# -*- coding: utf-8 -*-
"""把「只有 relation 骨架」的 OSM 导出补齐成可用的完整文件。

G:/ 下有几份 Overpass 导出只带了 relation 骨架：成员 id 都在，但节点/way 的
坐标和几何一个都没下发（郑州缺 411 个 stop、119 条 way；天津 28 条 relation
的所有成员都缺）。这种文件拿来算轨道几何和站坐标是没法用的。

这个工具做两件事，然后把结果合并成一份新文件：

1. 按 relation id 重抓 `out geom` —— 成员几何内联回来，way 不用单独抓；
2. 按 bbox 抓一遍带名的车站节点（郑州/天津的 `role=stop` 节点**全都没有 name**，
   站名只能从 `railway=station` / `public_transport=station` 的命名节点上取）。

用法：
    python tools/osm_refetch.py "G:/天津地铁.json" "G:/天津地铁_geom_full.json"
    python tools/osm_refetch.py "G:/天津地铁.json" "G:/天津地铁_geom_full.json" \
        --bbox 38.5,116.7,40.3,118.1
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.parse
import urllib.request

UA = {"User-Agent": "MetroAndroid/1.0"}
ENDPOINTS = [
    "https://overpass-api.de/api/interpreter",
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
]
# 说明：de 主站高峰常返 502（网关超时），kumi / private.coffee 限流时会返回
# HTML 错误页（JSONDecodeError）。`osm.ch` 的库很旧（大片区域零结果），不要用。
# 实测能干活的是 de（闲时）与 mail.ru（慢但稳）。
ROUTES = ("subway", "monorail", "light_rail", "tram")


def query(body: str, tries: int = 2):
    """依次试多个端点；**同一端点失败会重试**（502 多为瞬时网关超时）。"""
    last = None
    for ep in ENDPOINTS:
        for k in range(tries):
            try:
                t0 = time.time()
                req = urllib.request.Request(
                    ep, data=urllib.parse.urlencode({"data": body}).encode(), headers=UA)
                raw = urllib.request.urlopen(req, timeout=300).read()
                j = json.loads(raw)
                print("  %s → %d 要素 / %.0f KB / %.1fs"
                      % (ep, len(j.get("elements", [])), len(raw) / 1024, time.time() - t0))
                return j
            except Exception as exc:                            # noqa: BLE001
                last = exc
                print("  失败 %s(%d/%d)：%s %s"
                      % (ep, k + 1, tries, type(exc).__name__, str(exc)[:100]),
                      file=sys.stderr)
                time.sleep(2.0)
    raise SystemExit("Overpass 全部失败：%s" % last)


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dest")
    ap.add_argument("--bbox", help="抓带名站节点的范围 lat_min,lon_min,lat_max,lon_max")
    ap.add_argument("--cache", help="逐条重抓时的缓存目录（重跑可续）")
    ap.add_argument("--tile", type=int, default=2,
                    help="bbox 切成 n×n 网格逐块抓站节点（大框整查会超时）")
    ap.add_argument("--batch", type=int, default=6,
                    help="每次请求的 relation 条数（一次性要 20+ 条带几何的 relation "
                         "会被 Overpass 判超时返回 502）")
    args = ap.parse_args()

    d = json.load(open(args.src, encoding="utf-8"))
    rels = [e for e in d["elements"]
            if e.get("type") == "relation"
            and (e.get("tags") or {}).get("route") in ROUTES]
    ids = [r["id"] for r in rels]
    print("源文件：%d 条 relation（%s）" % (len(ids), args.src))

    elements = []
    n_batch = (len(ids) + args.batch - 1) // args.batch
    for i in range(0, len(ids), args.batch):
        chunk = ids[i:i + args.batch]
        body = ("[out:json][timeout:180];\n(\n"
                + "\n".join("  relation(%d);" % x for x in chunk)
                + "\n);\nout geom;")
        print("  批次 %d/%d（%d 条）" % (i // args.batch + 1, n_batch, len(chunk)))
        try:
            elements.extend(query(body, tries=3)["elements"])
        except SystemExit:
            # 整批被 Overpass 判超时（502）时退化为**逐条**抓 —— 单条 relation
            # 带几何只有几十 KB，基本不会再超时；抓到的逐条缓存在 `--cache` 目录，
            # 下次重跑能直接续上。
            print("  批次失败，改为逐条重抓", file=sys.stderr)
            for rid in chunk:
                p = os.path.join(args.cache, "%d.json" % rid) if args.cache else None
                if p and os.path.exists(p):
                    elements.extend(json.load(open(p, encoding="utf-8"))["elements"])
                    print("  缓存命中 %d" % rid)
                    continue
                j = query("[out:json][timeout:120];relation(%d);out geom;" % rid, tries=5)
                elements.extend(j["elements"])
                if p:
                    os.makedirs(args.cache, exist_ok=True)
                    json.dump(j, open(p, "w", encoding="utf-8"))
        time.sleep(1.0)
    geo = {"elements": elements}

    # 核对：成员里有没有几何
    got = {}
    for r in geo["elements"]:
        if r.get("type") != "relation":
            continue
        n_way = n_node = g_way = 0
        for m in r.get("members", []):
            if m["type"] == "way":
                n_way += 1
                if m.get("geometry"):
                    g_way += 1
            elif m["type"] == "node" and "lat" in m:
                n_node += 1
        got[r["id"]] = (n_node, g_way, n_way)
    print("  成员齐全度：%d 条有几何 / %d 条请求" % (
        sum(1 for v in got.values() if v[1] or v[0]), len(ids)))

    elements = list(geo["elements"])
    if args.bbox:
        bb = [float(x) for x in args.bbox.split(",")]
        # bbox 按 `--tile` 切成网格逐块抓：市中心一个 0.8°×1.0° 的框里
        # `railway=stop` + `subway=yes` 能捞出上千个节点，整框一次查会超时。
        n = max(1, args.tile)
        dlat = (bb[2] - bb[0]) / n
        dlon = (bb[3] - bb[1]) / n
        n_node = 0
        for i in range(n):
            for j in range(n):
                la0, la1 = bb[0] + i * dlat, bb[0] + (i + 1) * dlat
                lo0, lo1 = bb[1] + j * dlon, bb[1] + (j + 1) * dlon
                q = ("[out:json][timeout:180];\n(\n"
                     '  node["railway"="station"]["station"="subway"](%f,%f,%f,%f);\n'
                     '  node["public_transport"="station"]["subway"="yes"](%f,%f,%f,%f);\n'
                     '  node["railway"="stop"]["subway"="yes"](%f,%f,%f,%f);\n'
                     ");\nout body;" % (la0, lo0, la1, lo1,
                                        la0, lo0, la1, lo1,
                                        la0, lo0, la1, lo1))
                st = query(q, tries=3)
                elements.extend(st["elements"])
                n_node += len(st["elements"])
                time.sleep(1.0)
        print("  带名车站节点 %d 个（%dx%d 网格）" % (n_node, n, n))

    out = {"version": 0.6, "generator": "osm_refetch(%s)" % args.src,
           "elements": elements}
    json.dump(out, open(args.dest, "w", encoding="utf-8"), ensure_ascii=False)
    n_rel = sum(1 for e in elements if e["type"] == "relation")
    n_node = sum(1 for e in elements if e["type"] == "node")
    print("写出 %s：%d relation / %d node" % (args.dest, n_rel, n_node))


if __name__ == "__main__":
    main()
