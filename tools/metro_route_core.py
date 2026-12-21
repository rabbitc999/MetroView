"""Android MetroGraph 路径规划算法的 Python 移植版。

不依赖 Android SDK；地图 JSON / .bmetro(gzip) 直接来自项目导出的地图文件。
核心逻辑对应：
- MetroGraph.findTransferPath / findTransferPathInternal：分层图 Dijkstra
- computeEdgeCost：距离 + 时间 + 站数 + 换乘 + 拥挤度
- GraphKeyUtils.isEndEqual / countTransfers / PrefixFilter
- TimeCalculator：运行时间、停站、换乘、候车、拥挤度
- SearchWeight / FareCalculator（票价部分为等价简化估算）
"""

from __future__ import annotations

import heapq
import math
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Iterable, Optional

from compute_run_times import (
    DEFAULT_BRAKE_DECEL,
    DEFAULT_FORMATION,
    DEFAULT_POWER_KW,
    compute_segment_time,
    load_json,
    make_dir_key,
)

INF = float("inf")

WEIGHT_PRESETS: dict[str, dict[str, float]] = {
    # 对应 SearchWeight.getShortestWeight()，moneyWeight = INF 表示只走普通线路。
    "shortest_distance": {
        "distance": 1.0, "transfer": 0.0, "money": INF,
        "time": 0.0, "station": 0.0, "crowd": 0.0,
    },
    # 对应 SearchWeight.fromContext 的默认值。
    "balanced": {
        "distance": 0.02, "transfer": 0.5, "money": 0.2,
        "time": 0.01, "station": 0.1, "crowd": 0.1,
    },
    "fastest": {
        "distance": 0.0, "transfer": 0.05, "money": 0.1,
        "time": 1.0, "station": 0.01, "crowd": 0.1,
    },
    "least_transfer": {
        "distance": 0.001, "transfer": 10.0, "money": 0.1,
        "time": 0.001, "station": 0.01, "crowd": 0.0,
    },
    "least_station": {
        "distance": 0.01, "transfer": 0.5, "money": 0.1,
        "time": 0.01, "station": 1.0, "crowd": 0.0,
    },
    "least_money": {
        "distance": 0.01, "transfer": 0.1, "money": 1.0,
        "time": 0.01, "station": 0.01, "crowd": 0.0,
    },
}

WEIGHT_ALIASES: dict[str, str] = {
    "最短距离": "shortest_distance",
    "最短": "shortest_distance",
    "distance": "shortest_distance",
    "均衡": "balanced",
    "默认": "balanced",
    "最短时间": "fastest",
    "最快": "fastest",
    "time": "fastest",
    "最少换乘": "least_transfer",
    "换乘": "least_transfer",
    "transfer": "least_transfer",
    "最少站点": "least_station",
    "站点": "least_station",
    "station": "least_station",
    "最低票价": "least_money",
    "票价": "least_money",
    "money": "least_money",
}


@dataclass
class SearchWeight:
    distance: float = 0.02
    transfer: float = 0.5
    money: float = 0.2
    time: float = 0.01
    station: float = 0.1
    crowd: float = 0.1

    @classmethod
    def from_name(cls, name: str, overrides: Optional[dict[str, float]] = None) -> "SearchWeight":
        """按名称或别名构造权重配置，并允许覆盖单项权重。"""
        key = WEIGHT_ALIASES.get(name, name)
        preset = WEIGHT_PRESETS.get(key)
        if preset is None:
            raise ValueError(f"未知权重方案：{name}；可选：{', '.join(WEIGHT_PRESETS)}")
        values = dict(preset)
        if overrides:
            aliases = {
                "distance_weight": "distance", "length_weight": "distance", "distance": "distance",
                "transfer_weight": "transfer", "transfer": "transfer",
                "money_weight": "money", "money": "money",
                "time_weight": "time", "time": "time",
                "station_weight": "station", "station": "station",
                "crowd_weight": "crowd", "crowd": "crowd",
            }
            for source_key, value in overrides.items():
                target = aliases.get(source_key)
                if target is None:
                    raise ValueError(f"未知权重字段：{source_key}")
                values[target] = float(value)
        return cls(**values)


