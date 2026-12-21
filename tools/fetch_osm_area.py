# -*- coding: utf-8 -*-
"""按 area 抓取 OSM 原始数据（Overpass API，免费、无 key、WGS-84）。

用来批量拉地铁线网底料，输出与 Overpass 原生 `out geom` 完全同构的 JSON，
可直接喂给 tools/analyze_osm_raw.py 等下游脚本。

核心特性
--------
1. **area 先解析成 id 再用**：先查 `boundary=administrative` 的 name:zh 匹配项，
   拿到 area id（3600000000 + rel id）与 bbox；主查询用并集块
   `( area(360..); area(360..); )->.searchArea;` 引用。
   这样多城预设（深圳 = 深圳市|东莞市）能一次抓全，
   也避免「按名字反复匹配」命中空区域。
2. **大面积自动降级**：省级 area（河北省/江苏省）用一次 area 查询必然 504 超时，
   此时自动切「分块 bbox + 两遍查询」：
       第一遍 `out ids` 收集每块命中的 id → 第二遍按 id 批量 `out geom` 取完整几何。
   直接分块 `out geom` 的话跨块关系几何会被截断，区间里程就废了。
3. **镜像轮换 + 退避重试**：2026-12 实测只有 osmf.fr 稳定带中国数据。

踩过的坑（别改）
----------------
· **UA 里不能有分号**！osmf.fr 的白名单解析会被 ";" 打断，直接回
  403 "This service is only available to white-listed usages"。
  仓库 tools/overpass.py 用的是 1.0 无分号版本，一直没踩到。
· **GET 的 URL 不能太长**：id 列表塞进 query 超过约 8 KB 会被 nginx 挡成
  414 Request-URI Too Large。程序按 6000 字符预算切批，遇到 414 自动二分重试。
  千万别整批跳过——那会静默丢掉几千个节点。
· **POST 会被挡成 406**，必须 GET + data= 参数 + Accept: application/json。
· 分块模式是 bbox 语义，比 area 宽：relation 只要有成员落在框内就会被收进来，
  结果是 area 模式的**超集**（多的是国铁干线和边界外的站台），不会少。

用法
----
    python tools/fetch_osm_area.py 哈尔滨
    python tools/fetch_osm_area.py 深圳            # 多城联合，自动抓东莞
    python tools/fetch_osm_area.py 北京 --mode tiles --step 0.15
    python tools/fetch_osm_area.py --area "哈尔滨市" --name 哈尔滨
    python tools/fetch_osm_area.py --list                     # 列出内置城市预设
    python tools/fetch_osm_area.py 哈尔滨 --dry-run           # 只打印 QL 不发请求
    python tools/fetch_osm_area.py --stats tools/out/osm_raw/哈尔滨.json
"""

from __future__ import annotations

import argparse
import io
import json
import math
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter

OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "osm_raw")

ENDPOINTS = [
    # 2026-12 实测：osmf.fr 是唯一稳定带中国数据的实例。
    "https://overpass.openstreetmap.fr/api/interpreter",
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]
UA = "MetroAndroid-data-tool/2.0 (offline metro map project)"
# ⚠️ UA 里绝对不要出现分号！osmf.fr 的白名单解析会被 ";" 打断，直接回
#    403 "This service is only available to white-listed usages"。
#    仓库里的 tools/overpass.py 用的是 1.0 无分号版本，一直没踩到这个坑。


# ---------------------------------------------------------------- 城市预设
# area 正则按用户口径给；「上海」原文写的是「北京市|江苏省」，与「上海+江苏」的
# 实际 bbox 不符（上海不属于北京市），这里按地理事实修正为「上海市|江苏省」，
# 需要严格照抄原文就用 --area "北京市|江苏省" 覆盖。
CITY_PRESETS = {
    "北京": "北京市|河北省",
    "上海": "上海市|江苏省",
    "广州": "广州市|东莞市|佛山市",
    "深圳": "深圳市|东莞市",
    "哈尔滨": "哈尔滨市",
    "南京": "南京市",
    "合肥": "合肥市",
    "成都": "成都市",
    "重庆": "重庆市",
    "西安": "西安市",
    "郑州": "郑州市",
    "天津": "天津市",
    "徐州": "徐州市",
    "苏州": "苏州市",
    "无锡": "无锡市",
    "常州": "常州市",
    "南通": "南通市",
    "淮安": "淮安市",
    "佛山": "佛山市",
    "东莞": "东莞市",
    "石家庄": "石家庄市",
}

