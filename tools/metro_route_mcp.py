#!/usr/bin/env python3
"""把 Android 端 MetroGraph 的路径规划能力封装成 MCP 服务。

默认使用项目里的深圳地铁地图（exports/2026-11-22/深圳地铁.bmetro），
也可以通过 --map 参数或 METRO_MAP_PATH 环境变量指定其他地图。

启动方式：
    python tools/metro_route_mcp.py                       # stdio，供 MCP 客户端连接
    python tools/metro_route_mcp.py --transport sse       # SSE
    python tools/metro_route_mcp.py --transport streamable-http --port 8000

提供的工具：
    find_metro_route  - 按权重查询两点之间的地铁路线
    search_stations   - 搜索站名
    list_weight_presets - 列出内置权重方案和别名
    describe_map      - 查看地图概况
    find_nearest_station - 输入具体地址，查询最近的地铁站
"""

from __future__ import annotations

import argparse
import math
import os
from datetime import datetime
from pathlib import Path
from typing import Any, Optional

from mcp.server.fastmcp import FastMCP

from metro_route_core import (
    WEIGHT_ALIASES,
    WEIGHT_PRESETS,
    MetroRouter,
)
from nearest_station import find_nearest_station as find_nearest_station_impl

PROJECT_ROOT = Path(__file__).resolve().parents[1]

DEFAULT_MAP_PATH = Path(
    os.environ.get("METRO_MAP_PATH")
    or (PROJECT_ROOT / "exports" / "2026-11-22" / "深圳地铁.bmetro")
)

mcp = FastMCP(
    "metro-route",
    instructions="照搬 Android 端 MetroGraph 思路的地铁路径规划服务，支持按权重估算路线。",
)

_ROUTER_CACHE: dict[tuple[str, int, int], MetroRouter] = {}
_CACHE_LIMIT = 4


def resolve_map_path(map_path: Optional[str] = None) -> Path:
    """解析地图路径；相对路径先按当前目录，再按项目根目录查找。"""
    raw = Path(map_path).expanduser() if map_path else DEFAULT_MAP_PATH
    if not raw.is_absolute():
        candidates = [Path.cwd() / raw, PROJECT_ROOT / raw]
        raw = next((candidate for candidate in candidates if candidate.is_file()), candidates[0])
    path = raw.resolve()
    if not path.is_file():
        raise FileNotFoundError(f"地图文件不存在：{path}")
    return path


def get_router(map_path: Optional[str] = None) -> MetroRouter:
    """按文件路径 + 修改时间缓存 Router，避免每次工具调用都重新建图。"""
    path = resolve_map_path(map_path)
    stat = path.stat()
    key = (str(path), stat.st_mtime_ns, stat.st_size)
    cached = _ROUTER_CACHE.get(key)
    if cached is not None:
        return cached

    router = MetroRouter(path)
    while len(_ROUTER_CACHE) >= _CACHE_LIMIT:
        _ROUTER_CACHE.pop(next(iter(_ROUTER_CACHE)))
    _ROUTER_CACHE[key] = router
    return router


def json_safe(value: Any) -> Any:
    """把 inf / nan / Path 等转成 MCP JSON 可安全传输的值。"""
    if isinstance(value, float):
        if math.isinf(value):
            return "inf" if value > 0 else "-inf"
        if math.isnan(value):
            return None
        return value
    if isinstance(value, Path):
        return str(value)
    if isinstance(value, dict):
        return {str(k): json_safe(v) for k, v in value.items()}
    if isinstance(value, (list, tuple, set)):
        return [json_safe(v) for v in value]
    return value


def parse_departure_time(value: Optional[str]) -> Optional[datetime]:
    """解析可选的出发时间字符串，缺省时返回 None。"""
    if not value or not value.strip():
        return None
    raw = value.strip()
    if raw.endswith("Z"):
        raw = raw[:-1] + "+00:00"
    try:
        return datetime.fromisoformat(raw)
    except ValueError as exc:
        raise ValueError("departure_time 需要是 ISO 8601 格式，例如 2026-11-22T08:30") from exc


