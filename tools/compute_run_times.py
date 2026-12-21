#!/usr/bin/env python3
"""按 Android 端 MetroGraph + TrainTimeCalculator 的算法解析地铁区间时间。

用法：
    python tools/compute_run_times.py <map.json|map.bmetro> [-o output.csv]
    python tools/compute_run_times.py 深圳地铁.bmetro --json output.json

算法说明：
- 若方向站点的 run_time_seconds 有效（>0 且有限），直接使用该实测值（与手机端
  MetroGraph.recordRunTime / computeRunTime 的优先级一致）。
- 否则使用 TrainTimeCalculator 的 Davis 阻力 + 恒功率牵引 + 自适应 Simpson 积分模型
  计算区间时间；参数取自线路 JSON 的 maxspeed / formation / power_kw / brake，
  缺失时分别使用默认 0 km/h、6B、2000 kW、0.85 m/s²。
- speed_limits 规则会覆盖区间限速，规则键为 direction_key/from_station/to_station。
"""

from __future__ import annotations

import argparse
import csv
import gzip
import json
import math
import re
import sys
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path
from typing import Callable, Optional

# -------------------- TrainTimeCalculator 常量 --------------------
VALID_CAR_TYPES = set("ABC L D".replace(" ", ""))
MASS_PER_CAR = {"A": 36.5, "B": 33.3, "L": 30.0, "C": 34.0, "D": 37.5}
# Davis A+Bv+Cv² 阻力系数；统一放大后再代入积分，和 App 端口径一致。
DAVIS_COEFF_RAW = {
    "A": (2.0895, 0.0098, 0.006),
    "B": (1.65, 0.0247, 0.00128),
    "L": (1.87, 0.0196, 0.00102),
    "C": (1.80, 0.0200, 0.0015),
    "D": (2.3, 0.012, 0.007),
}
DAVIS_SCALE = 1.2
GRAVITY = 9.81
DEFAULT_BRAKE_DECEL = 0.85
DEFAULT_FORMATION = "6B"
DEFAULT_POWER_KW = 2000.0
SHORT_THRESHOLD_KM = 1.5
SIMPSON_EPS = 1e-6
SIMPSON_MAX_DEPTH = 200


@dataclass(frozen=True)
class ConsistInfo:
    car_type: str
    car_count: int


@dataclass
class RunTimeRow:
    line_id: str
    line_name: str
    direction_id: str
    direction_key: str
    from_station: str
    to_station: str
    distance_km: Optional[float]
    speed_kmh: float
    formation: str
    power_kw: float
    brake: float
    seconds: float
    source: str  # measured / model
    raw_run_time: Optional[float] = None


# -------------------- Java 数值行为兼容 --------------------
def java_round_half_up(value: float) -> int:
    """复刻 Java 的四舍五入语义，避免银行家舍入差异。"""
    return int(math.floor(value + 0.5))


def java_format(value: float, pattern: str) -> str:
    """只支持本脚本需要的 %.0f / %.2f / %.5f。"""
    if pattern == "%.0f":
        return str(java_round_half_up(value))
    decimals = int(pattern[2])
    factor = 10 ** decimals
    scaled = value * factor
    rounded = java_round_half_up(abs(scaled)) / factor
    return f"{-rounded if scaled < 0 else rounded:.{decimals}f}"


# -------------------- 功率模型核心（TrainTimeCalculator 移植） --------------------
def parse_consist(consist: Optional[str]) -> ConsistInfo:
    """解析列车编组字符串，返回车型与编组数。"""
    if not consist:
        return ConsistInfo("B", 6)
    numbers = [int(n) for n in re.findall(r"\d+", consist)]
    car_count = max([6] + numbers)
    if car_count > 12:
        car_count = 6
    letters = re.findall(r"[A-Za-z]", consist)
    raw_type = letters[0].upper() if letters else "B"
    car_type = raw_type if raw_type in VALID_CAR_TYPES else "B"
    return ConsistInfo(car_type, car_count)


def resistance_func(car_type: str, mass_ton: float) -> Callable[[float], float]:
    """构造指定车型的阻力关于速度的函数。"""
    a, b, c = DAVIS_COEFF_RAW[car_type]
    a *= DAVIS_SCALE
    b *= DAVIS_SCALE
    c *= DAVIS_SCALE
    weight_kn = mass_ton * GRAVITY
    return lambda v: (a + b * v + c * v * v) * weight_kn


