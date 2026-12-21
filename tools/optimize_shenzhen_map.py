#!/usr/bin/env python3
"""基于深圳地铁实测数据和公开运营资料，生成优化版深圳地铁地图。

输入：
  - 手机导出的深圳地铁.bmetro（保留 transfers 等完整字段）
  - 深圳地铁_实测会话_手机最新.json
  - 手机内旧实测地图（用于合并历史 run_time_seconds）

输出：
  - 深圳地铁_优化版.bmetro          推荐版本：实测 + 未实测区间按校准系数补全
  - 深圳地铁_优化版.json            同一份数据的明文 JSON
  - 深圳地铁_优化版_仅实测.bmetro   保守版本：只写入实测/历史实测值
  - 深圳地铁_优化说明.txt            优化说明与资料来源
  - 深圳地铁_优化变更明细.csv        逐区间变更来源与数值

核心原则：
  1. 最新实测 RUN 样本的区间中位数优先。
  2. 旧实测地图中未被新样本覆盖的区间作为历史实测保留。
  3. 疑似限速/异常区间不改写为理论模型，直接采用实测中位数，并在报告中标记。
  4. 未实测区间用正常区间的线路校准系数 × 模型时间补全，避免全局低估。
  5. 票价、线路最高速度、换乘时间、重点线路行车间隔按公开资料修正。
"""

from __future__ import annotations

import argparse
import csv
import gzip
import json
import math
import statistics
import sys
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path
from typing import Any

from compute_run_times import extract_rows, load_json, make_dir_key
from estimate_run_time_error import build_group_to_dir_key, load_measured, stats

PROJECT_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_EXPORT = PROJECT_ROOT / "exports" / "2026-11-29"
WEEKDAY = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday"]
WEEKEND = ["Saturday", "Sunday"]

SOURCES = [
    "深圳地铁票价及相关政策（深圳地铁官网）：https://www.szmc.net/shentieyunying/yunyingzixun/piaowuxinxi/piaowuzhishi",
    "深圳市发改委 2025 年新线网票价表通知：https://fgw.sz.gov.cn/fzgggz/jgzcgl/zysphfwjg/content/post_12331142.html",
    "深圳市交通运输局：6 号线支线二期列车最高运行时速 120 公里：https://jtys.sz.gov.cn/zwgk/jtzx/cxtx/content/post_12064029.html",
    "深圳地铁 6 号线支线二期环评公告：设计最高运行速度 120 km/h：https://www.szmc.net/home/xinwenzhongxin/gongsigonggao/202005/80696.html",
    "深圳特区报：2025 年 3/6/11/14 号线高峰间隔压缩：https://sztqb.sznews.com/attachment/pdf/202506/30/42fcf309-6976-4770-9ca4-fb8f95e3ca09.pdf",
]


def write_text(path: Path, text: str) -> None:
    """创建父目录并写出文本文件。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def write_json(path: Path, doc: dict[str, Any]) -> None:
    """以 UTF-8 缩进格式写出 JSON 文件。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(doc, ensure_ascii=False, indent=2), encoding="utf-8")


def write_bmetro(path: Path, doc: dict[str, Any]) -> None:
    """以 gzip 压缩的紧凑 JSON 写出地图文件。"""
    raw = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(gzip.compress(raw, compresslevel=9, mtime=0))


def is_number(value: Any) -> bool:
    """判断值是否为可参与计算的有限数值。"""
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(float(value))


def direction_key(line_id: str, direction: dict[str, Any], stations: list[dict[str, Any]]) -> str:
    """由线路与方向起终点生成唯一方向键。"""
    start = direction.get("start") or (stations[0].get("name") if stations else "")
    end = direction.get("end") or (stations[-1].get("name") if stations else "")
    return make_dir_key(line_id, start, end)


def build_pair_index(doc: dict[str, Any]) -> dict[tuple[str, str, str], tuple[str, int, int, dict[str, Any]]]:
    """区间键 → (线路ID, 方向下标, 起点站下标, 方向对象)。"""
    index: dict[tuple[str, str, str], tuple[str, int, int, dict[str, Any]]] = {}
    for line_id, line in (doc.get("lines") or {}).items():
        for dir_idx, direction in enumerate(line.get("direction") or []):
            stations = direction.get("station") or []
            if len(stations) < 2:
                continue
            key = direction_key(line_id, direction, stations)
            pairs = [(i, i + 1) for i in range(len(stations) - 1)]
            if direction.get("is_loop"):
                pairs.append((len(stations) - 1, 0))
            for from_idx, to_idx in pairs:
                src = stations[from_idx] or {}
                dst = stations[to_idx] or {}
                index[(key, src.get("name", ""), dst.get("name", ""))] = (
                    line_id, dir_idx, from_idx, direction
                )
    return index


