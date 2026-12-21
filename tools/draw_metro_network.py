#!/usr/bin/env python3
"""把地铁图编辑器的 JSON 数据绘制成线网 SVG / PNG。

输入格式：``{"bgSetting": {...}, "data": {"children": {...}}}``，
线路在 ``global_line_g``，站点在 ``global_station_g``。线路关节 ``joints``
自带画布坐标；部分站点点只有经纬度，按 ``relatedStationId`` 从对应线路关节取坐标。

用法：
    python tools/draw_metro_network.py
    python tools/draw_metro_network.py --input G:/北京地铁.json --no-png
    python tools/draw_metro_network.py --scale 0.08 --outdir tools/out/network
"""

from __future__ import annotations

import argparse
import html
import io
import json
import math
import os
import sys
from xml.sax.saxutils import escape

DEFAULT_INPUTS = [
    "G:/北京地铁.json",
    "G:/我的地铁图数据.json",
]
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load_doc(path: str) -> dict:
    """读取地图 JSON，兼容 gzip 压缩的导出文件。"""
    with io.open(path, encoding="utf-8") as handle:
        doc = json.load(handle)
    groups = doc["data"]["children"]
    return {
        "title": os.path.splitext(os.path.basename(path))[0],
        "lines": list((groups.get("global_line_g") or {}).get("children", {}).values()),
        "stations": list((groups.get("global_station_g") or {}).get("children", {}).values()),
    }


def index_joints(lines: list[dict]) -> dict[str, dict]:
    """站点 ID → 任意一个引用它的线路关节，用来补站点点缺失的 x/y。"""
    result: dict[str, dict] = {}
    for line in lines:
        for joint in line.get("joints") or []:
            station_id = joint.get("relatedStationId")
            if station_id and station_id not in result and "x" in joint and "y" in joint:
                result[station_id] = joint
    return result


def point_xy(point: dict, joint_by_station: dict[str, dict],
             station_id: str | None = None) -> tuple[float, float] | None:
    """把经纬度或已有 x/y 转换为绘图坐标。"""
    if "x" in point and "y" in point:
        return float(point["x"]), float(point["y"])
    # 站点点常只带 relatedLineId；按站点自身 ID 找回任一引用它的线路关节即可。
    joint = joint_by_station.get(station_id) or joint_by_station.get(point.get("relatedStationId"))
    if joint and "x" in joint and "y" in joint:
        return float(joint["x"]), float(joint["y"])
    return None


def rounded_path(joints: list[dict], closed: bool, default_radius: float) -> str:
    """生成带圆角的 SVG path；round 关节用二次贝塞尔切角。"""
    pts = [(float(j["x"]), float(j["y"])) for j in joints if "x" in j and "y" in j]
    if len(pts) < 2:
        return ""
    if closed and pts[0] != pts[-1]:
        pts.append(pts[0])

    def cut(prev: tuple[float, float], cur: tuple[float, float],
            nxt: tuple[float, float], radius: float) -> tuple[tuple[float, float], tuple[float, float]]:
        """按给定距离从线段上截取点，用于生成圆角。"""
        def toward(a: tuple[float, float], b: tuple[float, float], dist: float):
            """从起点朝终点方向移动指定距离得到新点。"""
            dx, dy = b[0] - a[0], b[1] - a[1]
            length = math.hypot(dx, dy)
            if length <= 0:
                return a
            step = min(dist, length * 0.45) / length
            return a[0] + dx * step, a[1] + dy * step

        incoming = toward(cur, prev, radius)
        outgoing = toward(cur, nxt, radius)
        return incoming, outgoing

    parts = [f"M {pts[0][0]:.2f} {pts[0][1]:.2f}"]
    for i in range(1, len(pts) - 1):
        joint = joints[i] if i < len(joints) else {}
        raw_radius = joint.get("r")
        radius = float(raw_radius) if raw_radius not in (None, "") else default_radius
        if radius <= 0:
            parts.append(f"L {pts[i][0]:.2f} {pts[i][1]:.2f}")
            continue
        _, outgoing = cut(pts[i - 1], pts[i], pts[i + 1], radius)
        parts.append(f"Q {pts[i][0]:.2f} {pts[i][1]:.2f} {outgoing[0]:.2f} {outgoing[1]:.2f}")
    parts.append(f"L {pts[-1][0]:.2f} {pts[-1][1]:.2f}")
    return " ".join(parts)