def error_result(operation: str, exc: Exception) -> dict[str, Any]:
    """把异常转成结构化的错误结果，便于 MCP 调用方展示。"""
    return {
        "ok": False,
        "operation": operation,
        "error": str(exc),
    }


def make_route_summary(result: dict[str, Any], router: MetroRouter) -> str:
    """把路线结果压缩成一行可读摘要。"""
    start = result.get("start", "")
    end = result.get("end", "")
    if not result.get("reachable"):
        suggestions = result.get("suggestions") or []
        hint = "、".join(suggestions[:5]) if suggestions else "无"
        return f"未找到从 {start} 到 {end} 的可达路径。可尝试的站点：{hint}。"

    segments = result.get("segments") or []
    line_names = []
    for segment in segments:
        name = segment.get("line_name", "")
        if name and name not in line_names:
            line_names.append(name)
    route_text = " → ".join(line_names) if line_names else "未知线路"
    minutes = round(float(result.get("total_time_seconds", 0)) / 60.0, 1)
    return (
        f"{start} → {end}：乘坐 {route_text}，换乘 {result.get('transfers', 0)} 次，"
        f"约 {minutes} 分钟，距离 {result.get('distance_km', 0)} km，"
        f"预计票价 ¥{float(result.get('fare_estimate', 0)):.2f}。"
    )


@mcp.tool(
    name="find_metro_route",
    description=(
        "按指定权重估算两个站点之间的地铁路线。权重支持 shortest_distance / balanced / "
        "fastest / least_transfer / least_station / least_money，也支持中文别名；"
        "返回站点序列、线路分段、距离、时间、换乘次数和票价估计。"
    ),
)
def find_metro_route(
    start: str,
    end: str,
    weight: str = "balanced",
    custom_weights: Optional[dict[str, float]] = None,
    map_path: Optional[str] = None,
    departure_time: Optional[str] = None,
    include_details: bool = True,
) -> dict[str, Any]:
    """查询两点之间的路线，逻辑与 Android 端 MetroGraph.findTransferPath 一致。"""
    try:
        router = get_router(map_path)
        result = router.find_route(
            start=(start or "").strip(),
            end=(end or "").strip(),
            weight_name=weight,
            custom_weights=custom_weights,
            departure_time=parse_departure_time(departure_time),
            include_details=include_details,
        )
        result["ok"] = bool(result.get("reachable"))
        result["summary"] = make_route_summary(result, router)
        return json_safe(result)
    except Exception as exc:  # 工具层返回结构化错误，便于客户端展示
        return json_safe(error_result("find_metro_route", exc))


@mcp.tool(
    name="search_stations",
    description="按名称搜索地图里的站点，并返回站点所在线路。",
)
def search_stations(
    query: str,
    limit: int = 8,
    map_path: Optional[str] = None,
) -> dict[str, Any]:
    """按关键字搜索地图中的站点。"""
    try:
        router = get_router(map_path)
        stations = router.suggest_stations(query, limit=max(1, min(int(limit), 50)))
        rows = []
        for station in stations:
            lines = sorted({
                router.lines.get(router.line_id(dir_key), {}).get("name", router.line_id(dir_key))
                for dir_key in router.station_lines.get(station, set())
            })
            rows.append({"name": station, "lines": lines})
        return json_safe({
            "ok": True,
            "map": router.map_path.name,
            "query": query,
            "count": len(rows),
            "stations": rows,
        })
    except Exception as exc:
        return json_safe(error_result("search_stations", exc))


@mcp.tool(
    name="list_weight_presets",
    description="列出所有内置权重方案、中文别名和默认方案。",
)
def list_weight_presets() -> dict[str, Any]:
    """列出可用的路线权重方案及其说明。"""
    descriptions = {
        "shortest_distance": "最短距离；money 权重为 inf，只走普通线路",
        "balanced": "均衡方案，对应 Android 端默认值",
        "fastest": "最短时间",
        "least_transfer": "最少换乘",
        "least_station": "最少站点",
        "least_money": "最低票价",
    }
    return json_safe({
        "ok": True,
        "default": "balanced",
        "presets": [
            {
                "name": name,
                "description": descriptions.get(name, ""),
                "weights": weights,
            }
            for name, weights in WEIGHT_PRESETS.items()
        ],
        "aliases": WEIGHT_ALIASES,
    })


