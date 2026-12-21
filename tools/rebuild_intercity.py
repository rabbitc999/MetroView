# -*- coding: utf-8 -*-
"""按官方站表重建若干城际线的站点、站序与里程（第四轮核实）。

核实依据（2026-12 检索）：
  · 穗深城际（深圳段）：中堂—望牛墩—东莞西—洪梅—**东莞港**—厚街—虎门北—虎门东
    —长安西—长安—沙井西—福海西—**深圳机场北**—深圳机场
    （OSM relation 21171640 有序停靠；「沙田站」已更名「东莞港站」）
  · 深大城际：T4枢纽—机场东—黄麻布—石岩中心—龙胜—民治北—五和—白坭坑—大运
    —**坪山**—聚龙（官方 11 站 69.2 km，站名是「坪山」不是「坪山高铁站」）
  · 深大城际大亚湾段：聚龙—龙盛五路—**响水河**—大亚湾（惠州段 3 站）
  · 穗深城际广州段（新白广）：竹料—钟落潭东—九佛—佛塱—新龙—镇龙—永宁北
    —永宁南—新塘南（原表写成「广州东—石牌—天河东—奥体中心—新塘南」，错段）
  · 广佛肇城际：广州—佛山西—狮山—狮山北—三水北—云东海—大旺—四会—鼎湖东
    —鼎湖山—端州—肇庆，12 站 111 km，**逐站里程有官方表**
  · 广佛西环城际：佛山西—狮山东—大榄—官窑南—和桂—炭步—花都港—神山北—花都
    9 站 47.011 km（原表缺两端枢纽，中间 4 站坐标也错得厉害）
  · 广州东环城际：大石 → **大石东**（官方站名）
  · 广州地铁 28 号线（佛穗莞城际）：鹭洲—…—新塘，16 站（不含预留站），
    **中心里程表是官方的**，站间距离直接取差值。

用法：
    python tools/rebuild_intercity.py --list
    python tools/rebuild_intercity.py 深圳 SS SD SD2
    python tools/rebuild_intercity.py 广州 --all
"""

import argparse
import json
import math
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")


def h(a, b):
    """两点近似距离（km），经纬度按局部平面处理。"""
    return math.hypot((b[0] - a[0]) * 111.0,
                      (b[1] - a[1]) * 111.0 * math.cos(math.radians((a[0] + b[0]) / 2)))


