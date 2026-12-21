# -*- coding: utf-8 -*-
"""给三条延伸段的未来方向补 run_time_seconds（用项目自带 TrainTimeCalculator 模型）。

前置：先跑
    python tools/compute_run_times.py <json> --only-model --json tools/out/run_times.json
再跑本脚本。只补缺失的站，已有值不动。
"""

import io
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JSON_PATH = os.path.join(ROOT, "app", "src", "main", "assets", "map", "深圳地铁.json")
RT_PATH = os.path.join(ROOT, "tools", "out", "run_times.json")

TARGET_DIRS = {"SZ10_2", "SZ10_3", "SZ11_2", "SZ11_3", "SZ6_Z_2", "SZ6_Z_3"}


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    with io.open(JSON_PATH, encoding="utf-8") as fp:
        data = json.load(fp)
    with io.open(RT_PATH, encoding="utf-8") as fp:
        rows = json.load(fp)

    table = {}
    for r in rows:
        table[(r["direction_id"], r["from_station"])] = r

    filled = 0
    for line in data["lines"].values():
        for dr in line["direction"]:
            if dr["id"] not in TARGET_DIRS:
                continue
            sts = dr["station"]
            for i, st in enumerate(sts):
                if i == len(sts) - 1:
                    continue
                if st.get("run_time_seconds") is not None:
                    continue
                row = table.get((dr["id"], st["name"]))
                if not row:
                    print("  ! 模型缺 %s / %s" % (dr["id"], st["name"]))
                    continue
                st["run_time_seconds"] = round(row["seconds"], 3)
                st["run_time_source"] = "model"
                if row.get("raw_run_time") is not None:
                    st["base_run_time_seconds"] = round(row["raw_run_time"], 6)
                filled += 1

    with io.open(JSON_PATH, "w", encoding="utf-8", newline="\n") as fp:
        fp.write(json.dumps(data, ensure_ascii=False, indent=2))
    print("补了 %d 个区间的运行时间" % filled)
    return 0


if __name__ == "__main__":
    sys.exit(main())