# ---------------------------------------------------------------- 要素选择器
# 与用户给定的 QL 逐条一致；这里是模板，{area_id} 会被替换。
SELECTORS = [
    'relation[route~"subway|tram|light_rail|train|commuter|maglev|monorail"](area.searchArea);',
    'way[railway~"construction|proposed|maglev|monorail"](area.searchArea);',
    'relation[route~"subway|tram|light_rail|train|commuter"][railway~"construction|proposed"](area.searchArea);',
    'node[railway="station"](area.searchArea);',
    'node[public_transport="station"](area.searchArea);',
    'node[railway="platform"](area.searchArea);',
    'way[railway="platform"](area.searchArea);',
    'node[public_transport="platform"](area.searchArea);',
    'way[public_transport="platform"](area.searchArea);',
    'way[railway="depot"](area.searchArea);',
    'relation[railway="depot"](area.searchArea);',
    'way[landuse="railway"]["name"~"车辆段|停车场|综合基地|维修基地"](area.searchArea);',
    'relation[landuse="railway"]["name"~"车辆段|停车场|综合基地|维修基地"](area.searchArea);',
]

# 分块模式用同一套选择器，只是把 (area.searchArea) 换成 bbox
def _bbox_selectors(s, w, n, e):
    """为 bbox 生成 Overpass 分块查询子句，避免单次请求过大。"""
    box = "(%f,%f,%f,%f)" % (s, w, n, e)
    out = []
    for sel in SELECTORS:
        out.append(sel.replace("(area.searchArea)", box))
    return out


def build_area_query(areas, timeout: int) -> str:
    """areas: [{"id": 360..., "name": "..."}, ...] —— 支持多城联合。

    多 area 用并集块合并成一个 searchArea 集合：
        ( area(3601); area(3602); )->.searchArea;
    单一 area 也走同一套语法（Overpass 允许块里只有一个 area）。
    """
    body = "\n".join("  " + s for s in SELECTORS)
    union = "\n".join("  area(%d);" % a["id"] for a in areas)
    return (
        "[out:json][timeout:%d];\n"
        "(\n%s\n)->.searchArea;\n"
        "(\n%s\n);\n"
        "out geom;" % (timeout, union, body)
    )


def build_tile_query(s, w, n, e, timeout: int) -> str:
    """生成按 bbox 分块抓取 OSM 数据的 Overpass 查询。"""
    body = "\n".join("  " + s for s in _bbox_selectors(s, w, n, e))
    return (
        "[out:json][timeout:%d];\n(\n%s\n);\n"
        "out ids;" % (timeout, body)
    )


def build_ids_query(node_ids, way_ids, rel_ids, timeout: int) -> str:
    """按节点/way/relation id 批量取完整几何的 Overpass 查询。"""
    def block(tag, ids):
        """把 id 列表组织成 Overpass 查询块。"""
        if not ids:
            return ""
        return "%s(id:%s);\n" % (tag, ",".join(str(i) for i in ids))
    body = block("node", node_ids) + block("way", way_ids) + block("relation", rel_ids)
    return "[out:json][timeout:%d];\n%s\nout geom;" % (timeout, body)


# Overpass 走 GET，id 列表全塞进 query → URL 过长会被 nginx 挡成
# 414 Request-URI Too Large。按 URL 字节预算切批，实测 6000 字符内稳过。
URL_BUDGET = 6000
ID_LEN_EST = 11          # 10 位 id + 1 个逗号


# ---------------------------------------------------------------- HTTP
class OverpassError(RuntimeError):
    pass