@mcp.tool(
    name="describe_map",
    description="查看当前地图的线路、方向、站点、实测区间和运营规则概况。",
)
def describe_map(map_path: Optional[str] = None) -> dict[str, Any]:
    """输出地图的基本信息与可用站点统计。"""
    try:
        router = get_router(map_path)
        directions = []
        for key, info in sorted(router.dir_info.items()):
            line = router.lines.get(info["line_id"], {})
            directions.append({
                "key": key,
                "line_id": info["line_id"],
                "line_name": line.get("name", info["line_id"]),
                "start": info["start"],
                "end": info["end"],
                "station_count": len(info["stations"]),
                "is_loop": info["is_loop"],
                "direction_type": info.get("direction_type", ""),
                "special": line.get("special", False),
            })
        special_lines = [
            {"id": line_id, "name": line["name"]}
            for line_id, line in sorted(router.lines.items())
            if line["special"]
        ]
        return json_safe({
            "ok": True,
            "map": router.map_path.name,
            "map_path": str(router.map_path),
            "city": router.key_city,
            "station_count": len(router.station_names()),
            "line_count": len(router.lines),
            "direction_count": len(router.dir_info),
            "measured_segment_count": len(router.measured),
            "speed_limit_count": len(router.speed_limits),
            "headway_rule_count": len(router.headway_rules),
            "crowd_rule_count": len(router.crowd_rules),
            "special_lines": special_lines,
            "directions": directions,
        })
    except Exception as exc:
        return json_safe(error_result("describe_map", exc))


@mcp.tool(
    name="find_nearest_station",
    description=(
        "输入一个具体地址，返回离它最近的地铁站。地址里有站名时直接命中；"
        "否则先做地理编码（默认 Nominatim，可选 amap_web 爬虫兜底），"
        "再用地图自带站点经纬度算直线距离。"
    ),
)
def find_nearest_station(
    address: str,
    map_path: Optional[str] = None,
    provider: str = "auto",
    city: Optional[str] = None,
    limit: int = 3,
    geocode_timeout: float = 10.0,
) -> dict[str, Any]:
    """查询地址附近最近的地铁站。"""
    try:
        router = get_router(map_path)
        result = find_nearest_station_impl(
            address=address,
            router=router,
            provider=provider,
            city=city,
            limit=limit,
            timeout=geocode_timeout,
        )
        return json_safe(result)
    except Exception as exc:
        return json_safe(error_result("find_nearest_station", exc))


def main(argv: Optional[list[str]] = None) -> None:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    global DEFAULT_MAP_PATH

    parser = argparse.ArgumentParser(description="地铁路径规划 MCP 服务")
    parser.add_argument("--map", dest="map_path", help="默认地图文件（.json 或 .bmetro）")
    parser.add_argument(
        "--transport",
        choices=("stdio", "sse", "streamable-http"),
        default="stdio",
        help="传输方式，默认 stdio",
    )
    parser.add_argument("--host", default="127.0.0.1", help="SSE / HTTP 监听地址")
    parser.add_argument("--port", type=int, default=8000, help="SSE / HTTP 监听端口")
    parser.add_argument("--debug", action="store_true", help="开启调试日志")
    args = parser.parse_args(argv)

    if args.map_path:
        DEFAULT_MAP_PATH = resolve_map_path(args.map_path)
    else:
        DEFAULT_MAP_PATH = resolve_map_path()

    mcp.settings.host = args.host
    mcp.settings.port = args.port
    mcp.settings.debug = args.debug
    mcp.run(transport=args.transport)


if __name__ == "__main__":
    main()
