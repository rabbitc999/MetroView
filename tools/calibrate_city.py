#!/usr/bin/env python3
"""城市数据的「幂等」运行时间 / 换乘时间校准工具。

为什么需要这个工具
------------------
旧做法是「把 run_time_seconds 乘上校准系数写回去」。这种写法不可重复执行：
跑第一次是 ×1.1989，跑第二次就变成 ×1.1989×1.1989，跑几次数据就飘几次，
而且事后无法判断某个值是校准过的还是原始模型值。

本工具把「基准值」和「校准系数」拆成两个字段，最终值永远由两者现算：

    run_time_seconds      = round(base_run_time_seconds      × run_time_calibration_factor, 3)
    time                  = round(base_transfer_time_seconds × transfer_calibration_factor, 3)

因为每次都是「从基准现算」而不是「在现值上再乘一次」，所以：

- 跑 1 次和跑 100 次的结果完全一致（幂等）；
- 改系数只改 factor，基准值不动，随时可以回退；
- 实测值冻结为 factor=1.0，永远不会被模型或系数覆盖。

基准值的来源
------------
- 区间运行时间：TrainTimeCalculator 的 Davis 阻力 + 恒功率牵引 + 自适应 Simpson 模型
  （直接复用 tools/compute_run_times.py，保证和 Android 端同一套算法）。
- 换乘时间：数据里没有换乘的物理模型，基准值取「校准前的时间」；首次迁移时
  用现值 ÷ 已记录系数反推，之后一直沿用该基准。

用法
----
    # 只看报告，不写文件（默认）
    python tools/calibrate_city.py app/src/main/assets/map/深圳地铁.json

    # 写入基准字段并重算最终值
    python tools/calibrate_city.py app/src/main/assets/map/深圳地铁.json --write

    # 自检：幂等性 + 一致性 + 覆盖度，全部通过返回 0
    python tools/calibrate_city.py app/src/main/assets/map/深圳地铁.json --check

    # 批量改系数（只动 factor，不动 base）
    python tools/calibrate_city.py xxx.json --set-run-factor 1.19 --set-transfer-factor 1.15 --write

字段约定
--------
区间站点（lines[*].direction[*].station[*]）：
    base_run_time_seconds        基准运行时间（模型值，未乘系数）
    run_time_calibration_factor  校准系数；实测段恒为 1.0
    run_time_source              calibrated_model / measured / reverse_measured / ...

换乘（transfers[*]）：
    base_transfer_time_seconds   基准换乘时间（秒）
    transfer_calibration_factor  校准系数；实测/特殊站时间恒为 1.0
    transfer_time_source         calibrated_model / type_default / measured

顶层新增 transfer_time_calibration 块，与 run_time_calibration 对称，仅作说明用。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))

from compute_run_times import (  # noqa: E402
    DEFAULT_BRAKE_DECEL,
    DEFAULT_FORMATION,
    DEFAULT_POWER_KW,
    build_speed_limits,
    compute_segment_time,
    make_dir_key,
)

# 最终值保留 3 位小数（0.001 秒），与既有数据精度一致
VALUE_DECIMALS = 3
# 基准值保留 3 位小数（0.001 秒），与最终值同精度
BASE_DECIMALS = 6
# 重算值与现值差在这个范围内视为「同一次校准的浮点误差」，保持原值不变，
# 避免为了 1 毫秒去改 800 多行数据。1 毫秒远低于界面上「分钟」的显示精度。
VALUE_TOLERANCE = 0.001

# 视为「实测」的来源，校准系数恒为 1.0，永不覆盖
MEASURED_SOURCES = {"measured", "reverse_measured"}


# -------------------- 通用小工具 --------------------
def round_to(value: float, decimals: int) -> float:
    """四舍五入到指定小数位，避免 0.1+0.2 式的浮点尾巴。"""
    return round(float(value) + 0.0, decimals)


def keep_kind(value: float, original: Any) -> Any:
    """保留原始数值类型：原来是整数且结果仍是整数时写回整数。

    JSON 里 ``"time": 180`` 被写成 ``180.0`` 会制造无意义的 diff，这里做个兼容。
    """
    if isinstance(original, int) and not isinstance(original, bool):
        if abs(value - round(value)) < 1e-9:
            return int(round(value))
    return value


def is_number(value: Any) -> bool:
    """是否为可参与计算的有限数值。"""
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def line_formation(line: dict) -> str:
    """取线路编组字符串；JSON 里可能是数组（MetroV2.forRouting 会拼成 " / "）。"""
    value = line.get("formation") or DEFAULT_FORMATION
    if isinstance(value, list):
        value = value[0] if value else DEFAULT_FORMATION
    return str(value)


def compute_base_run_time(line: dict, direction: dict, station: dict,
                          limits: dict) -> Optional[float]:
    """按 Android 端模型算某个区间的基准运行时间（秒）。"""
    distance = station.get("next")
    if not is_number(distance) or distance <= 0:
        return None

    line_id = line.get("_id", "")
    start = direction.get("start") or ""
    end = direction.get("end") or ""
    dir_key = make_dir_key(line_id, start, end)
    from_name = station.get("name", "")
    to_name = station.get("_next_name", "")

    max_speed = limits.get((dir_key, from_name, to_name), float(line.get("maxspeed") or 0))
    power_kw = float(line.get("power_kw") or DEFAULT_POWER_KW)
    brake = float(line.get("brake") or DEFAULT_BRAKE_DECEL)

    seconds = compute_segment_time(float(distance), line_formation(line),
                                   float(max_speed), power_kw, brake)
    if seconds is None or seconds != seconds or seconds == float("inf"):
        return None
    return round_to(seconds, BASE_DECIMALS)


# -------------------- 迁移与重算 --------------------
def calibrate_run_times(doc: dict, refresh_factors: bool,
                        new_factor: Optional[float],
                        rebuild_base: bool = False) -> dict:
    """为所有区间补齐基准值并按 base × factor 重算最终值。"""
    limits = build_speed_limits(doc)
    block = doc.get("run_time_calibration") or {}
    global_factor = float(block.get("global") or 1.0)
    by_line = block.get("by_line") or {}

    stats = {"segments": 0, "model": 0, "measured": 0, "frozen": 0,
             "added_base": 0, "value_changed": 0, "max_delta": 0.0,
             "no_factor": 0}

    for line_id, line in (doc.get("lines") or {}).items():
        line["_id"] = line_id
        default_factor = float(by_line.get(line_id, global_factor))
        for direction in line.get("direction") or []:
            stations = direction.get("station") or []
            for index, station in enumerate(stations):
                # 环线闭合段的时间挂在最后一个站点上
                if index < len(stations) - 1:
                    station["_next_name"] = stations[index + 1].get("name", "")
                elif direction.get("is_loop") and len(stations) > 1:
                    station["_next_name"] = stations[0].get("name", "")
                else:
                    station["_next_name"] = ""

                if not station.get("_next_name"):
                    continue

                # 只处理本来就带 run_time_seconds 的城市（目前只有深圳），
                # 其余城市保持原样，不要凭空给它们塞模型时间。
                if not is_number(station.get("run_time_seconds")):
                    continue

                stats["segments"] += 1
                source = station.get("run_time_source")
                current = station.get("run_time_seconds")
                factor = station.get("run_time_calibration_factor")

                # 1) 基准值：已有就沿用，否则按来源迁移
                base = station.get("base_run_time_seconds")
                if not is_number(base):
                    if source in MEASURED_SOURCES and is_number(current) and current > 0:
                        base = round_to(current, BASE_DECIMALS)
                    else:
                        model = compute_base_run_time(line, direction, station, limits)
                        if model is not None and not rebuild_base:
                            # 默认迁移不动已有数字：用「现值 ÷ 系数」反推基准，
                            # 保证这一次写入对 run_time_seconds 是零改动。
                            # 想改成「基准一律等于物理模型」时加 --rebuild-base。
                            divisor = (factor if is_number(factor) and factor > 0 else 1.0)
                            base = (round_to(float(current) / divisor, BASE_DECIMALS)
                                    if is_number(current) and current > 0 else model)
                        elif model is None:
                            # 缺 next 距离的零星区间算不出模型值：把现值反推回基准，
                            # 千万不能直接拿现值当基准，否则系数会被二次叠加。
                            if is_number(current) and current > 0:
                                divisor = (factor if is_number(factor) and factor > 0 else 1.0)
                                base = round_to(float(current) / divisor, BASE_DECIMALS)
                            else:
                                base = None
                        else:
                            base = model
                    if base is not None:
                        stats["added_base"] += 1
                if base is None:
                    continue

                # 2) 系数：实测段强制 1.0；其余优先沿用，必要时从校准块刷新
                if source in MEASURED_SOURCES:
                    factor = 1.0
                    if refresh_factors or new_factor is None:
                        pass
                elif new_factor is not None:
                    factor = float(new_factor)
                elif not is_number(factor) or refresh_factors:
                    factor = default_factor
                if not is_number(factor) or factor <= 0:
                    factor = 1.0
                    stats["no_factor"] += 1

                station["base_run_time_seconds"] = keep_kind(base, current)
                station["run_time_calibration_factor"] = round_to(factor, 4)

                # 3) 最终值 = base × factor（永远现算，不读上一轮的现值）
                new_value = round_to(base * factor, VALUE_DECIMALS)
                if (is_number(current)
                        and abs(new_value - float(current)) <= VALUE_TOLERANCE):
                    new_value = float(current)
                if is_number(current) and abs(new_value - float(current)) > 1e-9:
                    stats["value_changed"] += 1
                    stats["max_delta"] = max(stats["max_delta"],
                                             abs(new_value - float(current)))
                station["run_time_seconds"] = keep_kind(new_value, current)

                if source in MEASURED_SOURCES:
                    stats["measured"] += 1
                    if abs(factor - 1.0) < 1e-9:
                        stats["frozen"] += 1
                else:
                    station["run_time_source"] = source or "calibrated_model"
                    stats["model"] += 1

    return stats


def calibrate_transfers(doc: dict, new_factor: Optional[float]) -> dict:
    """为所有换乘补齐基准值并按 base × factor 重算最终时间。"""
    block = doc.get("transfer_time_calibration") or {}
    global_factor = float(block.get("global") or 1.0)
    by_type = block.get("by_type") or {}
    # 换乘类型的默认时间（transfers 里没写 time 时用的兜底值）
    type_defaults = {t.get("id"): t.get("time") for t in (doc.get("transfer_types") or [])}

    stats = {"transfers": 0, "added_base": 0, "value_changed": 0,
             "max_delta": 0.0, "calibrated": 0, "frozen": 0,
             "type_default": 0, "station_specific": 0}

    for item in doc.get("transfers") or []:
        stats["transfers"] += 1
        transfer_type = item.get("type") or ""
        type_default = type_defaults.get(transfer_type)
        source = item.get("transfer_time_source")
        current = item.get("time")
        factor = item.get("transfer_calibration_factor")

        base = item.get("base_transfer_time_seconds")
        if not is_number(base):
            if is_number(current) and current > 0:
                # 首次迁移：现值 ÷ 已记录系数（若有），否则现值即基准
                base = round_to(float(current) / (factor if is_number(factor) and factor > 0 else 1.0),
                                BASE_DECIMALS)
            else:
                base = None
            if base is not None:
                stats["added_base"] += 1
        if base is None:
            continue

        if new_factor is not None:
            factor = float(new_factor)
        elif not is_number(factor) or factor <= 0:
            factor = float(by_type.get(transfer_type, global_factor))
        if not is_number(factor) or factor <= 0:
            factor = 1.0

        item["base_transfer_time_seconds"] = keep_kind(base, current)
        item["transfer_calibration_factor"] = round_to(factor, 4)
        if source:
            item["transfer_time_source"] = source
        elif abs(factor - 1.0) > 1e-9:
            item["transfer_time_source"] = "calibrated_model"
        elif is_number(type_default) and abs(float(base) - float(type_default)) < 0.01:
            item["transfer_time_source"] = "type_default"
        else:
            # 既不是类型默认值也没被系数放大过，说明是按站点单独定的时间
            item["transfer_time_source"] = "station_specific"

        new_value = round_to(base * factor, VALUE_DECIMALS)
        if is_number(current) and abs(new_value - float(current)) <= VALUE_TOLERANCE:
            new_value = float(current)
        if is_number(current) and abs(new_value - float(current)) > 1e-9:
            stats["value_changed"] += 1
            stats["max_delta"] = max(stats["max_delta"], abs(new_value - float(current)))
        item["time"] = keep_kind(new_value, current)

        if abs(factor - 1.0) > 1e-9:
            stats["calibrated"] += 1
        else:
            stats["frozen"] += 1
            if item["transfer_time_source"] == "type_default":
                stats["type_default"] += 1
            else:
                stats["station_specific"] += 1

    return stats


# -------------------- 文档级处理 --------------------
def strip_internal(doc: dict) -> dict:
    """移除计算期临时字段（_id / _next_name），保证落盘内容干净。"""
    for line in (doc.get("lines") or {}).values():
        line.pop("_id", None)
        for direction in line.get("direction") or []:
            for station in direction.get("station") or []:
                station.pop("_next_name", None)
    return doc


def ensure_transfer_block(doc: dict) -> None:
    """补齐换乘时间校准说明块（与 run_time_calibration 对称）。"""
    block = doc.get("transfer_time_calibration")
    if not isinstance(block, dict):
        block = {}
        doc["transfer_time_calibration"] = block
    block.setdefault("global", 1.0)
    block.setdefault("by_type", {})
    block["note"] = ("换乘时间同样按 base_transfer_time_seconds × transfer_calibration_factor 现算；"
                     "实测或特殊站点的系数为 1.0，重复执行本工具不会再次放大。")


def calibrate(doc: dict, new_run_factor: Optional[float] = None,
              new_transfer_factor: Optional[float] = None,
              refresh_factors: bool = False,
              rebuild_base: bool = False) -> tuple[dict, dict]:
    """对整份文档做一次校准，返回统计信息。"""
    run_stats = calibrate_run_times(doc, refresh_factors, new_run_factor, rebuild_base)
    transfer_stats = calibrate_transfers(doc, new_transfer_factor)
    ensure_transfer_block(doc)
    strip_internal(doc)
    return run_stats, transfer_stats


def dump(doc: dict) -> str:
    """按项目现有格式序列化（2 空格缩进、保留中文、末尾换行）。"""
    return json.dumps(doc, ensure_ascii=False, indent=2) + "\n"


def digest(text: str) -> str:
    """计算文本的短哈希，用于判断配置是否变化。"""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


# -------------------- 自检 --------------------
def run_checks(doc: dict) -> list[str]:
    """校验一致性、覆盖度与幂等性，返回问题列表（空表示全部通过）。"""
    problems: list[str] = []

    # 1) 一致性：最终值必须等于 base × factor
    for line_id, line in (doc.get("lines") or {}).items():
        for direction in line.get("direction") or []:
            for station in direction.get("station") or []:
                if "run_time_seconds" not in station:
                    continue
                base = station.get("base_run_time_seconds")
                factor = station.get("run_time_calibration_factor")
                value = station.get("run_time_seconds")
                if not is_number(base):
                    problems.append(f"[区间缺基准] {line_id} {station.get('name')}")
                    continue
                if not is_number(factor):
                    problems.append(f"[区间缺系数] {line_id} {station.get('name')}")
                    continue
                expect = round_to(base * factor, VALUE_DECIMALS)
                if not is_number(value) or abs(expect - float(value)) > VALUE_TOLERANCE:
                    problems.append(
                        f"[区间值不符] {line_id} {station.get('name')} "
                        f"value={value} 期望={expect}")

    for item in doc.get("transfers") or []:
        base = item.get("base_transfer_time_seconds")
        factor = item.get("transfer_calibration_factor")
        value = item.get("time")
        name = f"{item.get('station')} {item.get('from')}->{item.get('to')}"
        if not is_number(base):
            problems.append(f"[换乘缺基准] {name}")
            continue
        if not is_number(factor):
            problems.append(f"[换乘缺系数] {name}")
            continue
        expect = round_to(base * factor, VALUE_DECIMALS)
        if not is_number(value) or abs(expect - float(value)) > VALUE_TOLERANCE:
            problems.append(f"[换乘值不符] {name} value={value} 期望={expect}")

    # 2) 实测段必须冻结在系数 1.0
    for line_id, line in (doc.get("lines") or {}).items():
        for direction in line.get("direction") or []:
            for station in direction.get("station") or []:
                if station.get("run_time_source") in MEASURED_SOURCES:
                    factor = station.get("run_time_calibration_factor")
                    if not is_number(factor) or abs(factor - 1.0) > 1e-9:
                        problems.append(
                            f"[实测被校准] {line_id} {station.get('name')} factor={factor}")

    # 3) 幂等：同一份文档连跑两轮，序列化结果必须逐字节相同
    once = dump(json.loads(dump(doc)))
    twice = json.loads(once)
    calibrate(twice)
    if dump(twice) != once:
        problems.append("[幂等失败] 第二轮校准改变了内容")

    return problems


def report(doc: dict, run_stats: dict, transfer_stats: dict) -> None:
    """打印校准报告。"""
    print("=" * 62)
    print("区间运行时间")
    print(f"  区间总数          {run_stats['segments']}")
    print(f"  模型段 / 实测段   {run_stats['model']} / {run_stats['measured']}")
    print(f"  实测冻结(×1.0)    {run_stats['frozen']}")
    print(f"  本轮补基准字段    {run_stats['added_base']}")
    print(f"  最终值有变化      {run_stats['value_changed']}  (最大 {run_stats['max_delta']:.4f} 秒)")

    values = []
    factors = set()
    measured = 0
    for line in (doc.get("lines") or {}).values():
        for direction in line.get("direction") or []:
            for station in direction.get("station") or []:
                if "run_time_seconds" not in station:
                    continue
                values.append(float(station["run_time_seconds"]))
                factors.add(station.get("run_time_calibration_factor"))
                if station.get("run_time_source") in MEASURED_SOURCES:
                    measured += 1
    if values:
        print(f"  取值区间          {min(values):.1f} ~ {max(values):.1f} 秒")
    print(f"  系数集合          {sorted(f for f in factors if f is not None)}")

    print("-" * 62)
    print("换乘时间")
    print(f"  换乘记录          {transfer_stats['transfers']}")
    print(f"  已校准 / 未校准   {transfer_stats['calibrated']} / {transfer_stats['frozen']}")
    print(f"    类型默认 / 站点定制  {transfer_stats['type_default']} / {transfer_stats['station_specific']}")
    print(f"  本轮补基准字段    {transfer_stats['added_base']}")
    print(f"  最终值有变化      {transfer_stats['value_changed']}  "
          f"(最大 {transfer_stats['max_delta']:.4f} 秒)")
    print("=" * 62)


# -------------------- 入口 --------------------
def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser(description="城市数据运行/换乘时间的幂等校准")
    parser.add_argument("json", type=Path, help="城市数据 JSON 路径")
    parser.add_argument("--write", action="store_true", help="写回文件（默认只预览）")
    parser.add_argument("--check", action="store_true", help="只做自检，有问题返回 1")
    parser.add_argument("--set-run-factor", type=float, default=None,
                        help="把所有非实测区间的系数改成该值")
    parser.add_argument("--set-transfer-factor", type=float, default=None,
                        help="把所有换乘的系数改成该值")
    parser.add_argument("--refresh-factors", action="store_true",
                        help="按 run_time_calibration 的 by_line/global 重刷区间系数")
    parser.add_argument("--rebuild-base", action="store_true",
                        help="基准值一律重算为物理模型值（默认保留原有数字，只补基准）")
    args = parser.parse_args()

    original_text = args.json.read_text(encoding="utf-8")
    doc = json.loads(original_text)

    if args.check:
        problems = run_checks(doc)
        if problems:
            print(f"自检失败，共 {len(problems)} 项：")
            for problem in problems[:30]:
                print("  -", problem)
            if len(problems) > 30:
                print(f"  ... 其余 {len(problems) - 30} 项省略")
            return 1
        print("自检通过：值一致、实测冻结、重复执行幂等。")
        return 0

    run_stats, transfer_stats = calibrate(
        doc,
        new_run_factor=args.set_run_factor,
        new_transfer_factor=args.set_transfer_factor,
        refresh_factors=args.refresh_factors,
        rebuild_base=args.rebuild_base,
    )
    report(doc, run_stats, transfer_stats)

    new_text = dump(doc)
    if args.write:
        args.json.write_text(new_text, encoding="utf-8")
        print(f"已写入 {args.json}")
        print(f"内容指纹 {digest(original_text)} -> {digest(new_text)}")
    else:
        print("预览模式：未写文件。加 --write 落盘。")
        print(f"内容指纹 {digest(original_text)} -> {digest(new_text)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
