# -*- coding: utf-8 -*-
"""可行性验证：OSM route relation → 项目地图 JSON 的关键转化可行性。

核心问题：relation 的 stop 成员只有坐标没有名字，能否靠坐标吸附到站点要素，
从而还原「有序站序」？站序是项目 direction.station[] 的前提。
"""
from __future__ import annotations

import json
import math
import os
import sys
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from analyze_osm_raw import FILES, RAIL_ROUTES  # noqa: E402

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_feasibility.json")
URBAN = ("subway", "light_rail", "tram", "monorail", "metro")


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    res = {}
    for name, path in FILES:
        if not os.path.exists(path):
            continue
        print("验证:", name, flush=True)
        data = json.load(open(path, encoding="utf-8"))
        els = data["elements"]

        # 站点要素（带名字 + 坐标）
        st = []
        for e in els:
            if e.get("type") != "node":
                continue
            t = e.get("tags") or {}
            if t.get("public_transport") == "station" or t.get("railway") in ("station", "halt"):
                nm = t.get("name") or t.get("name:zh") or ""
                if nm and e.get("lat") is not None:
                    st.append((nm, e["lat"], e["lon"]))

        # 站点索引（网格加速）
        grid = defaultdict(list)
        for i, (nm, la, lo) in enumerate(st):
            grid[(int(la * 100), int(lo * 100))].append(i)

        def nearest(lat, lon):
            """在网格索引中查找离给定坐标最近的站点。"""
            gi, gj = int(lat * 100), int(lon * 100)
            best, bd = None, 1e9
            for di in (-1, 0, 1):
                for dj in (-1, 0, 1):
                    for i in grid.get((gi + di, gj + dj), ()):
                        _, la, lo = st[i]
                        d = math.hypot((la - lat) * 111.0, (lo - lon) * 95.0)
                        if d < bd:
                            best, bd = i, d
            return best, bd

        rels = [e for e in els if e.get("type") == "relation"]
        urban = [r for r in rels if (r.get("tags") or {}).get("type") == "route"
                 and (r.get("tags") or {}).get("route") in URBAN]

        stop_total = 0
        matched = 0
        dist_hist = defaultdict(int)
        line_cover = []          # 每个方向：可还原站序的完整度
        for rel in urban:
            stops = [m for m in (rel.get("members") or [])
                     if m.get("type") == "node" and (m.get("role") or "").startswith("stop")
                     and m.get("lat") is not None]
            if not stops:
                continue
            seq = []
            for m in stops:
                stop_total += 1
                i, d = nearest(m["lat"], m["lon"])
                if i is not None and d <= 0.30:
                    matched += 1
                    dist_hist[round(d, 1)] += 1
                    seq.append(st[i][0])
                else:
                    seq.append(None)
            ok = sum(1 for s in seq if s)
            line_cover.append((len(seq), ok))

        res[name] = {
            "station_elements": len(st),
            "stop_members": stop_total,
            "matched_within_300m": matched,
            "match_rate": round(100.0 * matched / max(1, stop_total), 1),
            "dist_hist_km": dict(sorted(dist_hist.items())),
            "routes_with_stops": len(line_cover),
            "routes_fully_matched": sum(1 for t, o in line_cover if t == o),
            "avg_stops_per_route": round(sum(t for t, _ in line_cover) / max(1, len(line_cover)), 1),
        }

    with open(OUT, "w", encoding="utf-8") as fp:
        json.dump(res, fp, ensure_ascii=False, indent=1)

    print("\n=== 站序还原可行性（stop 成员 → 站点要素 坐标吸附）===")
    print("%-18s %-9s %-9s %-9s %-9s %s" % ("地区", "站点要素", "stop成员", "命中数", "命中率", "全命中方向"))
    for k, v in res.items():
        print("%-18s %-9d %-9d %-9d %-8.1f%% %d/%d" % (
            k, v["station_elements"], v["stop_members"], v["matched_within_300m"],
            v["match_rate"], v["routes_fully_matched"], v["routes_with_stops"]))


if __name__ == "__main__":
    sys.exit(main())