def adaptive_simpson(f: Callable[[float], float], a: float, b: float,
                     eps: float, max_depth: int) -> float:
    """自适应辛普森积分：按误差估计递归细分，兼顾精度与速度。"""
    if a > b:
        a, b = b, a
    if a == b:
        return 0.0
    mid = (a + b) / 2
    fa, fm, fb = f(a), f(mid), f(b)
    whole = (b - a) * (fa + 4 * fm + fb) / 6.0
    return _simpson_recursive(f, a, b, fa, fm, fb, whole, eps, max_depth, 0)


def _simpson_recursive(f, a, b, fa, fm, fb, whole, eps, max_depth, depth):
    """辛普森积分的递归细分实现。"""
    mid = (a + b) / 2
    left_mid = (a + mid) / 2
    right_mid = (mid + b) / 2
    f_left_mid = f(left_mid)
    f_right_mid = f(right_mid)
    left = (mid - a) * (fa + 4 * f_left_mid + fm) / 6.0
    right = (b - mid) * (fm + 4 * f_right_mid + fb) / 6.0
    diff = left + right - whole
    if depth >= max_depth or abs(diff) < 15 * eps:
        return left + right + diff / 15.0
    eps2 = eps / 2.0
    return (_simpson_recursive(f, a, mid, fa, f_left_mid, fm, left, eps2, max_depth, depth + 1)
            + _simpson_recursive(f, mid, b, fm, f_right_mid, fb, right, eps2, max_depth, depth + 1))


@lru_cache(maxsize=None)
def calc_acceleration(v_target: float, mass_kg: float, power_w: float,
                      car_type: str, mass_ton: float) -> tuple[float, float]:
    """按功率与阻力计算牵引加速度及达到目标速度所需时间。"""
    if v_target <= 0:
        return 0.0, 0.0
    r = resistance_func(car_type, mass_ton)
    v_eff = v_target * 0.99

    def denom(v):
        """牵引功率减去阻力功率，作为速度积分分母。"""
        return power_w - v * r(v)

    def integrand_t(v):
        """时间积分被积函数：质量乘速度除以净功率。"""
        d = denom(v)
        return mass_kg * v / d if d > 1e-6 else 0.0

    def integrand_s(v):
        """距离积分被积函数：质量乘速度平方除以净功率。"""
        d = denom(v)
        return mass_kg * v * v / d if d > 1e-6 else 0.0

    t = adaptive_simpson(integrand_t, 0, v_eff, SIMPSON_EPS, SIMPSON_MAX_DEPTH)
    s = adaptive_simpson(integrand_s, 0, v_eff, SIMPSON_EPS, SIMPSON_MAX_DEPTH)
    return t, s


@lru_cache(maxsize=None)
def find_power_limit_speed(power_w: float, car_type: str, mass_ton: float) -> float:
    """二分查找功率受限时的最高速度。"""
    r = resistance_func(car_type, mass_ton)
    v = 0.1
    while v <= 100.0:
        if v * r(v) > power_w:
            return v
        v += 0.05
    return 50.0


@lru_cache(maxsize=None)
# 短区间用积分精确求解，长区间才用 ΔT 近似；两者混用会让站间时间失真。
def compute_run_time_exact(distance_m: float, consist: str, v_max_kmh: float,
                           power_kw: float, brake_decel: float) -> float:
    """用积分模型精确计算区间运行时间（秒）。"""
    info = parse_consist(consist)
    mass_ton = MASS_PER_CAR[info.car_type] * info.car_count
    mass_kg = mass_ton * 1000.0
    power_w = power_kw * 1000.0
    v_max = v_max_kmh / 3.6
    r = resistance_func(info.car_type, mass_ton)

    v_limit = find_power_limit_speed(power_w, info.car_type, mass_ton)
    v_reach = min(v_max, v_limit * 0.99)

    t_acc, s_acc = calc_acceleration(v_reach, mass_kg, power_w, info.car_type, mass_ton)
    t_brake = v_reach / brake_decel
    s_brake = v_reach * v_reach / (2 * brake_decel)

    if s_acc + s_brake <= distance_m:
        s_cruise = distance_m - s_acc - s_brake
        return t_acc + s_cruise / v_reach + t_brake

    lo, hi = 0.0, v_reach
    for _ in range(60):
        mid = (lo + hi) / 2
        acc_mid = calc_acceleration(mid, mass_kg, power_w, info.car_type, mass_ton)
        total_dist = acc_mid[1] + mid * mid / (2 * brake_decel)
        if total_dist < distance_m:
            lo = mid
        else:
            hi = mid
    v_peak = (lo + hi) / 2
    acc_peak = calc_acceleration(v_peak, mass_kg, power_w, info.car_type, mass_ton)
    return acc_peak[0] + v_peak / brake_decel


