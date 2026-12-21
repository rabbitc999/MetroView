# -*- coding: utf-8 -*-
"""App 内置地图 JSON  vs  G 盘 OSM 原始数据  逐城差异比对。

目的：量化「用 OSM 修 App 数据」到底能修什么、修多少、值不值得。
重点四类差异：
  ① 站集合差异（App 缺站 / OSM 缺站）
  ② 共有站的坐标偏差分布
  ③ 线路对照（App 线 ↔ OSM route）与站序差异
  ④ App 自身区间里程 `next` 与坐标实算是否自洽（不看 OSM，纯自检）

用法：python tools/compare_app_vs_osm.py [--out report.json]
"""
from __future__ import annotations

import json
import math
import os
import re
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
APP_DIR = os.path.join(HERE, "..", "app", "src", "main", "assets", "map")

# App 城市 -> (App 文件, OSM 文件, OSM 里对应的 network 前缀)
PAIRS = [
    ("上海", "上海地铁.json", "G:/上海地铁~江苏地铁.json", "上海地铁"),
    ("北京", "北京地铁.json", "G:/北京地铁.json", "北京地铁"),
    ("广州", "广州地铁.json", "G:/广州地铁.json", "广州地铁"),
    ("深圳", "深圳地铁.json", "G:/深圳地铁.json", "深圳地铁"),
    ("合肥", "合肥地铁.json", "G:/合肥地铁.json", "合肥轨道交通"),
    # OSM 有、App 还没有的城市（只做规模摸底）
    ("哈尔滨", None, "G:/哈尔滨地铁.json", "哈尔滨地铁"),
    ("徐州", None, "G:/徐州地铁.json", "徐州地铁"),
    ("天津", None, "G:/天津地铁.json", "天津地铁"),
    ("西安", None, "G:/西安地铁.json", "西安地铁"),
    ("郑州", None, "G:/郑州地铁.json", "郑州地铁"),
    ("重庆", None, "G:/重庆地铁.json", "重庆轨道交通"),
    ("成都", None, "G:/成都地铁.json", "成都地铁"),
    ("南京", None, "G:/南京地铁.json", "南京地铁"),
]

URBAN = ("subway", "light_rail", "tram", "monorail", "metro")


def hav(lon1, lat1, lon2, lat2):
    """两点球面大圆距离，单位 km。"""
    R = 6371.0088
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * R * math.asin(min(1.0, math.sqrt(h)))


def load_osm(path):
    """读取 OSM 数据并建立站点与关系索引。"""
    d = json.load(open(path, encoding="utf-8"))
    stations = defaultdict(list)          # name -> [(lon,lat)]
    routes = []                            # route relation
    for e in d.get("elements", []):
        if e.get("type") == "node":
            t = e.get("tags") or {}
            if (t.get("public_transport") == "station" or t.get("railway") in ("station", "halt")) \
                    and e.get("lat") is not None:
                nm = t.get("name") or t.get("name:zh") or ""
                if nm:
                    stations[nm].append((e["lon"], e["lat"]))
        elif e.get("type") == "relation":
            t = e.get("tags") or {}
            if t.get("type") == "route" and t.get("route") in URBAN:
                routes.append((t, e))
    return stations, routes


def route_stops(rel):
    """relation 的 stop 成员（带坐标）按顺序取出。"""
    out = []
    for m in rel.get("members") or []:
        if m.get("type") == "node" and (m.get("role") or "").startswith("stop") \
                and m.get("lat") is not None:
            out.append((m["lat"], m["lon"]))
    return out


def snap_to_stations(pts, stations, tol_km=0.30):
    """把 stop 坐标吸附到站点要素名，返回 [(name|None, dist_km)]。

    用 0.05° 网格做空间索引：O(n·k) 而不是 O(n·m)，
    否则上海 1900 站 × 2000 stop × 150 条线会跑到天亮。
    """
    grid = defaultdict(list)
    for nm, lst in stations.items():
        for lo, la in lst:
            grid[(int(la * 20), int(lo * 20))].append((nm, lo, la))
    out = []
    for lat, lon in pts:
        best, bd = None, 1e9
        gi, gj = int(lat * 20), int(lon * 20)
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for nm, lo, la in grid.get((gi + di, gj + dj), ()):
                    d = hav(lon, lat, lo, la)
                    if d < bd:
                        best, bd = nm, d
        out.append((best if bd <= tol_km else None, round(bd, 3)))
    return out


