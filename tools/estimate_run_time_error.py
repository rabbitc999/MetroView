#!/usr/bin/env python3
"""用实测数据估计区间运行时间模型误差，并识别疑似限速区间。

输入：
  - 地图 JSON / .bmetro(gzip)
  - 导出的实测会话 JSON（深圳地铁_实测会话_手机最新.json）

做法：
  1. 复用 compute_run_times.py 的手机端同款算法，得到每个区间的模型时间。
  2. 只取实测 RUN 样本，按“方向 + 起讫站”匹配，并用中位数作为该区间实测值。
  3. 计算 实测/模型 比值，用 MAD 修正 z-score 识别异常区间；
     map 中显式 speed_limits 的区间也直接标记为限速。
  4. 用正常区间比值的中位数作为校准系数 k，输出校准前后的误差指标。

用法：
  python tools/estimate_run_time_error.py <map.bmetro> <session.json> -o report.csv
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path

from compute_run_times import (extract_rows, make_dir_key, load_json,
                               compute_segment_time, DEFAULT_FORMATION,
                               DEFAULT_POWER_KW, DEFAULT_BRAKE_DECEL)


def build_group_to_dir_key(doc: dict) -> dict[str, str]:
    """复刻 MetroV2ViewModel.targets(RUN) 的 group 字符串，并映射到方向键。"""
    mapping = {}
    for line_id, line in (doc.get("lines") or {}).items():
        name = line.get("name") or line_id
        for index, direction in enumerate(line.get("direction") or []):
            stations = direction.get("station") or []
            start = direction.get("start") or (stations[0].get("name", "") if stations else "")
            end = direction.get("end") or (stations[-1].get("name", "") if stations else "")
            dir_id = direction.get("id") or f"{line_id}-{index + 1}"
            group = f"{name} · 开往 {end}（{dir_id}）"
            mapping[group] = make_dir_key(line_id, start, end)
    return mapping


def load_measured(path: Path) -> list[dict]:
    """读取实测运行时间样本。"""
    data = json.loads(path.read_text(encoding="utf-8"))
    return data["samples"] if isinstance(data, dict) and "samples" in data else data


def stats(measured: list[float], predicted: list[float]) -> dict:
    """统计实测与预测时间的误差指标。"""
    if not measured:
        return {"n": 0}
    errors = [p - m for m, p in zip(measured, predicted)]
    abs_errors = [abs(e) for e in errors]
    rel_errors = [abs(e) / m for m, e in zip(measured, errors) if m > 0]
    return {
        "n": len(measured),
        "mae": statistics.fmean(abs_errors),
        "rmse": math.sqrt(statistics.fmean(e * e for e in errors)),
        "mape": 100 * statistics.fmean(rel_errors) if rel_errors else float("nan"),
        "medae": statistics.median(abs_errors),
        "bias": statistics.fmean(errors),
    }


def fmt(value: float) -> str:
    """把数值格式化为固定小数位，NaN 输出为 nan。"""
    return "nan" if isinstance(value, float) and math.isnan(value) else f"{value:.3f}"


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser(description="用实测数据估计区间时间模型误差")
    parser.add_argument("map", type=Path, help="地图 JSON / .bmetro")
    parser.add_argument("measured", type=Path, help="实测会话 JSON")
    parser.add_argument("-o", "--output", type=Path, help="逐区间报告 CSV")
    parser.add_argument("--summary", type=Path, help="汇总文本路径")
    parser.add_argument("--z-threshold", type=float, default=3.5,
                        help="MAD 修正 z-score 异常阈值（默认 3.5）")
    parser.add_argument("--ratio-threshold", type=float, default=1.5,
                        help="实测/模型 比值超过该值直接视为疑似限速（默认 1.5）")
    args = parser.parse_args()

    doc = load_json(args.map)
    measured_samples = load_measured(args.measured)
    group_to_dir = build_group_to_dir_key(doc)

    # 显式限速规则
    limited_keys = set()
    for rule in doc.get("speed_limits") or []:
        limited_keys.add((rule.get("direction_key", ""),
                          rule.get("from_station", ""),
                          rule.get("to_station", "")))

    # 模型结果
    model_rows = extract_rows(doc)
    model = {(r.direction_key, r.from_station, r.to_station): r for r in model_rows
             if r.source == "model"}

    # 实测按区间聚合（中位数）
    measured_by_key = defaultdict(list)
    skipped = 0
    for sample in measured_samples:
        target = sample.get("target") or {}
        if target.get("kind") != "RUN":
            continue
        dir_key = group_to_dir.get(target.get("group"))
        label = target.get("label") or ""
        if " → " not in label or not dir_key:
            skipped += 1
            continue
        from_station, to_station = label.split(" → ", 1)
        key = (dir_key, from_station, to_station)
        if key in model:
            measured_by_key[key].append(float(sample["seconds"]))
        else:
            skipped += 1

    if not measured_by_key:
        print("没有可匹配的实测区间")
        return 1

    records = []
    for key, values in measured_by_key.items():
        row = model[key]
        measured_median = statistics.median(values)
        ratio = measured_median / row.seconds if row.seconds > 0 else float("nan")
        records.append({
            "key": key, "row": row, "measured": measured_median,
            "samples": len(values), "ratio": ratio,
        })

    ratios = [r["ratio"] for r in records if math.isfinite(r["ratio"])]
    median_ratio = statistics.median(ratios)
    mad = statistics.median([abs(r - median_ratio) for r in ratios])
    for record in records:
        ratio = record["ratio"]
        z = abs(0.6745 * (ratio - median_ratio) / mad) if mad > 0 else 0.0
        explicit = record["key"] in limited_keys
        suspected = explicit or z > args.z_threshold or ratio > args.ratio_threshold
        record["z"] = z
        record["limited"] = explicit
        record["suspected"] = suspected

    normal = [r for r in records if not r["suspected"]]
    abnormal = [r for r in records if r["suspected"]]
    calibration = statistics.median([r["ratio"] for r in normal]) if normal else median_ratio

    for record in records:
        raw_error = record["measured"] - record["row"].seconds
        calibrated = record["row"].seconds * calibration
        calibrated_error = record["measured"] - calibrated
        record["raw_error"] = raw_error
        record["calibrated"] = calibrated
        record["calibrated_error"] = calibrated_error

    output = args.output or args.measured.with_name("深圳地铁_区间时间_误差分析.csv")
    with output.open("w", newline="", encoding="utf-8-sig") as f:
        writer = csv.writer(f)
        writer.writerow(["线路ID", "线路名称", "方向键", "起点站", "终点站", "距离(km)",
                         "限速(km/h)", "模型秒数", "实测中位数秒数", "样本数", "实测/模型",
                         "修正z值", "显式限速", "疑似限速/异常", "原始误差(秒)",
                         "校准系数", "校准后预测(秒)", "校准后误差(秒)", "校准后相对误差(%)"])
        for r in records:
            row = r["row"]
            rel = 100 * abs(r["calibrated_error"]) / r["measured"] if r["measured"] > 0 else float("nan")
            writer.writerow([
                row.line_id, row.line_name, row.direction_key,
                row.from_station, row.to_station,
                "" if row.distance_km is None else f"{row.distance_km:.6f}",
                f"{row.speed_kmh:.0f}", f"{row.seconds:.3f}", f"{r['measured']:.3f}",
                r["samples"], f"{r['ratio']:.4f}", f"{r['z']:.2f}",
                "是" if r["limited"] else "否", "是" if r["suspected"] else "否",
                f"{r['raw_error']:.3f}", f"{calibration:.4f}",
                f"{r['calibrated']:.3f}", f"{r['calibrated_error']:.3f}", fmt(rel),
            ])

    raw_all = stats([r["measured"] for r in records], [r["row"].seconds for r in records])
    raw_normal = stats([r["measured"] for r in normal], [r["row"].seconds for r in normal])
    calibrated_all = stats([r["measured"] for r in records], [r["calibrated"] for r in records])
    calibrated_normal = stats([r["measured"] for r in normal], [r["calibrated"] for r in normal])
    abnormal_ratio = statistics.fmean([r["ratio"] for r in abnormal]) if abnormal else float("nan")

    lines = [
        "深圳地铁区间运行时间误差估计",
        "==============================",
        f"匹配区间数：{len(records)}（另有 {skipped} 条样本未匹配）",
        f"疑似限速/异常区间：{len(abnormal)} 个，平均实测/模型比值：{fmt(abnormal_ratio)}",
        f"正常区间：{len(normal)} 个",
        f"全局比值中位数：{median_ratio:.4f}，MAD：{mad:.4f}",
        f"校准系数 k（正常区间比值中位数）：{calibration:.4f}",
        "",
        "原始模型（未校准）：",
        f"  全部区间  MAE={fmt(raw_all['mae'])}s  RMSE={fmt(raw_all['rmse'])}s  MAPE={fmt(raw_all['mape'])}%  Bias={fmt(raw_all['bias'])}s",
        f"  正常区间  MAE={fmt(raw_normal['mae'])}s  RMSE={fmt(raw_normal['rmse'])}s  MAPE={fmt(raw_normal['mape'])}%  Bias={fmt(raw_normal['bias'])}s",
        "",
        f"校准后（模型时间 × {calibration:.4f}）：",
        f"  全部区间  MAE={fmt(calibrated_all['mae'])}s  RMSE={fmt(calibrated_all['rmse'])}s  MAPE={fmt(calibrated_all['mape'])}%  Bias={fmt(calibrated_all['bias'])}s",
        f"  正常区间  MAE={fmt(calibrated_normal['mae'])}s  RMSE={fmt(calibrated_normal['rmse'])}s  MAPE={fmt(calibrated_normal['mape'])}%  Bias={fmt(calibrated_normal['bias'])}s",
        "",
        "说明：地图中没有显式 speed_limits，疑似限速区间由 MAD 修正 z-score > 3.5 或 实测/模型 > 1.5 判定。",
    ]
    summary_text = "\n".join(lines)
    summary_path = args.summary or args.measured.with_name("深圳地铁_区间时间_误差汇总.txt")
    summary_path.write_text(summary_text, encoding="utf-8")
    print(summary_text)
    print(f"\n逐区间报告：{output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