@lru_cache(maxsize=None)
def get_delta_t(consist: str, power_kw: float, v_max_kmh: float, brake_decel: float) -> float:
    """计算长区间的 ΔT 近似系数并缓存结果。"""
    ref_dist = 10000.0
    t_ref = compute_run_time_exact(ref_dist, consist, v_max_kmh, power_kw, brake_decel)
    v_max_ms = v_max_kmh / 3.6
    return t_ref - ref_dist / v_max_ms


@lru_cache(maxsize=None)
def compute_segment_time(distance_km: float, consist: str, v_max_kmh: float,
                         power_kw: float, brake_decel: float) -> float:
    """根据区间距离、编组、限速与制动参数计算运行时间。"""
    if distance_km <= 0:
        return 0.0
    if brake_decel <= 0:
        brake_decel = DEFAULT_BRAKE_DECEL
    if v_max_kmh <= 0:
        # 手机端 0 km/h 会除零；这里按不可达处理，返回明显异常值由调用方决定。
        return float("inf")

    rounded_dist = java_round_half_up(distance_km * 100000) / 100000.0
    if rounded_dist <= SHORT_THRESHOLD_KM:
        return compute_run_time_exact(rounded_dist * 1000.0, consist, v_max_kmh,
                                      power_kw, brake_decel)
    distance_m = distance_km * 1000.0
    return distance_m / (v_max_kmh / 3.6) + get_delta_t(consist, power_kw,
                                                        v_max_kmh, brake_decel)


# -------------------- 地图 JSON 解析 --------------------
def load_json(path: Path) -> dict:
    """读取 JSON 或 gzip 压缩的地图文件。"""
    raw = path.read_bytes()
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)
    return json.loads(raw.decode("utf-8"))


def make_dir_key(line_id: str, start: str, end: str) -> str:
    """由线路 ID 与起终点生成唯一方向键。"""
    return f"{line_id}|{start}|{end}"


def build_speed_limits(doc: dict) -> dict[tuple[str, str, str], float]:
    """把文档中的限速规则整理成（方向, 起点, 终点）索引。"""
    limits = {}
    for rule in doc.get("speed_limits") or []:
        key = (rule.get("direction_key", ""), rule.get("from_station", ""),
               rule.get("to_station", ""))
        speed = rule.get("speed_kmh")
        if isinstance(speed, (int, float)) and speed > 0:
            limits[key] = float(speed)
    return limits


def extract_rows(doc: dict) -> list[RunTimeRow]:
    """从地图文档抽取每个区间的模型/实测运行时间行。"""
    limits = build_speed_limits(doc)
    rows: list[RunTimeRow] = []

    for line_id, line in (doc.get("lines") or {}).items():
        line_name = line.get("name") or line_id
        formation_value = line.get("formation") or DEFAULT_FORMATION
        if isinstance(formation_value, list):
            formation_value = formation_value[0] if formation_value else DEFAULT_FORMATION
        formation = str(formation_value)
        power_kw = float(line.get("power_kw") or DEFAULT_POWER_KW)
        brake = float(line.get("brake") or DEFAULT_BRAKE_DECEL)
        line_maxspeed = float(line.get("maxspeed") or 0)

        for dir_index, direction in enumerate(line.get("direction") or []):
            if direction.get("is_fast") or direction.get("is_future"):
                continue
            stations = direction.get("station") or []
            if len(stations) < 2:
                continue
            start = direction.get("start") or stations[0].get("name", "")
            end = direction.get("end") or stations[-1].get("name", "")
            dir_key = make_dir_key(line_id, start, end)
            dir_id = direction.get("id") or f"{line_id}-{dir_index + 1}"

            pairs = [(i, i + 1) for i in range(len(stations) - 1)]
            if direction.get("is_loop") and len(stations) > 1:
                pairs.append((len(stations) - 1, 0))

            for from_idx, to_idx in pairs:
                src = stations[from_idx] or {}
                dst = stations[to_idx] or {}
                from_name = src.get("name", "")
                to_name = dst.get("name", "")
                distance = src.get("next")
                distance_km = float(distance) if isinstance(distance, (int, float)) else None

                speed = limits.get((dir_key, from_name, to_name), line_maxspeed)
                raw = src.get("run_time_seconds")
                measured = (isinstance(raw, (int, float)) and math.isfinite(raw) and raw > 0)

                if measured:
                    seconds = float(raw)
                    source = "measured"
                elif distance_km is not None and distance_km > 0 and speed > 0:
                    seconds = compute_segment_time(distance_km, formation, speed, power_kw, brake)
                    source = "model"
                else:
                    seconds = 0.0
                    source = "unknown"

                rows.append(RunTimeRow(
                    line_id=line_id,
                    line_name=line_name,
                    direction_id=str(dir_id),
                    direction_key=dir_key,
                    from_station=from_name,
                    to_station=to_name,
                    distance_km=distance_km,
                    speed_kmh=speed,
                    formation=formation,
                    power_kw=power_kw,
                    brake=brake,
                    seconds=seconds,
                    source=source,
                    raw_run_time=float(raw) if isinstance(raw, (int, float)) else None,
                ))
    return rows