def build_direction_to_line(doc: dict[str, Any]) -> dict[str, str]:
    """建立方向键到线路 ID 的映射，便于规则索引。"""
    result: dict[str, str] = {}
    for line_id, line in (doc.get("lines") or {}).items():
        for direction in line.get("direction") or []:
            dir_id = direction.get("id")
            if dir_id:
                result[str(dir_id)] = line_id
    return result


def normalize_line(token: str, dir_to_line: dict[str, str]) -> str:
    """把线路/方向标识归一到线路 ID。"""
    token = (token or "").strip()
    return dir_to_line.get(token, token)


def clear_run_times(doc: dict[str, Any]) -> None:
    """清除线路方向上已有的运行时间，便于重新写入。"""
    for line in (doc.get("lines") or {}).values():
        for direction in line.get("direction") or []:
            for station in direction.get("station") or []:
                station.pop("run_time_seconds", None)
                station.pop("run_time_source", None)
                station.pop("run_time_calibration_factor", None)
                station.pop("run_time_anomaly", None)


def apply_speed_updates(doc: dict[str, Any]) -> list[str]:
    """按线路更新限速配置，避免重复条目。"""
    changes: list[str] = []
    expected = {
        "SZ1": 80, "SZ2_8": 80, "SZ3": 100, "SZ4": 80, "SZ5": 80,
        "SZ6": 100, "SZ6_Z": 120, "SZ7": 80, "SZ9": 80, "SZ10": 80,
        "SZ11": 120, "SZ12": 80, "SZ13": 100, "SZ14": 120, "SZ16": 80,
        "SZ20": 120,
    }
    for line_id, speed in expected.items():
        line = (doc.get("lines") or {}).get(line_id)
        if not line:
            continue
        old = line.get("maxspeed")
        if old != speed:
            changes.append(f"{line_id} {line.get('name') or line_id} maxspeed {old} → {speed}")
        line["maxspeed"] = speed
    return changes


def apply_operation_and_price(doc: dict[str, Any]) -> list[str]:
    """把运营参数与票价配置写入地图文档。"""
    changes: list[str] = []
    params = doc.setdefault("operation_params", {})
    old_transfer = params.get("inner_transfer_time")
    if old_transfer != 180:
        changes.append(f"inner_transfer_time {old_transfer} → 180（实测换乘中位数约 178 秒）")
    params.update({
        "inner_transfer_time": 180,
        "dwell_time": 45,
        "out_station_transfer_time": 600,
        "entry_time": 120,
    })

    price = doc.setdefault("price", {})
    segments = []
    start = 0.0
    fare = 2
    while start < 80:
        if start < 4:
            step = 4
        elif start < 12:
            step = 4
        elif start < 24:
            step = 6
        else:
            step = 8
        end = start + step
        segments.append({
            "rangeStart": round(start, 1),
            "rangeEnd": round(end, 1),
            "fare": fare,
        })
        start = end
        fare += 1
    price.update({
        "currency": "CNY",
        "pricingType": "distance",
        "segments": segments,
        "linearExtension": {
            "threshold": 24,
            "baseFare": 6,
            "ratePerKm": 0.125,
        },
        "transferDiscount": {
            "enabled": False,
            "discount_amount": 0,
            "time_limit_minutes": 0,
        },
        "specialLines": [],
        "fare_cap": 14,
        "default_fare": 2,
    })
    changes.append("price.segments 改为官方阶梯：0-4km 2元；4-12km 每4km+1元；12-24km 每6km+1元；>24km 每8km+1元")
    return changes


def make_headway(line_id: str, start: str, end: str, seconds: int, days: list[str]) -> dict[str, Any]:
    """构造一条发车间隔时段规则。"""
    return {
        "line_id": line_id,
        "start_time": start,
        "end_time": end,
        "interval_seconds": seconds,
        "days": list(days),
    }


