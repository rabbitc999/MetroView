# -*- coding: utf-8 -*-
"""用 OSM Overpass 给站点名找 WGS-84 坐标（免费、无需 key）。

先拿已知站在 OSM 里的坐标和离线数据比对，确认两边同一坐标系，再查新站。

用法：
    python tools/fetch_station_coords.py 双拥街 黄阁坑
    python tools/fetch_station_coords.py --bbox 22.4,113.7,22.9,114.4 龙平西路 油柑埔
"""

import argparse
import json
import sys
import urllib.parse
import urllib.request

ENDPOINTS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]


def query(names, bbox):
    # 站点/在建/规划都收；名字用正则一次查完，省得打一串请求
    """向 Overpass 或本地接口发起查询并返回结果。"""
    pattern = "|".join(names)
    ql = """
[out:json][timeout:40];
(
  node["name"~"%(pat)s"](%(b)s);
  way["name"~"%(pat)s"](%(b)s);
);
out center tags;
""" % {"pat": pattern, "b": bbox}

    data = urllib.parse.urlencode({"data": ql}).encode()
    last = None
    for url in ENDPOINTS:
        try:
            req = urllib.request.Request(url, data=data,
                                         headers={"User-Agent": "MetroAndroidLinkTool/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp:
                return json.load(resp)
        except Exception as exc:  # 换下一个镜像
            last = exc
    raise SystemExit("Overpass 全部失败：%s" % last)


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("names", nargs="+")
    ap.add_argument("--bbox", default="22.40,113.60,22.95,114.45",
                    help="lat1,lon1,lat2,lon2，默认覆盖深圳全域加东莞凤岗/长安")
    args = ap.parse_args()

    result = query(args.names, args.bbox)
    rows = []
    for el in result.get("elements", []):
        tags = el.get("tags", {})
        name = tags.get("name", "")
        if el["type"] == "node":
            lat, lon = el.get("lat"), el.get("lon")
        else:
            center = el.get("center") or {}
            lat, lon = center.get("lat"), center.get("lon")
        if lat is None:
            continue
        rows.append((name, lat, lon, tags.get("railway") or tags.get("public_transport")
                     or tags.get("highway") or "", tags.get("construction:railway") or ""))

    if not rows:
        print("OSM 里没找到：%s" % "、".join(args.names))
        return 1

    rows.sort(key=lambda r: (r[0], r[1]))
    for name, lat, lon, kind, constr in rows:
        extra = (" construction=%s" % constr) if constr else ""
        print("%-10s lat=%.6f lon=%.6f  %s%s" % (name, lat, lon, kind, extra))
    return 0


if __name__ == "__main__":
    sys.exit(main())