def overpass(query: str, tries: int = 3, timeout: int = 300, label: str = "") -> dict:
    """GET + UA + Accept 发一条 Overpass QL，镜像轮换 + 退避重试。

    坑（务必保留）：必须用 GET 且带 data= 参数，POST 会被 nginx 挡成 406。
    """
    data = urllib.parse.urlencode({"data": query}).encode()
    last = None
    for attempt in range(tries):
        for base in ENDPOINTS:
            url = base + "?" + data.decode()
            req = urllib.request.Request(url, headers={
                "User-Agent": UA,
                "Accept": "application/json",
            })
            t0 = time.time()
            try:
                with urllib.request.urlopen(req, timeout=timeout + 30) as fp:
                    doc = json.loads(fp.read().decode("utf-8"))
                dt = time.time() - t0
                if label:
                    print("    ✓ %-22s %5.1fs  %s" % (base.split("//")[1].split("/")[0], dt, label),
                          file=sys.stderr)
                return doc
            except urllib.error.HTTPError as exc:
                body = exc.read()[:200].decode("utf-8", "replace")
                last = "HTTP %d: %s" % (exc.code, body)
                # 400 = QL 写错了，换镜像也没用，直接放弃
                if exc.code == 400:
                    break
                # 403 = 该实例的白名单拒了这个 UA/用法，换下一个镜像
                # 429/502/503/504 = 配额或超时，重试有意义
            except Exception as exc:  # noqa: BLE001 网络异常一律重试
                last = str(exc)
            time.sleep(1.5 * (attempt + 1))
    raise OverpassError("Overpass 全部失败：%s" % last)


# ---------------------------------------------------------------- area 解析
def resolve_area(area_re: str, timeout: int = 120) -> dict:
    """把 name:zh 正则解析成**全部**匹配的 area（id + bbox）。

    为什么要先解析成 id：
      · `area["name:zh"~"X"]` 命中的是「面积要素」，配错标签就静默返回空，
        先解析能当场发现「一个都没匹配上」；
      · 多城预设（深圳 = 深圳市|东莞市）需要把多个 area 合成一个集合，
        用 id 拼并集块最稳；
      · 拿到 bbox 后，area 查询超时可以降级成分块模式。

    匹配顺序：boundary=administrative 优先，其次放宽到 name。
    返回 {"areas": [...], "bbox": 合并后的外接矩形, "names": [...]}。
    """
    # (条件, 是否必须限定为面状要素)
    candidates = [
        ('rel["boundary"="administrative"]["name:zh"~"%s"];' % area_re, True),
        ('rel["boundary"="administrative"]["name"~"%s"];' % area_re, True),
        ('rel["name:zh"~"%s"]["type"="multipolygon"];' % area_re, False),
        ('rel["name"~"%s"]["type"="multipolygon"];' % area_re, False),
    ]
    for cond, strict in candidates:
        try:
            doc = overpass("[out:json][timeout:%d];\n%s\nout tags;" % (timeout, cond),
                           tries=2, timeout=timeout)
        except OverpassError:
            continue
        picked = []
        for r in doc.get("elements", []):
            if r.get("type") != "relation":
                continue
            tags = r.get("tags") or {}
            if strict and tags.get("boundary") != "administrative":
                continue
            if not strict and tags.get("type") not in ("multipolygon", "boundary"):
                continue
            nm = tags.get("name:zh") or tags.get("name") or ""
            picked.append({"id": 3600000000 + int(r["id"]), "rel_id": r["id"],
                           "name": nm, "admin_level": tags.get("admin_level", "")})
        if not picked:
            continue
        # 名字完全落在正则里的优先（避免把「哈尔滨绕城高速」当行政区）
        wanted = set(area_re.split("|"))
        exact = [p for p in picked if p["name"] in wanted]
        areas = exact or picked
        # 合并 bbox
        boxes = []
        for a in areas:
            try:
                gdoc = overpass("[out:json][timeout:%d];\nrel(%d);\nout geom;" % (timeout, a["rel_id"]),
                                tries=2, timeout=timeout)
                bb = _bbox_of_relation(gdoc)
                if bb:
                    boxes.append(bb)
            except OverpassError:
                pass
        bbox = None
        if boxes:
            bbox = [min(b[0] for b in boxes), min(b[1] for b in boxes),
                    max(b[2] for b in boxes), max(b[3] for b in boxes)]
        return {"areas": areas, "bbox": bbox,
                "names": [a["name"] for a in areas]}
    raise OverpassError("area 解析失败：没有任何 relation 匹配 %r" % area_re)


