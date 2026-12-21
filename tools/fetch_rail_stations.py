# -*- coding: utf-8 -*-
"""拉取真实铁路站点坐标（OSM），缓存到 tools/out/osm_json/。

用途：城际 / 市郊铁路的站坐标是手工估的，误差几百米到几公里，
在 map.js 的 Hermite 平滑下会放大成 100° 急折的「怪形状」。
本脚本按区域分块拉 railway=station|halt 节点，给出「站名 -> 坐标」基准。

用法：
    python tools/fetch_rail_stations.py sz      # 珠三角（深圳+东莞+大亚湾）
    python tools/fetch_rail_stations.py gz      # 广州+佛山+清远
    python tools/fetch_rail_stations.py bj      # 北京
    python tools/fetch_rail_stations.py sh      # 上海
    python tools/fetch_rail_stations.py all
"""

import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import overpass as ov  # noqa: E402

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_json")

REGIONS = {
    # key: (bbox(s,w,n,e), step)
    "sz": ((22.30, 113.00, 23.60, 114.95), 0.30),
    "gz": ((22.30, 112.60, 23.90, 114.05), 0.30),
    "bj": ((39.40, 115.30, 40.70, 117.20), 0.35),
    "sh": ((30.65, 120.85, 31.60, 121.70), 0.25),
}


def fetch(region):
    """从远端数据源抓取数据并写入本地缓存文件。"""
    bbox, step = REGIONS[region]
    tiles = ov.tiles(bbox, step)
    print("[%s] %d 块 bbox=%s step=%.2f" % (region, len(tiles), bbox, step))
    seen, recs = set(), []
    for i, tb in enumerate(tiles, 1):
        q = ('[out:json][timeout:60];node["railway"~"station|halt"]'
             '(%.4f,%.4f,%.4f,%.4f);out body;' % tb)
        try:
            els = ov.query(q, tries=2)
        except Exception as exc:            # noqa: BLE001
            print("  块 %d/%d 失败：%s" % (i, len(tiles), exc))
            continue
        n = 0
        for e in els:
            t = e.get("tags") or {}
            nm = t.get("name") or t.get("name:zh")
            if not nm:
                continue
            key = (round(e["lat"], 6), round(e["lon"], 6))
            if key in seen:
                continue
            seen.add(key)
            recs.append({
                "name": nm, "lat": e["lat"], "lon": e["lon"],
                "railway": t.get("railway", ""),
                "operator": t.get("operator", ""),
                "usage": t.get("usage", ""),
                "name_en": t.get("name:en", ""),
            })
            n += 1
        print("  块 %d/%d +%d（累计 %d）" % (i, len(tiles), n, len(recs)))
        time.sleep(0.4)

    os.makedirs(OUT_DIR, exist_ok=True)
    p = os.path.join(OUT_DIR, "rail_st_%s.json" % region)
    with open(p, "w", encoding="utf-8") as f:
        json.dump(recs, f, ensure_ascii=False, indent=1)
    print("[%s] 写入 %s（%d 站）" % (region, p, len(recs)))
    return p


if __name__ == "__main__":
    arg = (sys.argv[1] if len(sys.argv) > 1 else "all").lower()
    keys = list(REGIONS) if arg == "all" else [arg]
    for k in keys:
        if k not in REGIONS:
            print("未知区域：%s（可选 %s）" % (k, ", ".join(REGIONS)))
            sys.exit(1)
        fetch(k)