@dataclass
class PathResult:
    transfers: int
    cost: float
    path: list[str] = field(default_factory=list)
    fare: float = 0.0
    removed_blocks: int = 0


def parse_node(node: str) -> tuple[str, str]:
    """拆分分层图节点为（方向键, 站名）。"""
    idx = node.rfind("|")
    return node[:idx], node[idx + 1:]


def make_node(dir_key: str, station: str) -> str:
    """由方向键与站名生成分层图节点标识。"""
    return f"{dir_key}|{station}"


def is_closed(status: Optional[str]) -> bool:
    """判断站点或换乘状态是否不可通行。"""
    return status not in (None, "operating", "out_station")


def parse_hhmm(value: str) -> int:
    """把 HH:MM 时间串转换为当天分钟数。"""
    hour, minute = value.split(":")[:2]
    return int(hour) * 60 + int(minute)


def prefix_filter(path: list[str]) -> tuple[list[str], int]:
    """对应 Android 端 PrefixFilter.filterUniquePrefixBlocksWithCount。

    路径按线路前缀分块，只保留一个块的孤立体（通常是换乘瞬间）
    会被删掉，避免展示"换了一条线又立刻换回来"的噪声。
    """
    if not path:
        return [], 0
    result: list[str] = []
    removed = 0
    i = 0
    while i < len(path):
        prefix = path[i].split("|", 1)[0]
        j = i
        while j < len(path) and path[j].split("|", 1)[0] == prefix:
            j += 1
        if j - i > 1:
            result.extend(path[i:j])
        else:
            removed += 1
        i = j
    return result, removed