# -------------------- 输出 --------------------
def write_csv(path: Path, rows: list[RunTimeRow]) -> None:
    """把运行时间行写出为 CSV 文件。"""
    with path.open("w", newline="", encoding="utf-8-sig") as f:
        writer = csv.writer(f)
        writer.writerow(["线路ID", "线路名称", "方向ID", "方向键", "起点站", "终点站",
                         "距离(km)", "限速(km/h)", "编组", "功率(kW)", "制动(m/s²)",
                         "区间时间(秒)", "来源", "JSON原值(秒)"])
        for r in rows:
            writer.writerow([
                r.line_id, r.line_name, r.direction_id, r.direction_key,
                r.from_station, r.to_station,
                "" if r.distance_km is None else f"{r.distance_km:.6f}",
                f"{r.speed_kmh:.0f}", r.formation, f"{r.power_kw:.0f}",
                f"{r.brake:.2f}", f"{r.seconds:.3f}", r.source,
                "" if r.raw_run_time is None else f"{r.raw_run_time:.3f}",
            ])


def write_json(path: Path, rows: list[RunTimeRow]) -> None:
    """以 UTF-8 缩进格式写出 JSON 文件。"""
    data = [{
        "line_id": r.line_id, "line_name": r.line_name,
        "direction_id": r.direction_id, "direction_key": r.direction_key,
        "from_station": r.from_station, "to_station": r.to_station,
        "distance_km": r.distance_km, "speed_kmh": r.speed_kmh,
        "formation": r.formation, "power_kw": r.power_kw, "brake": r.brake,
        "seconds": round(r.seconds, 3), "source": r.source,
        "raw_run_time": r.raw_run_time,
    } for r in rows]
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser(description="按手机端算法解析地铁区间时间")
    parser.add_argument("input", type=Path, help="地图 JSON 或 .bmetro(gzip) 文件")
    parser.add_argument("-o", "--output", type=Path, help="输出 CSV 路径")
    parser.add_argument("--json", dest="json_output", type=Path, help="同时输出 JSON 路径")
    parser.add_argument("--only-model", action="store_true", help="忽略 run_time_seconds，全部用模型计算")
    args = parser.parse_args()

    doc = load_json(args.input)
    rows = extract_rows(doc)
    if args.only_model:
        for r in rows:
            if r.distance_km and r.distance_km > 0 and r.speed_kmh > 0:
                r.seconds = compute_segment_time(r.distance_km, r.formation,
                                                 r.speed_kmh, r.power_kw, r.brake)
                r.source = "model"

    output = args.output or args.input.with_name(args.input.stem + "_区间时间.csv")
    write_csv(output, rows)
    if args.json_output:
        write_json(args.json_output, rows)

    measured = sum(1 for r in rows if r.source == "measured")
    modeled = sum(1 for r in rows if r.source == "model")
    unknown = len(rows) - measured - modeled
    print(f"已解析 {len(rows)} 个区间：实测 {measured}，模型 {modeled}，缺失数据 {unknown}")
    print(f"CSV: {output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