def norm_line_name(s):
    """把 OSM 的 '北京地铁1号线: 五根松 => 韦家碾' / '地铁 大兴线' 归一成 '1号线'/'大兴线'。"""
    if not s:
        return ""
    s = s.split(":")[0].split("：")[0].split("(")[0].split("（")[0]
    m = re.search(r"(\d+)\s*号?线", s)
    if m:
        return m.group(1) + "号线"
    # 去掉 '地铁'/'轻轨'/'有轨电车'/'市域铁路' 等制式前缀
    s = re.sub(r"^(地铁|轻轨|有轨电车|市域铁路|市域轨道交通|云巴|智轨|有轨|快速公交)\s*", "", s.strip())
    return s.strip()


def compare(city, app_file, osm_file, net_prefix):
    """比较 App 地图与 OSM 数据的站序、坐标与几何偏差。"""
    app = None
    if app_file:
        app = json.load(open(os.path.join(APP_DIR, app_file), encoding="utf-8"))
    osm_st, osm_routes = load_osm(osm_file)

    out = {"city": city, "app_file": app_file or "(App 无)"}

    # ---------- OSM 侧：该 network 的线路 ----------
    # network 标签缺失的路线（哈尔滨/郑州不少）用线路名里的城市名兜底
    def _mine(t):
        """从标签中识别属于目标线网的 OSM 要素类型。"""
        net = t.get("network") or ""
        if net.startswith(net_prefix):
            return True
        if not net:
            nm = t.get("name") or ""
            return nm.startswith(net_prefix[:2]) or ("%s地铁" % net_prefix[:2]) in nm
        return False
    mine = [(t, r) for t, r in osm_routes if _mine(t)]
    out["osm_routes"] = len(mine)
    out["osm_lines"] = len({norm_line_name(t.get("name") or t.get("ref") or "") for t, _ in mine})

    # ---------- App 侧 ----------
    if app is None:
        # 新城市：只报规模 + 缺口字段
        out["mode"] = "new"
        out["osm_stations"] = len(osm_st)
        out["osm_route_modes"] = sorted({t.get("route") for t, _ in mine})
        need = ["price", "transfers", "virtual_transfers", "open_times", "headway_rules",
                "crowd_rules", "dwell_rules", "speed_limits", "special_line_rules",
                "run_time_calibration", "basemap", "operation_params", "transfer_types",
                "operator_companies", "history"]
        out["missing_fields_for_app"] = need
        return out

    out["mode"] = "existing"

    # OSM 侧只保留「本 network 的线路真正停靠」的站，避免跨城同名/邻市站混入
    served = set()
    for t, r in mine:
        for nm, d in snap_to_stations(route_stops(r), osm_st):
            if nm:
                served.add(nm)
    osm_st = {k: v for k, v in osm_st.items() if k in served}
    out["osm_stations_on_network"] = len(osm_st)

    app_st = {s["name"]: (s["lon"], s["lat"]) for s in app.get("stations", [])}
    out["app_stations"] = len(app_st)
    out["osm_stations"] = len(osm_st)

    # ---------- ① 站集合差异 ----------
    app_names = set(app_st)
    osm_names = set(osm_st)
    app_only = sorted(app_names - osm_names)
    osm_only = sorted(osm_names - app_names)

    # App 里某站属于哪些线（从 direction 反推，因为 stations[].lines 多为空）
    app_line_stations = defaultdict(set)
    for lid, ln in (app.get("lines") or {}).items():
        for dr in ln.get("direction") or []:
            for st in dr.get("station") or []:
                app_line_stations[lid].add(st["name"])
    app_on_line = set().union(*app_line_stations.values()) if app_line_stations else set()

    out["app_stations_offline"] = len(app_names - app_on_line) if app_on_line else 0
    out["app_only_stations"] = len(app_only)
    out["app_only_offline"] = len([n for n in app_only if n not in app_on_line])
    out["osm_only_stations"] = len(osm_only)

    # ---------- ② 坐标偏差 ----------
    dists = []
    worst = []
    for nm in (app_names & osm_names):
        alo, alat = app_st[nm]
        olo, olat = osm_st[nm][0]
        d = hav(alo, alat, olo, olat)
        dists.append(d)
        worst.append((d, nm))
    dists.sort()
    worst.sort(reverse=True)
    out["common_stations"] = len(dists)
    if dists:
        n = len(dists)
        out["coord_med_m"] = round(dists[n // 2] * 1000)
        out["coord_p90_m"] = round(dists[int(n * 0.9)] * 1000)
        out["coord_gt100m"] = sum(1 for d in dists if d > 0.1)
        out["coord_gt300m"] = sum(1 for d in dists if d > 0.3)
        out["coord_worst"] = [{"d_m": round(d * 1000), "name": nm} for d, nm in worst[:12]]

    # ---------- ③ 线路对照 ----------
    app_lines = {lid: ln for lid, ln in (app.get("lines") or {}).items()}
    out["app_lines"] = len(app_lines)

    # App 线名归一
    app_line_names = {}
    for lid, ln in app_lines.items():
        app_line_names[norm_line_name(ln.get("name") or lid)] = lid

    # OSM 线名归一
    osm_line_map = defaultdict(list)
    for t, r in mine:
        osm_line_map[norm_line_name(t.get("name") or t.get("ref") or "")].append((t, r))

    matched, unmatched_app, unmatched_osm = [], [], []
    seq_issues = []
    for aname, lid in app_line_names.items():
        cands = osm_line_map.get(aname)
        if not cands:
            unmatched_app.append({"app_line": lid, "app_name": app_lines[lid].get("name")})
            continue
        # 取站最多的那条 OSM route 作对照
        best = max(cands, key=lambda tr: len(route_stops(tr[1])))
        matched.append(aname)
        # App 该线站序（取站最多的方向）
        dirs = app_lines[lid].get("direction") or []
        if not dirs:
            continue
        adir = max(dirs, key=lambda d: len(d.get("station") or []))
        a_seq = [s["name"] for s in adir.get("station") or []]
        o_seq = [n for n, d in snap_to_stations(route_stops(best[1]), osm_st) if n]
        a_set, o_set = set(a_seq), set(o_seq)
        miss = sorted(o_set - a_set)
        extra = sorted(a_set - o_set)
        if miss or extra:
            seq_issues.append({
                "line": aname, "app_line_id": lid,
                "app_stops": len(a_seq), "osm_stops": len(o_seq),
                "osm_has_app_lacks": miss[:12],
                "app_has_osm_lacks": extra[:12],
            })
    for oname in osm_line_map:
        if oname not in app_line_names:
            unmatched_osm.append({"osm_name": oname, "n_routes": len(osm_line_map[oname])})

    out["lines_matched"] = len(matched)
    out["app_lines_unmatched"] = unmatched_app
    out["osm_lines_unmatched"] = unmatched_osm
    out["station_seq_issues"] = seq_issues

    # ---------- ④ App 自检：next 与坐标是否自洽 ----------
    bad_next = []
    for lid, ln in app_lines.items():
        for dr in ln.get("direction") or []:
            sts = dr.get("station") or []
            for i, st in enumerate(sts):
                nxt = st.get("next")
                if nxt is None or i + 1 >= len(sts):
                    continue
                a, b = st["name"], sts[i + 1]["name"]
                if a not in app_st or b not in app_st:
                    continue
                d = hav(*app_st[a], *app_st[b])
                if d > 0 and abs(d - nxt) > max(0.15, nxt * 0.25):
                    bad_next.append({"line": lid, "dir": dr.get("id"), "from": a, "to": b,
                                     "next": round(nxt, 3), "computed_km": round(d, 3)})
    out["next_mismatch"] = len(bad_next)
    out["next_mismatch_sample"] = bad_next[:15]

    # 缺失 next 的比例（AGENTS.md §4.3 说的坑）
    tot_next, miss_next = 0, 0
    for lid, ln in app_lines.items():
        for dr in ln.get("direction") or []:
            sts = dr.get("station") or []
            for i, st in enumerate(sts):
                tot_next += 1
                if i + 1 < len(sts) and st.get("next") is None:
                    miss_next += 1
    out["station_slots"] = tot_next
    out["next_missing"] = miss_next

    return out


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    out_path = None
    if "--out" in sys.argv:
        out_path = sys.argv[sys.argv.index("--out") + 1]
    report = []
    for city, app_file, osm_file, net in PAIRS:
        if not os.path.exists(osm_file):
            print("!! 缺 OSM:", osm_file)
            continue
        print("比对: %s ..." % city, flush=True)
        r = compare(city, app_file, osm_file, net)
        report.append(r)
        if r["mode"] == "existing":
            print("   App %d站/%d线  ↔  OSM %d站/%d线 | 坐标中位偏差 %sm p90 %sm"
                  % (r["app_stations"], r["app_lines"], r["osm_stations"], r["osm_lines"],
                     r.get("coord_med_m", "-"), r.get("coord_p90_m", "-")))
        else:
            print("   OSM %d站/%d线路（App 无）" % (r["osm_stations"], r["osm_lines"]))
    if out_path:
        with open(out_path, "w", encoding="utf-8") as fp:
            json.dump(report, fp, ensure_ascii=False, indent=1)
        print("已写出:", out_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