class MetroRouter:
    def __init__(self, map_path: str | Path):
        """初始化对象：加载输入数据并建立内部索引。"""
        self.map_path = Path(map_path)
        self.doc = load_json(self.map_path)
        self.key_city = self.doc.get("key_city", "")
        self.lines: dict[str, dict[str, Any]] = {}
        self.dir_info: dict[str, dict[str, Any]] = {}
        self.adj: dict[str, dict[str, dict[str, float]]] = defaultdict(
            lambda: defaultdict(dict))
        self.measured: dict[tuple[str, str, str], float] = {}
        self.graph: dict[str, set[str]] = defaultdict(set)
        self.station_lines: dict[str, set[str]] = defaultdict(set)
        self.station_coords: dict[str, tuple[float, float]] = {}
        self.station_line_status: dict[str, dict[str, str]] = {}
        self.transfer_status: dict[str, dict[str, str]] = {}
        self.special_transfer: dict[str, float] = {}
        self.speed_limits: dict[tuple[str, str, str], float] = {}
        self.headway_rules: list[dict[str, Any]] = self.doc.get("headway_rules") or []
        self.crowd_rules: list[dict[str, Any]] = self.doc.get("crowd_rules") or []
        self._build()

        params = self.doc.get("operation_params") or {}
        self.avg_transfer_time = float(params.get("inner_transfer_time", 120))
        self.out_station_transfer_time = float(params.get("out_station_transfer_time", 300))
        self.avg_stop_time = float(params.get("dwell_time", 45))
        self.entry_time = float(params.get("entry_time", 120))
        self.default_board_time = 3.0
        self.price = self.doc.get("price") or {}

    # -------------------- 建图 --------------------
    def _build(self) -> None:
        """从地图文档构建线路、方向、邻接表与换乘关系。"""
        for line_id, line in (self.doc.get("lines") or {}).items():
            formation = line.get("formation") or DEFAULT_FORMATION
            if isinstance(formation, list):
                formation = formation[0] if formation else DEFAULT_FORMATION
            self.lines[line_id] = {
                "id": line_id,
                "name": line.get("name") or line_id,
                "city": line.get("city") or self.key_city,
                "maxspeed": float(line.get("maxspeed") or 0),
                "formation": str(formation),
                "power": float(line.get("power_kw") or DEFAULT_POWER_KW),
                "brake": float(line.get("brake") or DEFAULT_BRAKE_DECEL),
                "special": bool(line.get("special")),
            }

        for rule in self.doc.get("speed_limits") or []:
            key = (rule.get("direction_key", ""), rule.get("from_station", ""),
                   rule.get("to_station", ""))
            speed = rule.get("speed_kmh")
            if isinstance(speed, (int, float)) and speed > 0:
                self.speed_limits[key] = float(speed)

        # 分层图：同一方向内按站序连有向边，跨方向仅在同站换乘处连边。
        # 方向与区间边
        for line_id, line in self.lines.items():
            raw_line = (self.doc.get("lines") or {}).get(line_id, {})
            for index, direction in enumerate(raw_line.get("direction") or []):
                if direction.get("is_fast") or direction.get("is_future"):
                    continue
                stations = direction.get("station") or []
                names = [s.get("name") for s in stations if s.get("name")]
                if len(names) < 2:
                    continue
                start = direction.get("start") or names[0]
                end = direction.get("end") or names[-1]
                dir_key = make_dir_key(line_id, start, end)
                dir_id = direction.get("id") or f"{line_id}-{index + 1}"
                is_loop = bool(direction.get("is_loop"))
                self.dir_info[dir_key] = {
                    "line_id": line_id, "id": str(dir_id), "start": start, "end": end,
                    "stations": names, "is_loop": is_loop,
                    "direction_type": str(direction.get("direction_type") or ""),
                }

                for i, station in enumerate(names):
                    self.station_lines[station].add(dir_key)
                    if i >= len(names) - 1:
                        continue
                    nxt = names[i + 1]
                    raw = stations[i]  # names 过滤掉空项后索引可能偏移，按 name 再找一次
                    raw = next((s for s in stations if s.get("name") == station), raw)
                    dist = raw.get("next")
                    if isinstance(dist, (int, float)) and dist > 0:
                        self.adj[dir_key][station][nxt] = float(dist)
                        self.adj[dir_key][nxt][station] = float(dist)
                    run_time = raw.get("run_time_seconds")
                    if (isinstance(run_time, (int, float)) and math.isfinite(run_time)
                            and run_time > 0):
                        self.measured[(dir_key, station, nxt)] = float(run_time)
                    self._add_directed_edge(make_node(dir_key, station),
                                            make_node(dir_key, nxt))

                if is_loop:
                    last = names[-1]
                    first = names[0]
                    raw = next((s for s in stations if s.get("name") == last), {})
                    dist = raw.get("next")
                    if isinstance(dist, (int, float)) and dist > 0:
                        self.adj[dir_key][last][first] = float(dist)
                        self.adj[dir_key][first][last] = float(dist)
                    run_time = raw.get("run_time_seconds")
                    if (isinstance(run_time, (int, float)) and math.isfinite(run_time)
                            and run_time > 0):
                        self.measured[(dir_key, last, first)] = float(run_time)
                    self._add_directed_edge(make_node(dir_key, last),
                                            make_node(dir_key, first))

        # 换乘边只连不同线路的方向；站内换乘状态为 closed 时直接跳过。
        # 站点线路状态、换乘状态、换乘边
        stations_doc = self.doc.get("stations") or []
        if isinstance(stations_doc, dict):
            station_iter = stations_doc.items()
        else:
            station_iter = ((s.get("name", ""), s) for s in stations_doc if s.get("name"))
        for station, info in station_iter:
            lon, lat = info.get("lon"), info.get("lat")
            if isinstance(lon, (int, float)) and isinstance(lat, (int, float)):
                self.station_coords[station] = (float(lat), float(lon))
            status_map: dict[str, str] = {}
            for entry in info.get("lines") or []:
                line_id = entry.get("id")
                if line_id:
                    status_map[line_id] = entry.get("status") or "operating"
                    if not is_closed(status_map[line_id]):
                        dir_key = make_dir_key(line_id, entry.get("start", ""),
                                               entry.get("end", ""))
                        self.station_lines[station].add(dir_key)
            self.station_line_status[station] = status_map

            transfer_map: dict[str, str] = {}
            for key, value in (info.get("transfers") or {}).items():
                status = "operating"
                if isinstance(value, dict):
                    status = value.get("status") or "operating"
                    time = value.get("time")
                    if isinstance(time, (int, float)) and time > 0:
                        self.special_transfer[f"{station}|{key}"] = float(time)
                        parts = key.split("|")
                        if len(parts) >= 2:
                            self.special_transfer[f"{station}|{parts[1]}|{parts[0]}"] = float(time)
                elif isinstance(value, str):
                    status = value
                transfer_map[key] = status
            self.transfer_status[station] = transfer_map

            dir_keys = sorted(self.station_lines.get(station, set()))
            for i, dk1 in enumerate(dir_keys):
                for dk2 in dir_keys[i + 1:]:
                    if dk1.split("|")[0] == dk2.split("|")[0]:
                        continue
                    status = self.transfer_status_between(station, dk1, dk2)
                    if is_closed(status):
                        continue
                    self._add_undirected_edge(make_node(dk1, station),
                                              make_node(dk2, station))

        # 站点 lines 为空时，用方向列表兜底
        for dir_key, info in self.dir_info.items():
            for station in info["stations"]:
                self.station_lines[station].add(dir_key)

    def _add_directed_edge(self, n1: str, n2: str) -> None:
        """同一方向内的边必须按站点顺序有向，否则环线内外环会走反。"""
        self.graph[n1].add(n2)

    def _add_undirected_edge(self, n1: str, n2: str) -> None:
        """在分层图中加入无向边，允许两个方向互相通行。"""
        self.graph[n1].add(n2)
        self.graph[n2].add(n1)

    # -------------------- 基础查询 --------------------
    @staticmethod
    def line_id(dir_key: str) -> str:
        """从方向键中提取线路 ID。"""
        return dir_key.split("|", 1)[0]

    def is_special_dir(self, dir_key: str) -> bool:
        """判断方向是否属于特殊线路。"""
        line = self.lines.get(self.line_id(dir_key))
        return bool(line and line["special"])

    def station_status(self, station: str, dir_key: str) -> str:
        """查询站点在指定方向上的运营状态。"""
        return self.station_line_status.get(station, {}).get(self.line_id(dir_key), "operating")

    def transfer_status_between(self, station: str, dk1: str, dk2: str) -> str:
        """查询同一站点两个方向之间的换乘状态。"""
        table = self.transfer_status.get(station)
        if not table:
            return "operating"
        l1, l2 = self.line_id(dk1), self.line_id(dk2)
        key = f"{l1}|{l2}" if l1 < l2 else f"{l2}|{l1}"
        return table.get(key, "operating")

    def transfer_time(self, station: str, dk1: str, dk2: str) -> float:
        """查询站点内换乘所需时间，优先使用特殊配置。"""
        l1, l2 = self.line_id(dk1), self.line_id(dk2)
        for key in (f"{station}|{l1}|{l2}", f"{station}|{l2}|{l1}"):
            value = self.special_transfer.get(key, 0)
            if value > 0:
                return value
        status = self.transfer_status_between(station, dk1, dk2)
        return self.out_station_transfer_time if status == "out_station" else self.avg_transfer_time

    @staticmethod
    def _day_names(dt: datetime) -> list[str]:
        """把日期时间转成星期名列表，供时段规则匹配使用。"""
        return [dt.strftime("%A")]

    @staticmethod
    def _rule_matches(rule: dict[str, Any], dt: datetime) -> bool:
        """判断时段规则是否覆盖给定时间，用于发车间隔与拥挤度。"""
        days = rule.get("days")
        if days:
            day = dt.strftime("%A")
            if day not in days:
                return False
        start = rule.get("start_time")
        end = rule.get("end_time")
        if not start or not end:
            return False
        minutes = dt.hour * 60 + dt.minute
        return parse_hhmm(start) <= minutes < parse_hhmm(end)

    def find_headway(self, line_id: str, dt: datetime) -> int:
        """按线路与日期查询匹配的发车间隔。"""
        for rule in self.headway_rules:
            if rule.get("line_id") == line_id and self._rule_matches(rule, dt):
                return int(rule.get("interval_seconds", 120))
        return 120

    def find_crowd_factor(self, dir_key: str, dt: datetime) -> float:
        """按方向与日期查询匹配的拥挤度系数。"""
        for rule in self.crowd_rules:
            if rule.get("direction_key") != dir_key:
                continue
            factor = rule.get("factor")
            if not isinstance(factor, (int, float)) or factor <= 0:
                continue
            if self._rule_matches(rule, dt):
                return float(factor)
        return 1.0

    def transfer_wait_time(self, dir_key: str, dt: datetime) -> float:
        """估算换乘后的候车时间，含拥挤度修正。"""
        headway = self.find_headway(self.line_id(dir_key), dt)
        crowd = self.find_crowd_factor(dir_key, dt)
        return headway / 2.0 + self.default_board_time + (crowd - 1.0) * headway

    def run_time(self, dir_key: str, from_station: str, to_station: str) -> float:
        """查询区间运行时间：优先实测值，否则按模型估算。"""
        measured = self.measured.get((dir_key, from_station, to_station))
        if measured is not None:
            return measured
        distance = self.adj.get(dir_key, {}).get(from_station, {}).get(to_station)
        if distance is None:
            distance = self.adj.get(dir_key, {}).get(to_station, {}).get(from_station)
        if distance is None or distance <= 0:
            return 0.0
        line = self.lines.get(self.line_id(dir_key), {})
        speed = self.speed_limits.get((dir_key, from_station, to_station),
                                      line.get("maxspeed", 0))
        if speed <= 0:
            return 0.0
        return compute_segment_time(distance, line.get("formation", DEFAULT_FORMATION),
                                    speed, line.get("power", DEFAULT_POWER_KW),
                                    line.get("brake", DEFAULT_BRAKE_DECEL))

    def distance_between(self, dir_key: str, a: str, b: str) -> float:
        """查询某方向上两站之间的区间距离。"""
        value = self.adj.get(dir_key, {}).get(a, {}).get(b)
        if value is None:
            value = self.adj.get(dir_key, {}).get(b, {}).get(a)
        return value or 0.0

    def is_end_equal(self, dk1: str, dk2: str) -> bool:
        """判断两个方向是否终点相同或互为环线。"""
        if self.line_id(dk1) != self.line_id(dk2):
            return False
        parts1, parts2 = dk1.split("|"), dk2.split("|")
        if len(parts1) < 3 or len(parts2) < 3:
            return False
        info1 = self.dir_info.get(dk1, {})
        info2 = self.dir_info.get(dk2, {})
        if info1.get("is_loop") and info2.get("is_loop"):
            return True
        start1, end1 = parts1[1], parts1[2]
        start2, end2 = parts2[1], parts2[2]
        return end1 == end2 or start1 == end2 or start2 == end1

    @staticmethod
    def count_transfers(path: list[str]) -> int:
        """按线路 ID 变化统计换乘次数。"""
        transfers = 0
        for i in range(len(path) - 1):
            d1 = parse_node(path[i])[0]
            d2 = parse_node(path[i + 1])[0]
            if d1.split("|", 1)[0] != d2.split("|", 1)[0]:
                transfers += 1
        return transfers

    # -------------------- Dijkstra --------------------
    def _edge_cost(self, from_node: str, to_node: str, weight: SearchWeight,
                   exclude_special: bool, dt: datetime) -> float:
        """计算分层图中一条边的综合代价；返回负值表示禁行。"""
        from_dir, from_station = parse_node(from_node)
        to_dir, to_station = parse_node(to_node)

        # 只要方向键变了就是一次“换乘/换方向”。Android 端用 isEndEqual 判断，
        # 会把支线反向切换误判成同方向，再因查不到 adj[站][站] 而禁行。
        # 这里按实际物理行为处理：同站换方向允许通行，但换乘次数仍按 lineId 统计。
        if from_dir != to_dir:
            status = self.transfer_status_between(from_station, from_dir, to_dir)
            if is_closed(status):
                return -1.0
            walk = self.transfer_time(from_station, from_dir, to_dir)
            wait = self.transfer_wait_time(to_dir, dt)
            return weight.transfer + weight.time * (walk + wait)

        if exclude_special and self.is_special_dir(from_dir):
            return -1.0
        distance = self.adj.get(from_dir, {}).get(from_station, {}).get(to_station)
        if distance is None:
            distance = self.adj.get(from_dir, {}).get(to_station, {}).get(from_station)
        if distance is None:
            return -1.0

        segment_time = self.run_time(from_dir, from_station, to_station)
        cost = (weight.distance * distance
                + weight.time * segment_time
                + weight.station)
        if weight.crowd > 0:
            factor = self.find_crowd_factor(from_dir, dt)
            if factor > 1.0:
                cost += weight.crowd * (factor - 1.0)
        return cost

    def find_path_internal(self, start: str, end: str, weight: SearchWeight,
                           exclude_special: bool, dt: datetime) -> PathResult:
        """在分层图上执行 Dijkstra，返回路径与换乘数。"""
        if start == end:
            dirs = sorted(self.station_lines.get(start, set()))
            if exclude_special:
                dirs = [d for d in dirs if not self.is_special_dir(d)]
            if not dirs:
                return PathResult(0, 0.0, [])
            return PathResult(0, 0.0, [make_node(dirs[0], start)])

        start_dirs = sorted(self.station_lines.get(start, set()))
        end_dirs = sorted(self.station_lines.get(end, set()))
        if not start_dirs or not end_dirs:
            return PathResult(-1, 0.0, [])

        def usable(station: str, dir_key: str) -> bool:
            """判断站点在指定方向上是否开放且不属于特殊线路。"""
            if is_closed(self.station_status(station, dir_key)):
                return False
            if exclude_special and self.is_special_dir(dir_key):
                return False
            return True

        start_dirs = [d for d in start_dirs if usable(start, d)]
        end_dirs = [d for d in end_dirs if usable(end, d)]
        if not start_dirs or not end_dirs:
            return PathResult(-1, 0.0, [])

        dist: dict[str, float] = {}
        prev: dict[str, str] = {}
        heap: list[tuple[float, str]] = []
        for dir_key in start_dirs:
            node = make_node(dir_key, start)
            dist[node] = 0.0
            heapq.heappush(heap, (0.0, node))

        found: Optional[str] = None
        cost_value = 0.0
        while heap:
            cost, node = heapq.heappop(heap)
            if cost > dist.get(node, INF) + 1e-9:
                continue
            dir_key, station = parse_node(node)
            if station == end:
                if not usable(end, dir_key):
                    continue
                found = node
                break
            for neighbor in self.graph.get(node, ()):
                edge_cost = self._edge_cost(node, neighbor, weight, exclude_special, dt)
                if edge_cost < 0:
                    continue
                new_cost = cost + edge_cost
                if new_cost < dist.get(neighbor, INF) - 1e-9:
                    dist[neighbor] = new_cost
                    prev[neighbor] = node
                    cost_value = new_cost
                    heapq.heappush(heap, (new_cost, neighbor))

        if found is None:
            return PathResult(-1, 0.0, [])

        path = []
        node = found
        while node in prev:
            path.append(node)
            node = prev[node]
        path.append(node)
        path.reverse()
        return PathResult(self.count_transfers(path), cost_value, path)

    # -------------------- 指标计算 --------------------
    def compute_path_distance(self, path: list[str]) -> float:
        """累计路径中同方向相邻站的距离（km）。"""
        total = 0.0
        for i in range(len(path) - 1):
            d1, s1 = parse_node(path[i])
            d2, s2 = parse_node(path[i + 1])
            if d1 == d2:
                total += self.distance_between(d1, s1, s2)
        return total

    def compute_train_time(self, path: list[str]) -> float:
        """累计路径中同方向区间的乘车时间。"""
        total = 0.0
        current_dir: Optional[str] = None
        prev_station = ""
        for node in path:
            dir_key, station = parse_node(node)
            if current_dir is None:
                current_dir, prev_station = dir_key, station
                continue
            if dir_key != current_dir:
                current_dir, prev_station = dir_key, station
                continue
            time = self.run_time(dir_key, prev_station, station)
            if math.isfinite(time):
                total += time
            prev_station = station
        return total

    def compute_transfer_time(self, path: list[str], dt: datetime) -> float:
        """累计路径中换乘站的步行与候车时间。"""
        total = 0.0
        prev_dir: Optional[str] = None
        for i, node in enumerate(path):
            dir_key, _ = parse_node(node)
            if prev_dir is None:
                prev_dir = dir_key
                continue
            if dir_key != prev_dir:
                station = parse_node(path[i - 1])[1]
                total += self.transfer_time(station, prev_dir, dir_key)
                total += self.transfer_wait_time(dir_key, dt)
                prev_dir = dir_key
        return total

    def compute_stop_time(self, path: list[str]) -> float:
        """累计路径上的停站时间。"""
        if len(path) < 2:
            return 0.0
        total = 0.0
        for node in path[:-1]:
            dir_key, station = parse_node(node)
            custom = self.doc.get("station_stop_times", {}).get(f"{station}|{dir_key}")
            total += float(custom) if custom else self.avg_stop_time
        return total

    def compute_total_time(self, path: list[str], dt: datetime) -> float:
        """汇总乘车、换乘、停站与进出站时间。"""
        if not path:
            return 0.0
        first_dir = parse_node(path[0])[0]
        return (self.compute_train_time(path)
                + self.compute_transfer_time(path, dt)
                + self.compute_stop_time(path)
                + self.entry_time * 2
                + self.transfer_wait_time(first_dir, dt))

    def estimate_fare(self, path: list[str]) -> float:
        """按路径里程与票价配置估算票价。"""
        distance = self.compute_path_distance(path)
        price = self.price
        default_fare = float(price.get("default_fare", 2))
        segments = price.get("segments") or []
        for seg in segments:
            start = float(seg.get("rangeStart", 0))
            end = float(seg.get("rangeEnd", INF))
            if start <= distance < end:
                return float(seg.get("fare", default_fare))
        extension = price.get("linearExtension") or {}
        threshold = float(extension.get("threshold", INF))
        if distance >= threshold:
            base = float(extension.get("baseFare", default_fare))
            rate = float(extension.get("ratePerKm", 0))
            return base + (distance - threshold) * rate
        return default_fare

    # -------------------- 对外入口 --------------------
    def find_route(self, start: str, end: str, weight_name: str = "balanced",
                   custom_weights: Optional[dict[str, float]] = None,
                   departure_time: Optional[datetime] = None,
                   include_details: bool = True) -> dict[str, Any]:
        """对外路线查询入口：比较候选方案并附加时间与票价明细。"""
        # money 权重为 inf 的方案只走普通线路；候选间比较时票价仍要参与。
        weight = SearchWeight.from_name(weight_name, custom_weights)
        dt = departure_time or datetime.now()

        shortest_weight = SearchWeight.from_name("shortest_distance")
        candidates = [
            self.find_path_internal(start, end, weight, True, dt),
            self.find_path_internal(start, end, weight, False, dt),
            self.find_path_internal(start, end, shortest_weight, True, dt),
        ]
        result1, result2, shortest = candidates
        for result in candidates:
            if result.path:
                filtered, removed = prefix_filter(result.path)
                result.path = filtered
                # 不能直接减去被删节点数：删掉一个中间线路节点会同时消掉前后两次换乘。
                # 按 Android 端 countTransfers 的口径（lineId 变化）重新统计。
                result.transfers = self.count_transfers(filtered) if filtered else max(0, result.transfers - removed)
                result.removed_blocks = removed

        fare1 = self.estimate_fare(shortest.path) if shortest.path else 2.0
        fare2 = self.estimate_fare(result2.path) if result2.path else 2.0

        if weight.money == INF and result1.transfers != -1 and result1.path:
            chosen = result1
            chosen.fare = fare1
        elif result1.transfers == -1 or not result1.path:
            chosen = result2
            chosen.fare = fare2
        else:
            cost1 = result1.cost + fare1 * weight.money
            cost2 = result2.cost + fare2 * weight.money
            chosen = result1 if cost1 < cost2 else result2
            chosen.fare = fare1 if chosen is result1 else fare2
            chosen.cost = min(cost1, cost2)

        response: dict[str, Any] = {
            "map": self.map_path.name,
            "start": start,
            "end": end,
            "weight": weight_name,
            "weights": {
                "distance": weight.distance, "transfer": weight.transfer,
                "money": weight.money, "time": weight.time,
                "station": weight.station, "crowd": weight.crowd,
            },
            "departure_time": dt.isoformat(timespec="minutes"),
            "reachable": bool(chosen.path) and chosen.transfers != -1,
            "transfers": chosen.transfers,
            "cost": chosen.cost,
            "fare_estimate": chosen.fare,
        }
        if not response["reachable"]:
            response["message"] = "未找到可达路径"
            response["suggestions"] = self.suggest_stations(start) + self.suggest_stations(end)
            return response

        response["path_nodes"] = chosen.path
        # 分层图在换乘站会出现同名的两个节点，展示用站点序列去掉相邻重复项。
        stations: list[str] = []
        for node in chosen.path:
            station = parse_node(node)[1]
            if not stations or stations[-1] != station:
                stations.append(station)
        response["stations"] = stations
        response["distance_km"] = round(self.compute_path_distance(chosen.path), 4)
        response["total_time_seconds"] = round(self.compute_total_time(chosen.path, dt), 3)
        response["train_time_seconds"] = round(self.compute_train_time(chosen.path), 3)
        response["transfer_time_seconds"] = round(self.compute_transfer_time(chosen.path, dt), 3)
        response["stop_time_seconds"] = round(self.compute_stop_time(chosen.path), 3)
        if include_details:
            response["segments"] = self.describe_segments(chosen.path, dt)
        return response

    def direction_display(self, dir_key: str, segment_stations: list[str]) -> str:
        """生成与 Android 端一致的“开往 XXX”方向文案。

        Android 端把环线 direction_type 原文存成大写 INNER/OUTER，却用小写比较，
        导致“内环/外环”永远显示不出来。这里统一转小写修复这个问题。
        """
        info = self.dir_info.get(dir_key, {})
        stations = info.get("stations") or []
        if info.get("is_loop") and len(stations) > 1:
            dtype = str(info.get("direction_type") or "").strip().lower()
            if dtype == "inner":
                return f"{stations[1]}（内环）"
            if dtype == "outer":
                return f"{stations[1]}（外环）"
            return str(info.get("end", ""))

        # 普通线路：按实际乘坐方向决定终点，反向乘坐时应显示 start。
        if len(segment_stations) >= 2 and stations:
            first = next(
                (i for i, station in enumerate(stations) if station == segment_stations[0]),
                None,
            )
            last = next(
                (i for i, station in enumerate(stations) if station == segment_stations[-1]),
                None,
            )
            if first is not None and last is not None:
                return str(info["end"] if first < last else info["start"])
        return str(info.get("end", ""))

    def describe_segments(self, path: list[str], dt: datetime) -> list[dict[str, Any]]:
        """把路径切分成按线路/方向的分段并附带里程与时间。"""
        segments: list[dict[str, Any]] = []
        idx = 0
        while idx < len(path):
            dir_key, station = parse_node(path[idx])
            info = self.dir_info.get(dir_key, {})
            line = self.lines.get(self.line_id(dir_key), {})
            j = idx
            while j < len(path) and parse_node(path[j])[0] == dir_key:
                j += 1
            segment_stations = [parse_node(node)[1] for node in path[idx:j]]
            distance = 0.0
            run_time = 0.0
            for k in range(len(segment_stations) - 1):
                distance += self.distance_between(dir_key, segment_stations[k],
                                                  segment_stations[k + 1])
                run_time += self.run_time(dir_key, segment_stations[k],
                                          segment_stations[k + 1])
            segments.append({
                "line_id": info.get("line_id", self.line_id(dir_key)),
                "line_name": line.get("name", self.line_id(dir_key)),
                "direction_id": info.get("id", ""),
                "direction": f"开往 {self.direction_display(dir_key, segment_stations)}",
                "from": segment_stations[0],
                "to": segment_stations[-1],
                "stations": segment_stations,
                "distance_km": round(distance, 4),
                "run_time_seconds": round(run_time, 3),
            })
            idx = j
        return segments

    def suggest_stations(self, query: str, limit: int = 8) -> list[str]:
        """按输入关键字给出站点名称建议。"""
        query = (query or "").strip()
        if not query:
            return []
        exact = [s for s in self.station_lines if s == query]
        partial = [s for s in self.station_lines if query in s]
        return (exact + [s for s in partial if s not in exact])[:limit]

    def station_names(self) -> list[str]:
        """返回地图中所有站点名称。"""
        return sorted(self.station_lines)
