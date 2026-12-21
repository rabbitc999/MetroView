# -*- coding: utf-8 -*-
"""按站点坐标重算方向站序里的 `next`（站间里程），总量保持官方全长不变。

场景：城际站坐标按 OSM 纠正后，原来的站间里程（按旧坐标比例分摊的）就和
画出来的线不一致了 —— 表现为「图上看着 3 km，详情页写 8 km」。
本脚本用新坐标算直线距离，等比缩放让 `next` 之和 = 原官方全长。

用法：
    python tools/rescale_next.py 深圳 SS SSJQ SD SH ZZ
    python tools/rescale_next.py 广州 --all-new        # 用内置的「新增线」清单
    python tools/rescale_next.py 深圳 SS --dry        # 只报告不改
"""

import argparse
import json
import math
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
NEW_LINES = {
    "深圳": ["SS", "SSJQ", "SD", "SD2", "SH", "ZZ", "DG1", "DG2"],
    "广州": ["G26", "DH", "SSGZ", "GQ", "GFZ", "FD", "GH", "FB", "GFXH"],
    "北京": ["S2", "FZX", "HMX", "TMX", "R1"],
    "上海": ["JSR"],
}


def hav(a, b):
    """两点球面大圆距离，单位 km。"""
    dlat = (b[0] - a[0]) * 111.0
    dlon = (b[1] - a[1]) * 111.0 * math.cos(math.radians((a[0] + b[0]) / 2))
    return math.hypot(dlat, dlon)


def rescale(city, line_id, dry=False):
    """按实测站点位置重算线路区间里程。"""
    path = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(path, encoding="utf-8"))
    stations = {s["name"]: s for s in data["stations"]}
    line = data["lines"].get(line_id)
    if not line:
        print("  跳过 %s（无此线）" % line_id)
        return 0

    changed = 0
    for d in line.get("direction") or []:
        sts = d.get("station") or []
        if len(sts) < 2:
            continue
        names = [x["name"] for x in sts]
        coords = []
        ok = True
        for nm in names:
            st = stations.get(nm)
            if st is None:
                ok = False
                break
            coords.append((st["lat"], st["lon"]))
        if not ok:
            print("  %s/%s 有站缺坐标，跳过" % (line_id, d.get("id")))
            continue

        is_loop = bool(d.get("is_loop"))
        pairs = [(i, i + 1) for i in range(len(names) - 1)]
        if is_loop:
            pairs.append((len(names) - 1, 0))

        raw = {}
        for i, j in pairs:
            raw[i] = hav(coords[i], coords[j])
        raw_sum = sum(raw.values())
        old = {}
        for i, _ in pairs:
            v = sts[i].get("next")
            old[i] = float(v) if isinstance(v, (int, float)) else 0.0
        old_sum = sum(old.values())
        if raw_sum <= 0 or old_sum <= 0:
            print("  %s/%s 里程异常（raw=%.3f old=%.3f），跳过"
                  % (line_id, d.get("id"), raw_sum, old_sum))
            continue

        k = old_sum / raw_sum
        if not dry:
            keys = [i for i, _ in pairs]
            acc = 0.0
            for n, i in enumerate(keys):
                if n == len(keys) - 1:
                    val = round(old_sum - acc, 4)      # 末段吸收缩放零头
                else:
                    val = round(raw[i] * k, 4)
                    acc += val
                sts[i]["next"] = val
            changed += 1
        else:
            print("  %s/%s 缩放系数 %.4f（%.2f -> %.2f km）"
                  % (line_id, d.get("id"), k, raw_sum, old_sum))

    if changed and not dry:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print("  %s：%d 个方向已重算 -> %s" % (line_id, changed, os.path.basename(path)))
    return changed


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("city")
    ap.add_argument("lines", nargs="*")
    ap.add_argument("--all-new", action="store_true")
    ap.add_argument("--dry", action="store_true")
    a = ap.parse_args()
    city = a.city
    if a.all_new:
        ids = NEW_LINES.get(city, [])
    else:
        ids = a.lines
    if not ids:
        print("没有指定线路")
        sys.exit(1)
    print("== %s：%s" % (city, " ".join(ids)))
    for lid in ids:
        rescale(city, lid, dry=a.dry)