def _bbox_of_relation(doc: dict):
    """从 relation 成员坐标计算其外包矩形（南, 西, 北, 东）。"""
    xs, ys = [], []
    for e in doc.get("elements", []):
        if e.get("type") == "relation":
            for m in e.get("members") or []:
                for g in (m.get("geometry") or []):
                    if "lat" in g and "lon" in g:
                        ys.append(g["lat"])
                        xs.append(g["lon"])
        elif e.get("type") == "way" and e.get("geometry"):
            for g in e["geometry"]:
                if "lat" in g and "lon" in g:
                    ys.append(g["lat"])
                    xs.append(g["lon"])
    if not xs:
        return None
    return [min(xs), min(ys), max(xs), max(ys)]


def bbox_tiles(bbox, step: float):
    """把 bbox 切成 step 度见方的块。"""
    w, s, e, n = bbox
    out = []
    lat = s
    while lat < n - 1e-9:
        lon = w
        while lon < e - 1e-9:
            out.append((lat, lon, min(lat + step, n), min(lon + step, e)))
            lon += step
        lat += step
    return out


def auto_step(bbox, target_tiles: int = 60, lo: float = 0.03, hi: float = 0.6) -> float:
    """按 bbox 面积算一个「块数 ≈ target_tiles」的步长。

    固定 step 在大市会切出上千块（Overpass 每块 ~8 s，直接跑到天亮）；
    在小范围又会切得太碎。所以按面积自适应。
    """
    w, s, e, n = bbox
    span = max(e - w, 1e-6) * max(n - s, 1e-6)
    step = (span / max(1, target_tiles)) ** 0.5
    return max(lo, min(hi, step))


# ---------------------------------------------------------------- 抓取
def fetch_by_area(area_info: dict, timeout: int, label: str) -> dict:
    """按 Overpass area 抓取城市 OSM 数据。"""
    # 先按 area 取完整关系几何，避免按 bbox 分块时跨块关系被截断。
    q = build_area_query(area_info["areas"], timeout)
    return overpass(q, tries=3, timeout=timeout, label=label)


def fetch_by_tiles(bbox, step: float, timeout: int, batch: int = 0) -> dict:
    """两遍法：分块 out ids 收集 → 按 id 批量 out geom 取完整几何。

    为什么要两遍：直接分块 `out geom` 的话，跨块的关系几何会被截断成半截，
    区间里程就废了。先只收 id，再按 id 统一取一次完整几何，才是干净的。

    ⚠️ bbox 语义比 area 宽：relation 只要有成员落在框内就会被收进来，
       所以结果通常是 area 模式的**超集**（多的是国铁干线），不会少。
    """
    tiles = bbox_tiles(bbox, step)
    print("  分块 %d 块（step=%.2f°）" % (len(tiles), step), file=sys.stderr)
    node_ids, way_ids, rel_ids = set(), set(), set()
    for i, (s, w, n, e) in enumerate(tiles, 1):
        q = build_tile_query(s, w, n, e, min(timeout, 180))
        try:
            doc = overpass(q, tries=3, timeout=min(timeout, 180),
                           label="块 %d/%d" % (i, len(tiles)))
        except OverpassError as exc:
            print("  !! 块 %d 失败：%s（跳过）" % (i, exc), file=sys.stderr)
            continue
        for el in doc.get("elements", []):
            t = el.get("type")
            if t == "node":
                node_ids.add(el["id"])
            elif t == "way":
                way_ids.add(el["id"])
            elif t == "relation":
                rel_ids.add(el["id"])

    print("  命中：node %d / way %d / relation %d" % (len(node_ids), len(way_ids), len(rel_ids)),
          file=sys.stderr)

    elements = []
    for tag, ids in (("node", node_ids), ("way", way_ids), ("relation", rel_ids)):
        elements.extend(_fetch_geom_by_ids(tag, sorted(ids), timeout))
    return {"version": 0.6, "generator": "MetroAndroid fetch_osm_area.py (tiles)",
            "osm3s": {"copyright": "Data © OpenStreetMap contributors, ODbL"},
            "elements": elements}


