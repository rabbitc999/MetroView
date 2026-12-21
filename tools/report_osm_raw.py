# -*- coding: utf-8 -*-
"""把 osm_raw_report.json 汇总成可读的分析报告（Markdown）。"""
from __future__ import annotations

import json
import os
import sys
from collections import defaultdict

REPORT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_raw_report.json")
OUT_MD = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_raw_analysis.md")

URBAN = ("subway", "light_rail", "tram", "monorail", "metro")


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    rep = json.load(open(REPORT, encoding="utf-8"))
    lines = []
    A = lines.append

    A("# G 盘 OSM 原始数据体检报告")
    A("")
    A("生成时间：2026-12-04　·　数据源：Overpass API（`out geom`）　·　共 %d 个地区" % len(rep))
    A("")

    # ---------- 汇总表 ----------
    A("## 1. 规模总览")
    A("")
    A("| 地区 | 文件大小 | OSM 数据时点 | 元素总数 | 关系 | 站点 | 城市轨道线路关系 | 城市轨道里程 | 国铁关系 |")
    A("|:--|--:|:--|--:|--:|--:|--:|--:|--:|")
    for r in sorted(rep, key=lambda x: -x["size_mb"]):
        A("| %s | %.1f MB | %s | %s | %d | %d | %d | %.0f km | %d |" % (
            r["name"], r["size_mb"], r["osm_base"][:10].replace("-", "-"),
            format(r["total_elements"], ","), r["relations_total"], r["stations"],
            r["urban_rail_routes"], r["urban_rail_length_km"],
            r["mode_count"].get("train", 0)))
    A("")
    A("> 说明：长度按「关系 way 成员内联几何」累加，**同一条线的两个方向各算一遍**，"
      "故表中的城市轨道里程约为实际线网里程的 1.8~2 倍。国铁（`route=train`）关系里程是"
      "bbox 内被裁剪的干线里程，与地铁无关，仅作噪声存在。")
    A("")

    # ---------- 数据质量 ----------
    A("## 2. 数据质量体检")
    A("")
    A("| 地区 | 站点无 ref | 站名重复 | 站名乱码 | 线路缺 ref | 线路缺 colour | 线路缺 from/to | 几何缺失 | 在建/规划 way |")
    A("|:--|--:|--:|--:|--:|--:|--:|--:|--:|")
    for r in rep:
        A("| %s | %d | %d | %d | %d | %d | %d | %d | %d |" % (
            r["name"], r["stations_missing_ref"], r["duplicate_station_names"],
            r["station_name_mojibake"], r["rail_missing_ref"], r["rail_missing_colour"],
            r["rail_missing_fromto"], r["rail_missing_geom"], r["planned_ways"]))
    A("")

    # ---------- 线路清单 ----------
    A("## 3. 各城市轨道交通线路清单")
    A("")
    for r in rep:
        rows = [x for x in r["rail_route_rows"] if x["mode"] in URBAN]
        if not rows:
            continue
        by_line = defaultdict(list)
        for x in rows:
            key = (x["network"] or "?", x["ref"] or x["name"][:14], x["mode"])
            by_line[key].append(x)
        A("### %s（%d 条线路 / %d 个方向关系 / %d 个站点要素）" % (
            r["name"], len(by_line), len(rows), r["stations"]))
        A("")
        A("| 线路 | 名称 | 模式 | 方向数 | 站数 | 里程(km) | 颜色 | 起讫 | 运营方 |")
        A("|:--|:--|:--|--:|--:|--:|:--|:--|:--|")
        for key, grp in sorted(by_line.items(), key=lambda kv: (kv[0][0], _num(kv[0][1]))):
            net, ref, mode = key
            g = max(grp, key=lambda x: x["length_km"])
            n_stops = max(x["n_stops"] for x in grp)
            if len(grp) > 1:
                endpoints = " ⇄ ".join(sorted({(x["from"] or "?") + "→" + (x["to"] or "?")
                                               for x in grp if x["from"] and x["to"]}))
            else:
                endpoints = (g["from"] or "?") + " → " + (g["to"] or "?")
            A("| %s | %s | %s | %d | %d | %.1f | %s | %s | %s |" % (
                ref, g["name"].split(":")[0][:26], mode, len(grp), n_stops,
                max(x["length_km"] for x in grp),
                ("#" + g["colour"].lstrip("#")) if g["colour"] else "—",
                endpoints[:34], (g["operator"] or "—")[:18]))
        A("")

    os.makedirs(os.path.dirname(OUT_MD), exist_ok=True)
    with open(OUT_MD, "w", encoding="utf-8", newline="\n") as fp:
        fp.write("\n".join(lines))
    print("已写出:", OUT_MD, "(%d 行)" % len(lines))


def _num(s):
    """从字符串中提取第一个整数，失败时返回默认值。"""
    import re
    m = re.search(r"\d+", s)
    return int(m.group()) if m else 9999


if __name__ == "__main__":
    sys.exit(main())
