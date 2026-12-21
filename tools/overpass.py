# -*- coding: utf-8 -*-
"""Overpass API 查询工具（免费、无 key、WGS-84）。

用途：按 bbox 拉铁路站点 / 线路 / 道路要素，给线网补坐标。

踩过的坑（务必保留这几行 header）：
  · 必须带 User-Agent，且用 GET + data=…；POST 会被 nginx 挡成 406 Not Acceptable。
  · 大 bbox 一定要 `[timeout:]` 并且分块，否则 502 / 超时。本脚本自动分块。

用法：
    python tools/overpass.py stations 23.20,113.29,23.32,113.36
    python tools/overpass.py stations 23.20,113.29,23.32,113.36 --filter '["railway"~"station|halt"]'
    python tools/overpass.py raw '[out:json];node["name"="马岗"](22.7,113.2,22.85,113.35);out center;'
    python tools/overpass.py roads 22.95,113.28,23.02,113.33 --names 群贤路 上漖
"""

import argparse
import glob
import io
import json
import math
import os
import sys
import time
import urllib.parse
import urllib.request

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_json")
ENDPOINTS = [
    # 2026-12 实测：osmf.fr 是唯一有中国数据的稳定实例（osm.ch 只有瑞士，
    # de/kumi/private.coffee 限流或超时，lz4/z/osm.jp/osm.ru 返回空）。
    "https://overpass.openstreetmap.fr/api/interpreter",
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]
UA = "MetroAndroid-data-tool/1.0 (offline metro map project)"


def query(q, tries=3):
    """GET + UA + Accept。返回 elements 列表。"""
    data = urllib.parse.urlencode({"data": q}).encode()
    last = None
    for attempt in range(tries):
        for base in ENDPOINTS:
            url = base + "?" + data.decode()
            req = urllib.request.Request(url, headers={
                "User-Agent": UA, "Accept": "application/json"})
            try:
                with urllib.request.urlopen(req, timeout=90) as fp:
                    doc = json.loads(fp.read().decode("utf-8"))
                return doc.get("elements") or []
            except Exception as exc:          # noqa: BLE001 网络问题都重试
                last = exc
                time.sleep(1.5)
    raise RuntimeError("Overpass 全部失败：%s" % last)


def tiles(bbox, step):
    """把 bbox=(s,w,n,e) 切成 step（度）见方的小块。中心城区密度高，块要小。"""
    s, w, n, e = bbox
    lat, out = s, []
    while lat < n:
        lon = w
        while lon < e:
            out.append((lat, lon, min(lat + step, n), min(lon + step, e)))
            lon += step
        lat += step
    return out


def norm(el):
    """统一成 {name, lat, lon, tags, type}。"""
    tags = el.get("tags") or {}
    lat = el.get("lat")
    lon = el.get("lon")
    if lat is None or lon is None:
        c = el.get("center") or {}
        lat, lon = c.get("lat"), c.get("lon")
    return {"name": tags.get("name") or tags.get("name:zh") or "",
            "lat": lat, "lon": lon, "type": el.get("type"), "id": el.get("id"),
            "tags": tags}


def cmd_stations(args):
    """按 bbox 分块抓取车站要素。"""
    bbox = tuple(float(x) for x in args.bbox.split(","))
    step = args.step
    seen, rows = set(), []
    for (s, w, n, e) in tiles(bbox, step):
        bb = "(%f,%f,%f,%f)" % (s, w, n, e)
        q = ('[out:json][timeout:60];'
             'node' + args.filter + bb + ';'
             'way' + args.filter + bb + ';'
             'out center;')
        try:
            els = query(q)
        except RuntimeError as exc:
            print("  跳过块 %s：%s" % ((s, w, n, e), exc), file=sys.stderr)
            continue
        for el in els:
            rec = norm(el)
            if not rec["name"] or rec["lat"] is None:
                continue
            key = (rec["name"], round(rec["lat"], 5), round(rec["lon"], 5))
            if key in seen:
                continue
            seen.add(key)
            rows.append(rec)
        print("  块 %s → 累计 %d" % ((round(s, 3), round(w, 3)), len(rows)), file=sys.stderr)
    rows.sort(key=lambda r: r["name"])
    for r in rows:
        print("%-16s %.6f, %.6f  %s" % (r["name"], r["lat"], r["lon"],
                                        r["tags"].get("railway") or r["tags"].get("usage") or ""))
    save(args.tag, rows)


def cmd_roads(args):
    """按 bbox 与名称抓取道路要素。"""
    bbox = tuple(float(x) for x in args.bbox.split(","))
    want = set(args.names or [])
    seen, rows = set(), []
    for (s, w, n, e) in tiles(bbox, args.step):
        q = ('[out:json][timeout:60];'
             'way["highway"](%f,%f,%f,%f);out center;' % (s, w, n, e))
        try:
            els = query(q)
        except RuntimeError as exc:
            print("  跳过块：%s" % exc, file=sys.stderr)
            continue
        for el in els:
            rec = norm(el)
            if want and rec["name"] not in want:
                continue
            if not rec["name"] or rec["lat"] is None:
                continue
            key = (rec["name"], round(rec["lat"], 5), round(rec["lon"], 5))
            if key in seen:
                continue
            seen.add(key)
            rows.append(rec)
    rows.sort(key=lambda r: (r["name"], -r["lat"]))
    for r in rows:
        print("%-16s %.6f, %.6f  %s" % (r["name"], r["lat"], r["lon"],
                                        r["tags"].get("highway")))
    save(args.tag, rows)


def cmd_raw(args):
    """执行原始 Overpass 查询子命令。"""
    els = query(args.query)
    rows = [norm(el) for el in els]
    for r in rows:
        print("%-18s %s %s  %s" % (r["name"] or "-", r["lat"], r["lon"],
                                   json.dumps(r["tags"], ensure_ascii=False)[:160]))
    save(args.tag, rows)


def save(tag, rows):
    """把调试产物保存到带时间戳的目录。"""
    if not tag:
        return
    os.makedirs(OUT_DIR, exist_ok=True)
    path = os.path.join(OUT_DIR, tag + ".json")
    with io.open(path, "w", encoding="utf-8", newline="\n") as fp:
        fp.write(json.dumps(rows, ensure_ascii=False, indent=1))
    print("\n已存 %s（%d 条）" % (path, len(rows)), file=sys.stderr)


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("stations", help="按 bbox 拉铁路站点")
    s.add_argument("bbox", help="south,west,north,east")
    s.add_argument("--filter", default='["railway"~"station|halt"]')
    s.add_argument("--step", type=float, default=0.05, help="分块边长（度）")
    s.add_argument("--tag", default=None, help="保存到 tools/out/osm_json/<tag>.json")
    s.set_defaults(func=cmd_stations)

    r = sub.add_parser("roads", help="按 bbox 拉道路（可按路名过滤）")
    r.add_argument("bbox")
    r.add_argument("--names", nargs="*")
    r.add_argument("--step", type=float, default=0.04)
    r.add_argument("--tag", default=None)
    r.set_defaults(func=cmd_roads)

    w = sub.add_parser("raw", help="直接跑一条 Overpass QL")
    w.add_argument("query")
    w.add_argument("--tag", default=None)
    w.set_defaults(func=cmd_raw)

    args = ap.parse_args()
    args.func(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
