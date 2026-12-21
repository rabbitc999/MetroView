#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把「计价系统」写进五城数据：price.systems + lines[].fare_system。

为什么要有这一层
----------------
一条「线网」里其实并存好几套互不相通的票价体系：

  * 城市轨道          按里程阶梯，全网合并计费（一张票坐到底）
  * 珠三角城际        国家发改委规则：公布票价 0.66 元/公里，不足 9 km 按 5 元起步；
                      同系统内连续乘车合并，跨系统各自收一次起步价
  * 北京市郊铁路      与城市轨道同一张阶梯表，但**各线单独计价**（不与地铁合并）
  * 国铁城际（京雄这类）400 km/h 动车组二等座 ≈ 0.45 元/公里
  * 有轨电车/云巴      单一票价 2 元（北京西郊线/亦庄T1 是 3 元起、超 6 km 4 元）

以前这些全靠 price.specialLines 一条条硬编码，只能表达「这条线多少钱」，
表达不了「两条城际连着坐要不要合并」。现在交给 systems：
每条线用 fare_system 挂到某个系统，系统自己决定 combine。

跑法
----
    python tools/apply_fare_systems.py            # 写盘
    python tools/apply_fare_systems.py --check    # 只校验不写
"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")

# ---------------------------------------------------------------- 系统定义

METRO = {"id": "metro", "name": "地铁", "mode": "ladder", "combine": True,
         "note": "城市轨道，按里程阶梯，全网合并计费"}

# 广东城际：公布票价 0.66 元/km（执行价九折 ≈ 0.594），不足 9 km 收 5 元起步
INTERCITY = {"id": "intercity", "name": "城际铁路", "mode": "perKm",
             "baseFare": 0, "ratePerKm": 0.66, "minFare": 5, "roundTo": 0,
             "combine": True,
             "note": "广东城际公布票价 0.66 元/公里，不足 9 公里按 5 元起步；"
                     "同系统内连续乘车合并，跨系统分开计费"}

# 国铁城际（京雄这类 350~400 km/h 动车组）
RAIL = {"id": "rail", "name": "国铁城际", "mode": "perKm",
        "baseFare": 0, "ratePerKm": 0.45, "minFare": 5, "roundTo": 0,
        "combine": True,
        "note": "国铁动车组二等座约 0.45 元/公里，实际按里程递远递减"}

# 北京市郊铁路：与城市轨道同一张阶梯表，但各线单独计价
SUBURBAN_BJ = {"id": "suburban", "name": "市郊铁路", "mode": "ladder",
               "combine": False,
               "segments": [
                   {"rangeStart": 0, "rangeEnd": 6, "fare": 3},
                   {"rangeStart": 6, "rangeEnd": 12, "fare": 4},
                   {"rangeStart": 12, "rangeEnd": 22, "fare": 5},
                   {"rangeStart": 22, "rangeEnd": 32, "fare": 6},
               ],
               "linearExtension": {"threshold": 32, "baseFare": 6,
                                   "ratePerKm": 0.05},
               "note": "6 公里内 3 元，6~12 公里 4 元，12~22 公里 5 元，"
                       "22~32 公里 6 元，32 公里以上每 1 元可乘 20 公里；各线单独计价"}

# 金山铁路：上海南—金山卫 56.4 km 全程 10 元，市域补贴价
SUBURBAN_SH = {"id": "suburban", "name": "市域铁路", "mode": "perKm",
               "baseFare": 3, "ratePerKm": 0.125, "minFare": 3, "roundTo": 0,
               "combine": True,
               "note": "金山铁路 3 元起价，上海南—金山卫 56.4 公里全程 10 元"}

TRAM_FLAT = {"id": "tram", "name": "有轨电车", "mode": "flat",
             "baseFare": 2, "combine": False,
             "note": "有轨电车/云巴一票制 2 元，跨系统不合并"}

TRAM_BJ = {"id": "tram", "name": "有轨电车", "mode": "ladder", "combine": False,
           "segments": [
               {"rangeStart": 0, "rangeEnd": 6, "fare": 3},
               {"rangeStart": 6, "rangeEnd": 999, "fare": 4},
           ],
           "note": "西郊线/亦庄T1 3 元起价，6 公里以上 4 元"}

# ---------------------------------------------------------------- 城市配置