def apply_headway_updates(doc: dict[str, Any]) -> list[str]:
    """将发车间隔规则写回线路文档并去重。"""
    rules = list(doc.get("headway_rules") or [])
    updates: dict[str, list[dict[str, Any]]] = {}

    def existing(line_id: str) -> list[dict[str, Any]]:
        """返回指定线路已有的发车间隔规则。"""
        return [r for r in rules if r.get("line_id") == line_id]

    # 1 号线：官方披露工作日早高峰最小间隔 1′55″。
    one = existing("SZ1")
    for rule in one:
        if rule.get("days") == WEEKDAY and rule.get("start_time") == "07:00":
            rule["interval_seconds"] = 115
    updates["SZ1"] = one

    # 6 号线：2025 新版工作日早高峰最小间隔 2′20″。
    six = existing("SZ6")
    for rule in six:
        if rule.get("days") == WEEKDAY and rule.get("start_time") == "07:00":
            rule["interval_seconds"] = 140
    updates["SZ6"] = six

    # 11 号线：早高峰前海湾—福田区段压缩至 2 分钟；地图按线路级近似。
    eleven = existing("SZ11")
    for rule in eleven:
        if rule.get("days") == WEEKDAY and rule.get("start_time") == "07:00":
            rule["interval_seconds"] = 120
    updates["SZ11"] = eleven

    # 14 号线：超高峰 2′20″；晚高峰当前数据已优于公开值，保留。
    fourteen = existing("SZ14")
    for rule in fourteen:
        if rule.get("days") == WEEKDAY and rule.get("start_time") == "07:00":
            rule["interval_seconds"] = 140
    updates["SZ14"] = fourteen

    # 16 / 20 号线：公开资料高峰 6′/10′，平峰 10′/16′。
    updates["SZ16"] = [
        make_headway("SZ16", "07:00", "09:00", 360, WEEKDAY),
        make_headway("SZ16", "09:00", "17:00", 600, WEEKDAY),
        make_headway("SZ16", "17:00", "19:00", 360, WEEKDAY),
        make_headway("SZ16", "19:00", "22:00", 600, WEEKDAY),
        make_headway("SZ16", "06:00", "22:00", 600, WEEKEND),
    ]
    updates["SZ20"] = [
        make_headway("SZ20", "07:00", "09:00", 600, WEEKDAY),
        make_headway("SZ20", "09:00", "17:00", 960, WEEKDAY),
        make_headway("SZ20", "17:00", "19:00", 600, WEEKDAY),
        make_headway("SZ20", "19:00", "22:00", 960, WEEKDAY),
        make_headway("SZ20", "07:00", "22:00", 960, WEEKEND),
    ]

    kept = [r for r in rules if r.get("line_id") not in updates]
    for line_id, new_rules in updates.items():
        kept.extend(new_rules)
    doc["headway_rules"] = kept
    return [
        "headway_rules 修正：1号线高峰 115s；6/14号线早高峰 140s；11号线早高峰 120s；16号线 360/600s；20号线 600/960s",
        "注：11 号线 2 分钟间隔仅覆盖部分区段，地图按线路级近似，已在说明中标出。",
    ]


def aggregate_run_samples(
    doc: dict[str, Any], samples: list[dict[str, Any]]
) -> tuple[dict[tuple[str, str, str], float], dict[tuple[str, str, str], int], int]:
    """按方向键聚合运行时间样本，用于标定同一区间的多份观测。"""
    group_to_dir = build_group_to_dir_key(doc)
    model_keys = {
        (r.direction_key, r.from_station, r.to_station)
        for r in extract_rows(doc)
        if r.source == "model"
    }
    buckets: dict[tuple[str, str, str], list[float]] = defaultdict(list)
    skipped = 0
    for sample in samples:
        target = sample.get("target") or {}
        if target.get("kind") != "RUN":
            continue
        dir_key = group_to_dir.get(target.get("group"))
        label = target.get("label") or ""
        if not dir_key or " → " not in label or not is_number(sample.get("seconds")):
            skipped += 1
            continue
        from_station, to_station = label.split(" → ", 1)
        key = (dir_key, from_station, to_station)
        if key in model_keys:
            buckets[key].append(float(sample["seconds"]))
        else:
            skipped += 1
    measured = {key: statistics.median(values) for key, values in buckets.items()}
    counts = {key: len(values) for key, values in buckets.items()}
    return measured, counts, skipped