def _fetch_geom_by_ids(tag: str, ids, timeout: int, depth: int = 0):
    """按 id 取几何。414（URL 过长）就二分重试，绝不整批丢弃。"""
    if not ids:
        return []
    # 先按 URL 预算切批
    max_ids = max(50, URL_BUDGET // ID_LEN_EST)
    chunks = [ids[i:i + max_ids] for i in range(0, len(ids), max_ids)]
    out = []
    for ci, chunk in enumerate(chunks, 1):
        q = build_ids_query(chunk if tag == "node" else [],
                            chunk if tag == "way" else [],
                            chunk if tag == "relation" else [], timeout)
        try:
            doc = overpass(q, tries=3, timeout=timeout,
                           label="取 %s %d/%d" % (tag, ci, len(chunks)))
            out.extend(doc.get("elements", []))
        except OverpassError as exc:
            if "414" in str(exc) and len(chunk) > 1 and depth < 6:
                mid = len(chunk) // 2
                print("  ↳ 414 URL 过长，拆成 %d+%d 重试" % (mid, len(chunk) - mid),
                      file=sys.stderr)
                out.extend(_fetch_geom_by_ids(tag, chunk[:mid], timeout, depth + 1))
                out.extend(_fetch_geom_by_ids(tag, chunk[mid:], timeout, depth + 1))
                continue
            print("  !! %s 批次 %d 失败（%d 个 id 丢失）：%s" % (tag, ci, len(chunk), exc),
                  file=sys.stderr)
    return out


# ---------------------------------------------------------------- 统计
def summarize(doc: dict) -> dict:
    """统计 OSM 文档中各类型要素的数量。"""
    els = doc.get("elements", [])
    types = Counter(e.get("type") for e in els)
    modes = Counter()
    nets = Counter()
    stations = 0
    platforms = 0
    depots = 0
    for e in els:
        if e.get("type") != "relation":
            continue
        t = e.get("tags") or {}
        if t.get("type") == "route":
            modes[t.get("route", "?")] += 1
            if t.get("network"):
                nets[t["network"]] += 1
        if t.get("railway") == "depot" or t.get("landuse") == "railway":
            depots += 1
    for e in els:
        if e.get("type") != "node":
            continue
        t = e.get("tags") or {}
        if t.get("railway") == "station" or t.get("public_transport") == "station":
            stations += 1
        if t.get("railway") == "platform" or t.get("public_transport") == "platform":
            platforms += 1
    return {"elements": len(els), "types": dict(types), "route_modes": dict(modes),
            "networks": dict(nets), "stations": stations, "platforms": platforms,
            "depots": depots}


def print_summary(name: str, path: str, doc: dict) -> None:
    """打印抓取结果的要素统计摘要。"""
    s = summarize(doc)
    print("\n=== %s ===" % name)
    print("  文件        %s (%.1f MB)" % (path, os.path.getsize(path) / 1048576.0))
    print("  元素        %d  (node %s / way %s / relation %s)" % (
        s["elements"], s["types"].get("node", 0), s["types"].get("way", 0),
        s["types"].get("relation", 0)))
    print("  route 模式  %s" % ", ".join("%s=%d" % kv for kv in
                                          sorted(s["route_modes"].items(), key=lambda x: -x[1])))
    print("  站点/站台   %d / %d    车辆段 %d" % (s["stations"], s["platforms"], s["depots"]))
    if s["networks"]:
        top = sorted(s["networks"].items(), key=lambda x: -x[1])[:8]
        print("  线网品牌    %s" % ", ".join("%s(%d)" % kv for kv in top))


# ---------------------------------------------------------------- CLI
def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser(description="按 area 抓取 OSM 地铁线网原始数据")
    ap.add_argument("city", nargs="?", help="城市名（内置预设）或配合 --area 使用")
    ap.add_argument("--area", help="area 名称正则，覆盖预设；多个用 | 分隔")
    ap.add_argument("--name", help="输出文件名（不含 .json），默认用 city")
    ap.add_argument("--out", help="输出目录，默认 tools/out/osm_raw")
    ap.add_argument("--mode", choices=["auto", "area", "tiles"], default="auto",
                    help="auto=先试 area，失败自动分块；tiles=强制分块")
    ap.add_argument("--step", type=float, default=0.0,
                    help="分块边长（度）；0=按 bbox 自适应（约 60 块）")
    ap.add_argument("--timeout", type=int, default=300, help="单次查询超时（秒）")
    ap.add_argument("--out-timeout", type=int, default=900, help="整体墙钟预算（秒）")
    ap.add_argument("--force", action="store_true", help="覆盖已存在的文件")
    ap.add_argument("--dry-run", action="store_true", help="只打印 QL，不发请求")
    ap.add_argument("--list", action="store_true", help="列出内置城市预设")
    ap.add_argument("--stats", help="只对已有文件做统计，不联网")
    args = ap.parse_args()

    if args.list:
        print("内置城市预设（--area 可覆盖）：")
        for k, v in CITY_PRESETS.items():
            print("  %-10s area[\"name:zh\"~\"%s\"]" % (k, v))
        return 0

    if args.stats:
        doc = json.load(open(args.stats, encoding="utf-8"))
        print_summary(os.path.splitext(os.path.basename(args.stats))[0], args.stats, doc)
        return 0

    area_re = args.area or CITY_PRESETS.get(args.city or "")
    if not area_re:
        print("未指定 city，也没有 --area。用 --list 看内置预设。", file=sys.stderr)
        return 2
    label = args.name or args.city or area_re.replace("|", "_")

    out_dir = args.out or OUT_DIR
    os.makedirs(out_dir, exist_ok=True)
    out_path = os.path.join(out_dir, label + ".json")
    if os.path.exists(out_path) and not args.force:
        print("已存在，跳过（加 --force 覆盖）：%s" % out_path)
        return 0

    if args.dry_run:
        print("—— area 解析阶段 ——")
        print("[out:json][timeout:120];\nrel[\"boundary\"=\"administrative\"][\"name:zh\"~\"%s\"];\nout tags;"
              % area_re)
        print("\n—— 主查询（area 联合块）——")
        print(build_area_query([{"id": 3600000000, "name": "<area id>"}], args.timeout))
        print("\n—— 分块查询（--mode tiles 时）——")
        print(build_tile_query(0, 0, 0, 0, args.timeout))
        return 0

    t0 = time.time()
    print("[1/3] 解析 area：%s" % area_re)
    try:
        area_info = resolve_area(area_re, timeout=120)
    except OverpassError as exc:
        print("!! %s" % exc, file=sys.stderr)
        return 1
    bbox = area_info.get("bbox")
    print("  → 命中 %d 个 area：%s" % (
        len(area_info["areas"]),
        "、".join("%s(%d)" % (a["name"], a["id"]) for a in area_info["areas"])))
    print("    合并 bbox=%s" % (
        "[" + ", ".join("%.4f" % v for v in bbox) + "]" if bbox else "未知"))

    doc = None
    if args.mode in ("auto", "area"):
        try:
            print("[2/3] 主查询（area 模式）")
            doc = fetch_by_area(area_info, args.timeout, label)
        except OverpassError as exc:
            print("  !! area 查询失败：%s" % exc, file=sys.stderr)
            if args.mode == "area":
                return 1
            doc = None

    if doc is None:
        if not bbox:
            print("!! 拿不到 bbox，无法降级分块。请缩小 area 或直接 --area 精确到市。",
                  file=sys.stderr)
            return 1
        step = args.step if args.step and args.step > 0 else auto_step(bbox)
        n_tiles = len(bbox_tiles(bbox, step))
        print("[2/3] 降级为分块模式（step=%.3f°，约 %d 块）" % (step, n_tiles))
        doc = fetch_by_tiles(bbox, step, args.timeout)

    doc.setdefault("version", 0.6)
    doc.setdefault("generator", "MetroAndroid fetch_osm_area.py")
    doc.setdefault("osm3s", {"copyright": "Data © OpenStreetMap contributors, ODbL"})
    doc["fetch_meta"] = {
        "area_regex": area_re,
        "areas": [{"id": a["id"], "name": a["name"]} for a in area_info["areas"]],
        "bbox": bbox, "mode": args.mode, "step": args.step,
        "effective_step": (args.step if args.step and args.step > 0
                           else (auto_step(bbox) if bbox else None)),
        "fetched_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "elapsed_seconds": round(time.time() - t0, 1),
    }

    print("[3/3] 写出 %s" % out_path)
    with io.open(out_path, "w", encoding="utf-8", newline="\n") as fp:
        json.dump(doc, fp, ensure_ascii=False, separators=(",", ":"))

    print_summary(label, out_path, doc)
    print("  耗时 %.1fs" % (time.time() - t0))
    if time.time() - t0 > args.out_timeout:
        print("  （超过墙钟预算 %ds）" % args.out_timeout, file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