CITY_SYSTEMS = {
    "北京地铁.json": [METRO, SUBURBAN_BJ, TRAM_BJ, RAIL],
    "上海地铁.json": [METRO, SUBURBAN_SH, TRAM_FLAT],
    "广州地铁.json": [METRO, INTERCITY, TRAM_FLAT],
    "深圳地铁.json": [METRO, INTERCITY, TRAM_FLAT],
    "合肥地铁.json": [METRO],
}

LINE_SYSTEMS = {
    "北京地铁.json": {"S2": "suburban", "FZX": "suburban", "HMX": "suburban",
                      "TMX": "suburban", "R1": "rail",
                      "XJ": "tram", "YT1": "tram"},
    "上海地铁.json": {"JSR": "suburban", "SJT1": "tram", "SJT2": "tram"},
    "广州地铁.json": {"SSGZ": "intercity", "GFZ": "intercity",
                      "GFXH": "intercity", "DH": "intercity",
                      "FD": "intercity", "GQ": "intercity",
                      "GH": "intercity", "FB": "intercity",
                      "THZ1": "tram", "THP1": "tram", "THP2": "tram"},
    "深圳地铁.json": {"SS": "intercity", "SSJQ": "intercity", "SD": "intercity",
                      "SD2": "intercity", "SH": "intercity", "ZZ": "intercity",
                      "LH": "tram", "SZYB1": "tram"},
    "合肥地铁.json": {},
}

# 这些线原来靠 specialLines 的「一票制」硬编码，现在交给 tram/suburban 系统，
# 留在 specialLines 里会和系统规则打架（两套规则谁先命中看运气）。
DROP_SPECIAL_LINES = {
    "北京地铁.json": {"XJ", "YT1"},
    "上海地铁.json": {"SJT1", "SJT2", "JSR"},
    "广州地铁.json": {"THZ1", "THP1", "THP2"},
    "深圳地铁.json": {"LH"},
    "合肥地铁.json": set(),
}


def apply(fname, check):
    """对单份城市地图应用票价系统规则，并可选只做检查。"""
    path = os.path.join(MAP_DIR, fname)
    raw = open(path, encoding="utf-8").read()
    data = json.loads(raw)
    # 保持原文件的排版风格：四城是单空格缩进，合肥是紧凑单行
    pretty = "\n " in raw[:200]
    fmt = dict(ensure_ascii=False, indent=1) if pretty else dict(ensure_ascii=False, separators=(",", ":"))

    price = data.setdefault("price", {})
    systems = CITY_SYSTEMS[fname]
    ids = {s["id"] for s in systems}
    assert "metro" in ids, f"{fname}: 必须要有一个 metro 系统"

    # 系统表决定分段结算：线路靠 fare_system 引用，未配置的留在 metro 系统。
    price["systems"] = systems
    price["mergeAcrossSystems"] = False   # 跨系统一律分开结算

    # 名单里的线路必须真实存在（防手滑写错 id 后静默回落到地铁阶梯）
    missing = [lid for lid in LINE_SYSTEMS[fname] if lid not in data["lines"]]
    assert not missing, f"{fname}: LINE_SYSTEMS 里有不存在的线路 {missing}"

    # 线路挂系统
    assigned = {}
    for lid, line in data["lines"].items():
        sys_id = LINE_SYSTEMS[fname].get(lid, "metro")
        assert sys_id in ids, f"{fname}: {lid} 引用了不存在的系统 {sys_id}"
        line["fare_system"] = sys_id
        assigned[lid] = sys_id

    # 清掉与系统规则冲突的 specialLines
    drop = DROP_SPECIAL_LINES[fname]
    before = len(price.get("specialLines") or [])
    if price.get("specialLines"):
        price["specialLines"] = [s for s in price["specialLines"]
                                 if s.get("line") not in drop]
    after = len(price.get("specialLines") or [])

    # 校验：specialLines 里的线必须真实存在
    for s in price.get("specialLines") or []:
        assert s.get("line") in data["lines"], f"{fname}: specialLines 引用了不存在的 {s.get('line')}"

    tag = " [check]" if check else ""
    print(f"{fname}{tag}: {len(systems)} 个系统, "
          f"{sum(1 for v in assigned.values() if v != 'metro')} 条非地铁线, "
          f"specialLines {before}→{after}")

    if not check:
        with open(path, "w", encoding="utf-8") as f:
            f.write(json.dumps(data, **fmt))


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    check = "--check" in sys.argv
    for fname in CITY_SYSTEMS:
        apply(fname, check)


if __name__ == "__main__":
    main()