def aggregate_transfer_samples(
    doc: dict[str, Any], samples: list[dict[str, Any]]
) -> dict[tuple[str, str, str], float]:
    """按换乘站与线路对聚合换乘时间样本。"""
    dir_to_line = build_direction_to_line(doc)
    buckets: dict[tuple[str, str, str], list[float]] = defaultdict(list)
    for sample in samples:
        target = sample.get("target") or {}
        if target.get("kind") != "TRANSFER":
            continue
        station = target.get("group") or ""
        label = target.get("label") or ""
        if not station or " → " not in label or not is_number(sample.get("seconds")):
            continue
        raw_from, raw_to = label.split(" → ", 1)
        key = (station, normalize_line(raw_from, dir_to_line), normalize_line(raw_to, dir_to_line))
        buckets[key].append(float(sample["seconds"]))
    return {key: statistics.median(values) for key, values in buckets.items()}


def apply_transfer_updates(
    doc: dict[str, Any], measured_transfers: dict[tuple[str, str, str], float]
) -> list[str]:
    """把校准后的换乘时间写回 transfers 配置。"""
    updated = 0
    for rule in doc.get("transfers") or []:
        station = rule.get("station") or ""
        raw_from = rule.get("from") or ""
        raw_to = rule.get("to") or ""
        key = (station, raw_from, raw_to)
        reverse_key = (station, raw_to, raw_from)
        value = measured_transfers.get(key)
        if value is None:
            value = measured_transfers.get(reverse_key)
        if value is not None:
            rule["time"] = round(value, 3)
            rule["updated_from_measurement"] = True
            updated += 1
    return [f"transfers 中 {updated} 条换乘规则采用实测中位数（未覆盖方向沿用原规则或同站反向实测值）"]


def calibrate(
    doc: dict[str, Any], measured: dict[tuple[str, str, str], float]
) -> tuple[dict[tuple[str, str, str], float], dict[str, float], float, list[dict[str, Any]], dict[str, Any]]:
    """对整份地图执行运行时间/换乘时间校准，返回统计信息。"""
    rows = [r for r in extract_rows(doc) if r.source == "model"]
    model = {(r.direction_key, r.from_station, r.to_station): r for r in rows}
    ratios: dict[tuple[str, str, str], float] = {}
    detail: dict[tuple[str, str, str], dict[str, Any]] = {}
    for key, value in measured.items():
        row = model.get(key)
        if not row or row.seconds <= 0:
            continue
        ratio = value / row.seconds
        ratios[key] = ratio
        detail[key] = {"row": row, "measured": value, "ratio": ratio}

    values = sorted(ratios.values())
    if not values:
        raise RuntimeError("没有可用于校准的实测区间")
    median_ratio = statistics.median(values)
    mad = statistics.median([abs(v - median_ratio) for v in values])
    anomalies: list[dict[str, Any]] = []
    abnormal_keys: set[tuple[str, str, str]] = set()
    for key, info in detail.items():
        ratio = info["ratio"]
        z = abs(0.6745 * (ratio - median_ratio) / mad) if mad > 0 else 0.0
        info["z"] = z
        suspected = z > 3.5 or ratio > 1.5
        info["suspected"] = suspected
        if suspected:
            abnormal_keys.add(key)
            anomalies.append({
                "direction_key": key[0],
                "from": key[1],
                "to": key[2],
                "ratio": ratio,
                "z": z,
                "model_seconds": info["row"].seconds,
                "measured_seconds": info["measured"],
            })

    by_line: dict[str, list[float]] = defaultdict(list)
    for key, info in detail.items():
        if key not in abnormal_keys:
            by_line[key[0].split("|", 1)[0]].append(info["ratio"])
    global_k = statistics.median([r for rs in by_line.values() for r in rs])
    line_k = {line: statistics.median(rs) for line, rs in by_line.items()}
    summary = {
        "n": len(detail),
        "abnormal": len(anomalies),
        "median_ratio": median_ratio,
        "mad": mad,
        "global_k": global_k,
        "by_line_k": line_k,
    }
    return line_k, line_k, global_k, anomalies, summary


def effective_k(line_id: str, line_k: dict[str, float], global_k: float) -> float:
    """取线路专属校准系数，未配置时回落到全局系数。"""
    return line_k.get(line_id, global_k)


