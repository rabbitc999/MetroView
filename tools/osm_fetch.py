# -*- coding: utf-8 -*-
"""按小块下载 OSM 原始 XML（免费、无需 key），供 osm_geom.py 解析。

OSM 官方 /api/0.6/map 单次上限 5 万节点，bbox 一大就 400
（"You requested too many nodes"），所以按经纬度切块并缓存。
Overpass 不适合这条路子：大 bbox 必超时，小查询又拿不到道路几何。

用法：
    python tools/osm_fetch.py                 # 下载深圳东部/东莞凤岗/长安/黄江四片
    python tools/osm_fetch.py --bbox 114.12,22.69,114.24,22.75 --name fg
"""

import argparse
import os
import sys
import urllib.error
import urllib.request

OSM_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm")
API = "https://api.openstreetmap.org/api/0.6/map?bbox="

# 覆盖本次要用的三处：凤岗走廊（10 号线东延）、长安（11 号线北延）、黄江梅塘（6 支线北延）
DEFAULT_TILES = {
    "fg_west": "114.12,22.695,114.18,22.745",
    "fg_east": "114.17,22.695,114.235,22.745",
    "changan": "113.75,22.77,113.85,22.84",
    "hj_a": "113.93,22.76,113.98,22.84",
    "hj_b": "113.97,22.76,114.02,22.84",
    "hj_n": "113.950,22.828,113.990,22.858",
}


def fetch(name, bbox, force=False):
    """从远端数据源抓取数据并写入本地缓存文件。"""
    os.makedirs(OSM_DIR, exist_ok=True)
    path = os.path.join(OSM_DIR, name + ".osm")
    if os.path.exists(path) and os.path.getsize(path) > 1000 and not force:
        print("%-9s 已缓存 %.1f MB" % (name, os.path.getsize(path) / 1048576.0))
        return True
    req = urllib.request.Request(API + bbox,
                                 headers={"User-Agent": "MetroAndroidLinkTool/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=180) as resp:
            data = resp.read()
    except urllib.error.HTTPError as exc:
        body = exc.read()[:160].decode("utf-8", "replace")
        print("%-9s 失败 HTTP %s %s" % (name, exc.code, body))
        if exc.code == 400 and "too many nodes" in body:
            print("           → 把 bbox 再切小一点")
        return False
    with open(path, "wb") as fp:
        fp.write(data)
    print("%-9s 下载完成 %.1f MB" % (name, len(data) / 1048576.0))
    return True


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--bbox", help="minlon,minlat,maxlon,maxlat")
    ap.add_argument("--name", default="custom")
    ap.add_argument("--force", action="store_true", help="忽略缓存重新下载")
    args = ap.parse_args()

    if args.bbox:
        return 0 if fetch(args.name, args.bbox, args.force) else 1
    ok = all([fetch(n, b, args.force) for n, b in DEFAULT_TILES.items()])
    total = sum(os.path.getsize(os.path.join(OSM_DIR, f))
                for f in os.listdir(OSM_DIR) if f.endswith(".osm"))
    print("共 %.1f MB（%s，可随时删）" % (total / 1048576.0, OSM_DIR))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