# 每站：(站名, 城市, lat, lon, 到下一站 km 或 None)
# next 为 None 时按「直线距离等比缩放官方全长」自动算。
SPEC = {
    # ---------------------------------------------------------------- 深圳
    ("深圳", "SS"): dict(
        name="穗深城际", color="#6E4B9E", future=False, length=None,
        stations=[
            ("中堂", "东莞", 23.07881, 113.61640, None),
            ("望牛墩", "东莞", 23.03883, 113.62317, None),
            ("东莞西站", "东莞", 23.01246, 113.62250, None),
            ("洪梅", "东莞", 22.98316, 113.61285, None),
            ("东莞港", "东莞", 22.91060, 113.60618, None),
            ("厚街", "东莞", 22.90025, 113.64661, None),
            ("虎门北", "东莞", 22.86193, 113.66661, None),
            ("虎门东", "东莞", 22.83139, 113.68825, None),
            ("长安西", "东莞", 22.78844, 113.72412, None),
            ("长安", "东莞", 22.78181, 113.75889, None),
            ("沙井西", "深圳", 22.73636, 113.78825, None),
            ("福海西", "深圳", 22.69280, 113.78456, None),
            ("深圳机场北", "深圳", 22.65381, 113.79262, None),
            ("机场", "深圳", 22.62434, 113.80598, None),
        ]),
    ("深圳", "SD2"): dict(
        name="深大城际大亚湾段", color="#F08300", future=True, length=None,
        stations=[
            ("聚龙", "深圳", 22.73018, 114.37672, None),
            ("龙盛五路", "惠州", 22.74000, 114.42000, None),
            ("响水河", "惠州", 22.75000, 114.48100, None),
            ("大亚湾", "惠州", 22.75826, 114.54168, None),
        ]),
    # ---------------------------------------------------------------- 广州
    ("广州", "SSGZ"): dict(
        name="穗深城际", color="#6E4B9E", future=False, length=None,
        stations=[
            ("竹料", "广州", 23.35123, 113.36295, None),
            ("钟落潭东", "广州", 23.36210, 113.43929, None),
            ("九佛", "广州", 23.37800, 113.49280, None),
            ("佛塱", "广州", 23.36735, 113.53361, None),
            ("新龙", "广州", 23.31554, 113.57041, None),
            ("镇龙", "广州", 23.28705, 113.58619, None),
            ("永宁北", "广州", 23.21723, 113.59634, None),
            ("永宁南", "广州", 23.18286, 113.58533, None),
            ("新塘南", "广州", 23.13475, 113.59847, None),
        ]),
    ("广州", "GFZ"): dict(
        name="广佛肇城际", color="#8B6FC4", future=False, length=111.0,
        # 官方里程表（广州站为 0）：30 / 38 / 42 / 48 / 59 / 65 / 72 / 84 / 93 / 104 / 111
        stations=[
            ("广州火车站", "广州", 23.15057, 113.25196, 30),
            ("佛山西站 (佛山)", "佛山", 23.08239, 113.02807, 8),
            ("狮山", "佛山", 23.12528, 112.97877, 4),
            ("狮山北", "佛山", 23.15636, 112.96603, 6),
            ("三水北", "佛山", 23.18740, 112.91355, 11),
            ("云东海", "佛山", 23.22051, 112.84052, 6),
            ("大旺", "肇庆", 23.25633, 112.80711, 7),
            ("四会", "肇庆", 23.27312, 112.74933, 12),
            ("鼎湖东", "肇庆", 23.21668, 112.65498, 9),
            ("鼎湖山", "肇庆", 23.10100, 112.59000, 11),
            ("端州", "肇庆", 23.06150, 112.47220, 7),
            ("肇庆", "肇庆", 23.07570, 112.46450, 0),
        ]),
    ("广州", "GFXH"): dict(
        name="广佛西环城际", color="#C05BA0", future=True, length=47.011,
        stations=[
            ("佛山西站 (佛山)", "佛山", 23.08239, 113.02807, None),
            ("狮山东", "佛山", 23.12000, 113.04800, None),
            ("大榄", "佛山", 23.18500, 113.06400, None),
            ("官窑南", "佛山", 23.24500, 113.08500, None),
            ("和桂", "佛山", 23.29000, 113.09800, None),
            ("炭步", "广州", 23.33541, 113.11545, None),
            ("花都港", "广州", 23.36000, 113.15200, None),
            ("神山北", "广州", 23.34477, 113.17781, None),
            ("广州北站", "广州", 23.37896, 113.19624, None),
        ]),
    ("广州", "G28"): dict(
        name="28号线", color="#00A0A0", future=True, length=69.852,  # 鹭洲—新塘近期段（全线鹭洲—松山湖 113 km）
        # 中心里程表（AK）：鹭洲 16.956 / 东平 20.437 / 文华公园 25.742 /
        # 普君北路 27.375（预留）/ 叠滘 30.010 / 奇槎 35.923 / 三眼桥 40.258 /
        # 芳村 45.227 / 市二宫 49.275 / 赤岗塔 54.903 / 磨碟沙 56.818 /
        # 琶洲 59.300 / 鱼珠 66.820 / 黄埔 71.250 / 埔南路 79.223 /
        # 陈家林路 82.528 / 新塘 86.714
        stations=[
            ("鹭洲", "佛山", 22.97350, 113.09060, 3.481),
            ("东平", "佛山", 22.96770, 113.12369, 5.305),
            ("文华公园", "佛山", 23.01457, 113.11902, 1.633),
            ("普君北路", "佛山", 23.03018, 113.11780, 2.635),
            ("叠滘", "佛山", 23.05073, 113.12207, 5.913),
            ("奇槎", "佛山", 23.00200, 113.09400, 4.335),
            ("三眼桥", "佛山", 23.09000, 113.15000, 4.969),
            ("芳村", "广州", 23.10128, 113.23058, 4.048),
            ("市二宫", "广州", 23.10884, 113.26475, 5.653),
            ("赤岗塔", "广州", 23.10477, 113.31878, 1.915),
            ("磨碟沙", "广州", 23.10120, 113.33625, 2.482),
            ("琶洲", "广州", 23.10129, 113.36223, 7.569),
            ("鱼珠", "广州", 23.10247, 113.42677, 4.432),
            ("黄埔", "广州", 23.09646, 113.43856, 7.990),
            ("埔南路", "广州", 23.10000, 113.51500, 3.306),
            ("陈家林路", "广州", 23.11500, 113.55200, 4.186),
            ("新塘", "广州", 23.13439, 113.59909, 0),
        ]),
}