def write_run_times(
    doc: dict[str, Any],
    measured: dict[tuple[str, str, str], float],
    measured_counts: dict[tuple[str, str, str], int],
    old_measured: dict[tuple[str, str, str], float],
    line_k: dict[str, float],
    global_k: float,
    anomalies: list[dict[str, Any]],
    fill_unmeasured: bool,
) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """把校准后的运行时间写回地图文档。"""
    clear_run_times(doc)
    pair_index = build_pair_index(doc)
    model = {
        (r.direction_key, r.from_station, r.to_station): r
        for r in extract_rows(doc) if r.source == "model"
    }
    # 个别方向缺少 next 距离，但反向区间有实测值；用反向实测补缺。
    reverse_keys = {
        (line_id, from_name, to_name): key
        for key, (line_id, _, _, _) in pair_index.items()
        for from_name, to_name in [(key[1], key[2])]
    }
    anomaly_keys = {(a["direction_key"], a["from"], a["to"]) for a in anomalies}
    rows: list[dict[str, Any]] = []
    counters = Counter()

    all_keys = set(measured) | set(old_measured)
    if fill_unmeasured:
        all_keys |= set(pair_index)

    for key in sorted(all_keys):
        meta = pair_index.get(key)
        if not meta:
            counters["unmatched"] += 1
            continue
        line_id, _, station_idx, direction = meta
        station = (direction.get("station") or [])[station_idx]
        from_station, to_station = key[1], key[2]

        if key in measured:
            value = measured[key]
            source = "measured"
            factor = 1.0
            counters["measured"] += 1
        elif key in old_measured:
            value = old_measured[key]
            source = "old_measured"
            factor = 1.0
            counters["old_measured"] += 1
        else:
            reverse_key = reverse_keys.get((line_id, to_station, from_station))
            reverse_value = None
            reverse_source = None
            if reverse_key and reverse_key in measured:
                reverse_value, reverse_source = measured[reverse_key], "reverse_measured"
            elif reverse_key and reverse_key in old_measured:
                reverse_value, reverse_source = old_measured[reverse_key], "reverse_old_measured"
            if reverse_value is not None:
                value = reverse_value
                source = reverse_source
                factor = 1.0
                counters[reverse_source] += 1
            elif fill_unmeasured:
                row = model.get(key)
                calibrated_reverse = False
                if not row or row.seconds <= 0:
                    row = model.get(reverse_key) if reverse_key else None
                    calibrated_reverse = row is not None
                if not row or row.seconds <= 0:
                    counters["unmodeled"] += 1
                    continue
                factor = effective_k(line_id, line_k, global_k)
                value = row.seconds * factor
                source = "calibrated_reverse_model" if calibrated_reverse else "calibrated_model"
                counters[source] += 1
            else:
                continue

        if source not in ("measured", "old_measured", "reverse_measured", "reverse_old_measured",
                          "calibrated_model", "calibrated_reverse_model"):
            raise RuntimeError(f"未处理的区间来源：{key} {source}")

        station["run_time_seconds"] = round(value, 3)
        station["run_time_source"] = source
        if source in ("calibrated_model", "calibrated_reverse_model"):
            station["run_time_calibration_factor"] = round(factor, 4)
        if key in anomaly_keys:
            station["run_time_anomaly"] = True

        rows.append({
            "方向键": key[0],
            "起点站": from_station,
            "终点站": to_station,
            "线路ID": line_id,
            "采用秒数": round(value, 3),
            "来源": source,
            "样本数": measured_counts.get(key, 0),
            "校准系数": round(factor, 4),
            "疑似异常": "是" if key in anomaly_keys else "否",
        })

    return rows, dict(counters)


def old_measured_map(doc: dict[str, Any]) -> dict[tuple[str, str, str], float]:
    """读取优化前地图的实测运行时间索引。"""
    return {
        (r.direction_key, r.from_station, r.to_station): r.seconds
        for r in extract_rows(doc)
        if r.source == "measured"
    }


def fare_for_distance(distance: float) -> int:
    """按里程计算城市基础票价。"""
    if distance <= 0:
        return 0
    if distance <= 4:
        return 2
    if distance <= 12:
        return 2 + math.ceil((distance - 4) / 4)
    if distance <= 24:
        return 4 + math.ceil((distance - 12) / 6)
    return min(14, 6 + math.ceil((distance - 24) / 8))