def collect_bounds(lines: list[dict], stations: list[dict], joint_by_station: dict[str, dict],
                   drawable_line_ids: set[str]):
    """收集线条与站点坐标的绘制范围。"""
    xs: list[float] = []
    ys: list[float] = []
    for line in lines:
        joints = line.get("joints") or []
        # 编辑器里有大量只有 1 个关节的占位线，它们可能在画布外，不能参与定界。
        if len(joints) < 2:
            continue
        for joint in joints:
            if "x" in joint and "y" in joint:
                xs.append(float(joint["x"]))
                ys.append(float(joint["y"]))
    for station in stations:
        name_pos = station.get("namePos") or {}
        if "x" in name_pos and "y" in name_pos:
            xs.append(float(name_pos["x"]))
            ys.append(float(name_pos["y"]))
        for point in station.get("points") or []:
            if point.get("relatedLineId") not in drawable_line_ids:
                continue
            xy = point_xy(point, joint_by_station, station.get("id"))
            if xy:
                xs.append(xy[0])
                ys.append(xy[1])
    if not xs:
        return 0.0, 0.0, 100.0, 100.0
    return min(xs), min(ys), max(xs), max(ys)


def render_svg(doc: dict, pad: float = 120.0) -> str:
    """把线网数据渲染成 SVG 字符串。"""
    lines = [line for line in doc["lines"] if not (line.get("style") or {}).get("hidden")]
    drawable_line_ids = {line["id"] for line in lines if len(line.get("joints") or []) >= 2}
    stations = []
    for station in doc["stations"]:
        if (station.get("style") or {}).get("hidden"):
            continue
        if any(p.get("relatedLineId") in drawable_line_ids for p in station.get("points") or []):
            stations.append(station)
    joint_by_station = index_joints(lines)
    min_x, min_y, max_x, max_y = collect_bounds(lines, stations, joint_by_station,
                                                drawable_line_ids)
    width, height = max_x - min_x + pad * 2, max_y - min_y + pad * 2

    shift_x, shift_y = pad - min_x, pad - min_y

    out: list[str] = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{width:.0f}" height="{height:.0f}" '
        f'viewBox="0 0 {width:.0f} {height:.0f}">',
        '<rect width="100%" height="100%" fill="#ffffff"/>',
        f'<text x="{pad:.0f}" y="{pad * 0.62:.0f}" font-size="46" font-weight="700" '
        f'fill="#1a1a1a">{escape(doc["title"])} · 线网图</text>',
        f'<g transform="translate({shift_x:.2f} {shift_y:.2f})">',
    ]

    # 线段
    for line in lines:
        style = line.get("style") or {}
        joints = line.get("joints") or []
        if len(joints) < 2:
            continue
        d = rounded_path(joints, bool(style.get("isClosed")),
                         float(style.get("roundCornerRadius") or 0))
        stroke = style.get("stroke") or "#888888"
        stroke_width = float(style.get("strokeWidth") or 6)
        dash = ""
        if style.get("pattern") == "railway" and style.get("dashArray"):
            dash = f' stroke-dasharray="{escape(str(style["dashArray"]))}"'
        out.append(f'<path d="{d}" fill="none" stroke="{escape(str(stroke))}" '
                   f'stroke-width="{stroke_width:g}" stroke-linecap="round" '
                   f'stroke-linejoin="round"{dash}/>')

    # 站点（同一站多个锚点分别画，Beijing 西直门/东直门有分离锚点）
    for station in stations:
        style = station.get("style") or {}
        radius = float(style.get("radius") or 6)
        stroke_width = float(style.get("strokeWidth") or 2)
        stroke = escape(str(style.get("stroke") or "#333333"))
        fill = escape(str(style.get("fill") or "#ffffff"))
        for point in station.get("points") or []:
            if point.get("relatedLineId") not in drawable_line_ids:
                continue
            xy = point_xy(point, joint_by_station, station.get("id"))
            if not xy:
                continue
            out.append(f'<circle cx="{xy[0]:.2f}" cy="{xy[1]:.2f}" r="{radius:g}" '
                       f'fill="{fill}" stroke="{stroke}" stroke-width="{stroke_width:g}"/>')

    # 站名：白色描边保证压在线路上也能看清
    for station in stations:
        name = station.get("name") or ""
        name_pos = station.get("namePos") or {}
        if not name or "x" not in name_pos or "y" not in name_pos:
            continue
        font_size = float(station.get("nameFontSize") or 12)
        out.append(f'<text x="{float(name_pos["x"]):.2f}" y="{float(name_pos["y"]):.2f}" '
                   f'font-size="{font_size:g}" font-family="sans-serif" text-anchor="middle" '
                   f'dominant-baseline="central" fill="#111111" stroke="#ffffff" '
                   f'stroke-width="3" paint-order="stroke">{escape(name)}</text>')

    out.append('</g>')
    out.append('</svg>')
    return "\n".join(out)