def rebuild(city, lid):
    """按规格重建城际线路的站序与里程。"""
    spec = SPEC[(city, lid)]
    path = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(path, encoding="utf-8"))
    stations = {s["name"]: s for s in data["stations"]}
    line = data["lines"].get(lid)

    rows = spec["stations"]
    names = [r[0] for r in rows]
    coords = [(r[2], r[3]) for r in rows]

    # ---- 1. 站间里程 ----
    nexts = [r[4] for r in rows]
    if all(v is not None for v in nexts):
        tot = sum(nexts)
        if spec.get("length") and abs(tot - spec["length"]) > 1.0:
            print("  ⚠ 里程合计 %.3f 与官方 %.3f 有差" % (tot, spec["length"]))
    else:
        raw = [h(coords[i], coords[i + 1]) for i in range(len(coords) - 1)]
        target = spec.get("length") or (sum(raw) * 1.05)
        k = target / sum(raw)
        nexts = [round(r * k, 3) for r in raw] + [0]
        nexts[-1] = 0
        # 保留已给出的链式里程（混合场景）
        for i, r in enumerate(rows):
            if r[4] is not None:
                nexts[i] = r[4]

    # ---- 2. 站对象 ----
    if line is None:
        line = {"id": lid, "name": spec["name"], "color": spec["color"],
                "city": city, "direction": []}
        data["lines"][lid] = line
        print("  新建线路 %s" % lid)
    old = set()
    for d in line.get("direction") or []:
        for s in d.get("station") or []:
            old.add(s["name"])

    for i, (nm, ct, lat, lon, _nx) in enumerate(rows):
        st = stations.get(nm)
        if st is None:
            st = {"name": nm, "lat": lat, "lon": lon, "city": ct,
                  "otherNames": [], "lines": [], "link": []}
            data["stations"].append(st)
            stations[nm] = st
            print("  + %s %.5f,%.5f" % (nm, lat, lon))
        else:
            st["lat"], st["lon"] = lat, lon
        st["lines"] = [x for x in (st.get("lines") or []) if x.get("id") != lid]

    # ---- 3. 方向 ----
    def dir_list(order_idx):
        """按给定顺序列表生成方向对象。"""
        out = []
        for j, i in enumerate(order_idx):
            nm = rows[i][0]
            out.append({"name": nm,
                        "next": nexts[i] if j < len(order_idx) - 1 else 0,
                        "dwell_time": None, "city": rows[i][1]})
        return out

    base = (line.get("direction") or [{}])[0]
    fdir = dict(base)
    fdir.update({"id": "%s_0" % lid, "start": names[0], "end": names[-1],
                 "is_loop": False, "is_future": spec["future"],
                 "is_future_removed": False, "via_directions": [],
                 "station": dir_list(list(range(len(names))))})
    rdir = dict(base)
    rdir.update({"id": "%s_1" % lid, "start": names[-1], "end": names[0],
                 "is_loop": False, "is_future": spec["future"],
                 "is_future_removed": False, "via_directions": [],
                 "station": dir_list(list(range(len(names) - 1, -1, -1)))})
    for d in (fdir, rdir):
        d.pop("waypoints", None)
    line["direction"] = [fdir, rdir]
    line["name"] = spec["name"]
    line["color"] = spec["color"]
    line["special"] = True
    line.setdefault("city", city)

    for nm in names:
        st = stations[nm]
        st.setdefault("lines", [])
        st["lines"].append({"id": lid, "start": names[0], "end": names[-1]})
        st["lines"].append({"id": lid, "start": names[-1], "end": names[0]})

    # ---- 4. 清理孤立站 ----
    used = set()
    for L in data["lines"].values():
        for d in L.get("direction") or []:
            for s in d.get("station") or []:
                used.add(s["name"])
    for nm in old - used:
        st = stations.get(nm)
        if st is not None and not st.get("lines"):
            data["stations"] = [s for s in data["stations"] if s["name"] != nm]
            print("  - 清理 %s" % nm)

    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    tot = sum(nexts[:-1]) if len(nexts) > 1 else 0
    print("  = %s %s：%d 站 %.1f km" % (lid, spec["name"], len(names), tot))


def patch_rename(city, lid, old_name, new_name):
    """只改名（不动站序里程），用于 大石→大石东 / 坪山高铁站→坪山。"""
    path = os.path.join(MAP_DIR, "%s地铁.json" % city)
    data = json.load(open(path, encoding="utf-8"))
    line = data["lines"].get(lid)
    if not line:
        print("  无 %s" % lid)
        return
    hit = False
    for d in line.get("direction") or []:
        for s in d.get("station") or []:
            if s["name"] == old_name:
                s["name"] = new_name
                hit = True
    # 站点表：同名合并
    src = next((s for s in data["stations"] if s["name"] == old_name), None)
    dst = next((s for s in data["stations"] if s["name"] == new_name), None)
    if src:
        if dst:
            for x in src.get("lines") or []:
                if x not in dst.setdefault("lines", []):
                    dst["lines"].append(x)
            for x in line.get("direction") or []:
                for s in x.get("station") or []:
                    pass
            data["stations"] = [s for s in data["stations"] if s["name"] != old_name]
        else:
            src["name"] = new_name
    for d in line.get("direction") or []:
        d["start"] = new_name if d.get("start") == old_name else d.get("start")
        d["end"] = new_name if d.get("end") == old_name else d.get("end")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    print("  = %s %s → %s（%s）" % (lid, old_name, new_name, "已改" if hit else "未命中"))


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("city", nargs="?")
    ap.add_argument("lines", nargs="*")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--list", action="store_true")
    a = ap.parse_args()
    if a.list or (not a.city and not a.all):
        for (c, l), sp in SPEC.items():
            print("  %-4s %-6s %-14s %d 站" % (c, l, sp["name"], len(sp["stations"])))
        raise SystemExit(0)
    if a.all:
        for (c, l) in SPEC:
            print("== %s %s" % (c, l))
            rebuild(c, l)
        print("== 站名订正")
        patch_rename("广州", "DH", "大石", "大石东")
        patch_rename("深圳", "SD", "坪山高铁站", "坪山")
    else:
        for l in a.lines:
            if (a.city, l) not in SPEC:
                print("未知 %s %s" % (a.city, l))
                continue
            print("== %s %s" % (a.city, l))
            rebuild(a.city, l)