def build_report(
    base_doc: dict[str, Any],
    opt_doc: dict[str, Any],
    summary: dict[str, Any],
    anomalies: list[dict[str, Any]],
    counters: dict[str, int],
    speed_changes: list[str],
    op_changes: list[str],
    headway_changes: list[str],
    transfer_changes: list[str],
    change_rows: list[dict[str, Any]],
    output_dir: Path,
) -> str:
    """汇总优化前后的路线、票价与运行时间差异，生成报告。"""
    raw_opt_rows = extract_rows(opt_doc)
    opt_sources = Counter(r.source for r in raw_opt_rows)
    median_transfer = statistics.median(
        [s["seconds"] for s in json.loads((output_dir / "深圳地铁_实测会话_手机最新.json").read_text(encoding="utf-8"))["samples"]
         if (s.get("target") or {}).get("kind") == "TRANSFER" and is_number(s.get("seconds"))]
    ) if (output_dir / "深圳地铁_实测会话_手机最新.json").exists() else float("nan")

    lines = [
        "深圳地铁数据优化说明",
        "====================",
        f"生成日期：{date.today().isoformat()}",
        "",
        "一、数据来源与处理原则",
        "1. 基础地图：手机导出 深圳地铁.bmetro（保留 200 条根级 transfers，避免用内置 asset 覆盖）。",
        "2. 实测样本：深圳地铁_实测会话_手机最新.json；RUN 取同区间中位数，TRANSFER 取同站同线路对中位数。",
        "3. 历史样本：手机内 实测-1795354396800.json 的 127 个 run_time_seconds；新样本优先，旧样本补缺。",
        "4. 异常区间：MAD 修正 z-score > 3.5 或 实测/模型 > 1.5，直接采用实测值，不强行解释为限速。",
        "5. 未实测区间：采用正常区间的线路校准系数 × 模型时间补全；字段 run_time_source 标记来源。",
        "",
        "二、实测校准结果",
        f"匹配 RUN 区间：{summary['n']}；疑似异常：{summary['abnormal']}；全局校准系数：{summary['global_k']:.4f}。",
        "线路校准系数：" + "，".join(
            f"{line}={value:.4f}" for line, value in sorted(summary["by_line_k"].items())
        ),
        f"实测换乘样本中位数：{median_transfer:.1f}s；地图 OPERATING 换乘规则中位数约 180s，因此 inner_transfer_time 由 300 改为 180。",
        "",
        "三、区间时间写入统计",
        f"最新实测写入 {counters.get('measured', 0)} 个；历史实测补入 {counters.get('old_measured', 0)} 个；反向实测补缺 {counters.get('reverse_measured', 0)} 个；校准模型补全 {counters.get('calibrated_model', 0) + counters.get('calibrated_reverse_model', 0)} 个；未建模 {counters.get('unmodeled', 0)} 个。",
        f"优化版解析来源分布：{dict(opt_sources)}。",
        "",
        "四、票价修正",
        "官方规则：首 4 km 2 元；4–12 km 每 4 km +1 元；12–24 km 每 6 km +1 元；超过 24 km 每 8 km +1 元。",
        "已写入 segments（0–80 km 逐级展开）和 linearExtension（threshold=24, baseFare=6, ratePerKm=0.125），fare_cap=14。",
        "校验示例：" + "，".join(
            f"{d}km→{fare_for_distance(d)}元" for d in [3, 4, 5, 8, 12, 13, 18, 24, 25, 32, 40, 56, 80]
        ),
        "",
        "五、线路速度与行车间隔",
        *[f"- {c}" for c in speed_changes],
        *[f"- {c}" for c in op_changes],
        *[f"- {c}" for c in headway_changes],
        *[f"- {c}" for c in transfer_changes],
        "",
        "六、疑似限速/异常区间（直接采用实测值）",
    ]
    for a in sorted(anomalies, key=lambda item: -item["ratio"]):
        lines.append(
            f"- {a['direction_key']} {a['from']}→{a['to']}：实测 {a['measured_seconds']:.1f}s，"
            f"模型 {a['model_seconds']:.1f}s，比值 {a['ratio']:.3f}，z={a['z']:.2f}"
        )
    lines.extend([
        "",
        "七、输出文件",
        "- 深圳地铁_优化版.bmetro：推荐版本，可直接导入手机。",
        "- 深圳地铁_优化版.json：同一份数据明文版，便于检查。",
        "- 深圳地铁_优化版_仅实测.bmetro：保守版，只写入实测/历史实测值。",
        "- 深圳地铁_优化变更明细.csv：逐区间来源、秒数、样本数和异常标记。",
        "- 深圳地铁_优化验证.txt：回写复核与未实测区间校准提升统计。",
        "",
        "八、公开资料来源",
        *[f"- {s}" for s in SOURCES],
        "",
        "说明：区间 run_time_seconds 在 Android MetroGraph 中优先于模型计算；run_time_source / run_time_calibration_factor 为新增元数据，旧版客户端会忽略。",
    ])
    return "\n".join(lines)