def write_png(svg: str, path: str, scale: float) -> None:
    """把 SVG 渲染成 PNG 文件。"""
    import cairosvg

    root = svg.split("<svg", 1)[1].split(">", 1)[0]
    width = float(next(part.split("=")[1].strip('"') for part in root.split()
                       if part.startswith("width=")))
    height = float(next(part.split("=")[1].strip('"') for part in root.split()
                        if part.startswith("height=")))
    cairosvg.svg2png(bytestring=svg.encode("utf-8"), write_to=path,
                     output_width=max(1, int(width * scale)),
                     output_height=max(1, int(height * scale)))


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", action="append", help="输入 JSON，可重复；默认两份内置数据")
    parser.add_argument("--outdir", default=os.path.join(ROOT, "tools", "out", "metro_network"))
    parser.add_argument("--scale", type=float, default=0.1, help="PNG 缩放比例")
    parser.add_argument("--no-png", action="store_true", help="只输出 SVG")
    args = parser.parse_args()

    inputs = args.input or DEFAULT_INPUTS
    os.makedirs(args.outdir, exist_ok=True)
    cards = []
    for path in inputs:
        if not os.path.exists(path):
            print(f"跳过不存在的输入：{path}", file=sys.stderr)
            continue
        doc = load_doc(path)
        svg = render_svg(doc)
        svg_path = os.path.join(args.outdir, doc["title"] + ".svg")
        with io.open(svg_path, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(svg)
        print(f"{doc['title']}: 线路 {len(doc['lines'])} / 站点 {len(doc['stations'])} → {svg_path}")

        png_name = doc["title"] + ".png"
        preview_name = os.path.basename(svg_path)
        if not args.no_png:
            try:
                write_png(svg, os.path.join(args.outdir, png_name), args.scale)
                preview_name = png_name
            except Exception as exc:  # Windows 上没有 libcairo 时退回 SVG
                print(f"  PNG 生成失败（{exc}），预览改用 SVG", file=sys.stderr)
        cards.append(
            f'<section><h2>{html.escape(doc["title"])}</h2>'
            f'<a href="{html.escape(preview_name)}"><img src="{html.escape(preview_name)}" '
            f'style="max-width:100%;height:auto"></a> '
            f'<a href="{html.escape(os.path.basename(svg_path))}">下载 SVG</a></section>'
        )

    index = ("<!doctype html><meta charset='utf-8'><title>线网图</title>"
             "<style>body{font-family:sans-serif;margin:24px;background:#f5f6f8}"
             "section{margin-bottom:32px}h2{color:#0096d6}</style>"
             + "".join(cards))
    with io.open(os.path.join(args.outdir, "index.html"), "w",
                 encoding="utf-8", newline="\n") as handle:
        handle.write(index)
    print("预览页：", os.path.join(args.outdir, "index.html"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