def write_change_csv(path: Path, rows: list[dict[str, Any]]) -> None:
    """把变更明细写出为 CSV 文件。"""
    if not rows:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8-sig") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)


def validate_outputs(
    optimized_doc: dict[str, Any],
    baseline_doc: dict[str, Any],
    measured: dict[tuple[str, str, str], float],
    out_dir: Path,
    base_map_path: Path,
    optimized_map_path: Path,
) -> Path:
    """直接校验写入值，避免 estimate_run_time_error 因 run_time 已填满而无模型行。"""
    opt_rows = extract_rows(optimized_doc)
    opt_map = {(r.direction_key, r.from_station, r.to_station): r.seconds for r in opt_rows}
    base_rows = {
        (r.direction_key, r.from_station, r.to_station): r.seconds
        for r in extract_rows(baseline_doc) if r.source == "model"
    }

    matched_keys = [k for k in measured if k in opt_map]
    measured_values = [measured[k] for k in matched_keys]
    written_values = [opt_map[k] for k in matched_keys]
    measured_stats = stats(measured_values, written_values)

    unmeasured_keys = [k for k in opt_map if k not in measured and k in base_rows and base_rows[k] > 0]
    uplifts = [opt_map[k] / base_rows[k] for k in unmeasured_keys]

    from metro_route_core import MetroRouter

    route_cases = [
        ("老街", "晒布"),
        ("机场东", "福田口岸"),
        ("光明城", "深理工"),
        ("深圳北站", "布吉"),
    ]

    def route_brief(result: dict[str, Any]) -> str:
        """生成路线的一行简要描述。"""
        if not result.get("reachable"):
            return "不可达"
        return (
            f"换乘{result['transfers']}次，{result['distance_km']:.2f}km，"
            f"全程{result['total_time_seconds']:.1f}s（行车{result['train_time_seconds']:.1f}s），"
            f"票价约{result['fare_estimate']:.1f}元"
        )

    try:
        base_router = MetroRouter(base_map_path)
        opt_router = MetroRouter(optimized_map_path)
        route_lines = ["", "代表路线对比（balanced 权重）："]
        for start, end in route_cases:
            before = base_router.find_route(start, end, "balanced")
            after = opt_router.find_route(start, end, "balanced")
            route_lines.append(f"- {start} → {end}：优化前 {route_brief(before)}；优化后 {route_brief(after)}")
    except Exception as exc:  # 路线对比失败不影响地图生成
        route_lines = ["", f"代表路线对比失败：{exc}"]

    text = "\n".join([
        "深圳地铁优化版复核结果",
        "======================",
        f"优化版区间总数：{len(opt_rows)}；写入 run_time_seconds：{sum(1 for r in opt_rows if r.source == 'measured')}；缺失：{sum(1 for r in opt_rows if r.source == 'unknown')}",
        f"根级 transfers 保留：{len(optimized_doc.get('transfers') or [])} 条",
        f"headway_rules：{len(optimized_doc.get('headway_rules') or [])} 条；price.segments：{len((optimized_doc.get('price') or {}).get('segments') or [])} 段",
        "",
        "实测区间回写校验（优化版值 vs 实测中位数）：",
        f"  匹配 {measured_stats['n']} 个；MAE={measured_stats['mae']:.6f}s，RMSE={measured_stats['rmse']:.6f}s，MAPE={measured_stats['mape']:.6f}%",
        "",
        "未实测区间的校准提升（优化版值 / 修正速度后的模型值）：",
        f"  可比区间 {len(uplifts)} 个；平均比值 {statistics.fmean(uplifts):.4f}，中位数 {statistics.median(uplifts):.4f}",
        f"  范围 {min(uplifts):.4f}–{max(uplifts):.4f}",
        *route_lines,
        "",
        "说明：优化版所有区间都有 run_time_seconds，因此 estimate_run_time_error.py 不再有 model 行可匹配；本文件直接按实测中位数复核写入值。",
    ])
    path = out_dir / "深圳地铁_优化验证.txt"
    write_text(path, text)
    print(text)
    return path


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser(description="生成优化版深圳地铁地图")
    parser.add_argument("--export-dir", type=Path, default=DEFAULT_EXPORT)
    parser.add_argument("--map", type=Path, help="默认：<export-dir>/深圳地铁.bmetro")
    parser.add_argument("--sessions", type=Path, help="默认：<export-dir>/深圳地铁_实测会话_手机最新.json")
    parser.add_argument("--old-map", type=Path, help="默认：<export-dir>/手机内部数据_解包/files/maps/实测-1795354396800.json")
    parser.add_argument("--out-dir", type=Path, help="默认：同 export-dir")
    args = parser.parse_args()

    export_dir = args.export_dir.resolve()
    map_path = (args.map or export_dir / "深圳地铁.bmetro").resolve()
    sessions_path = (args.sessions or export_dir / "深圳地铁_实测会话_手机最新.json").resolve()
    old_map_path = (args.old_map or export_dir / "手机内部数据_解包/files/maps/实测-1795354396800.json").resolve()
    out_dir = (args.out_dir or export_dir).resolve()

    base_doc = load_json(map_path)
    sessions = load_measured(sessions_path)
    old_doc = load_json(old_map_path)
    old_values = old_measured_map(old_doc)

    # 深拷贝：三份输出各自独立。
    full_doc = json.loads(json.dumps(base_doc, ensure_ascii=False))
    conservative_doc = json.loads(json.dumps(base_doc, ensure_ascii=False))

    speed_changes = apply_speed_updates(full_doc)
    apply_speed_updates(conservative_doc)
    op_changes = apply_operation_and_price(full_doc)
    apply_operation_and_price(conservative_doc)
    headway_changes = apply_headway_updates(full_doc)
    apply_headway_updates(conservative_doc)

    measured, counts, skipped = aggregate_run_samples(full_doc, sessions)
    transfers = aggregate_transfer_samples(full_doc, sessions)
    transfer_changes = apply_transfer_updates(full_doc, transfers)
    apply_transfer_updates(conservative_doc, transfers)

    line_k, _, global_k, anomalies, summary = calibrate(full_doc, measured)
    # 写入 run_time_seconds 前的基准副本，只含速度/票价/间隔/换乘修正，用于复核校准提升。
    baseline_doc = json.loads(json.dumps(full_doc, ensure_ascii=False))
    for doc, fill in ((full_doc, True), (conservative_doc, False)):
        doc["run_time_calibration"] = {
            "global": round(global_k, 4),
            "by_line": {line: round(value, 4) for line, value in line_k.items()},
            "global_median_ratio": round(summary["median_ratio"], 4),
            "mad": round(summary["mad"], 4),
            "measured_segments": len(measured),
            "abnormal_segments": len(anomalies),
            "filled_unmeasured": fill,
            "note": "仅用于未实测区间；实测 run_time_seconds 始终优先。",
        }

    full_rows, full_counters = write_run_times(
        full_doc, measured, counts, old_values, line_k, global_k, anomalies, True
    )
    write_run_times(conservative_doc, measured, counts, old_values, line_k, global_k, anomalies, False)

    for doc in (full_doc, conservative_doc):
        doc["update_date"] = date.today().isoformat()
        doc["version"] = str(base_doc.get("version") or "") + "-optimized"

    bmetro_path = out_dir / "深圳地铁_优化版.bmetro"
    json_path = out_dir / "深圳地铁_优化版.json"
    conservative_path = out_dir / "深圳地铁_优化版_仅实测.bmetro"
    report_path = out_dir / "深圳地铁_优化说明.txt"
    csv_path = out_dir / "深圳地铁_优化变更明细.csv"
    validation_path = out_dir / "深圳地铁_优化验证.txt"

    write_bmetro(bmetro_path, full_doc)
    write_json(json_path, full_doc)
    write_bmetro(conservative_path, conservative_doc)
    write_change_csv(csv_path, full_rows)
    report = build_report(
        base_doc, full_doc, summary, anomalies, full_counters,
        speed_changes, op_changes, headway_changes, transfer_changes,
        full_rows, export_dir,
    )
    write_text(report_path, report)
    validate_outputs(full_doc, baseline_doc, measured, out_dir, map_path, bmetro_path)

    opt_rows = extract_rows(full_doc)
    print(f"实测区间 {len(measured)}；跳过样本 {skipped}；疑似异常 {len(anomalies)}；全局校准系数 {global_k:.4f}")
    print(f"优化版区间来源：{dict(Counter(r.source for r in opt_rows))}")
    print(f"已生成：{bmetro_path}")
    print(f"已生成：{json_path}")
    print(f"已生成：{conservative_path}")
    print(f"已生成：{report_path}")
    print(f"已生成：{csv_path}")
    print(f"已生成：{validation_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
