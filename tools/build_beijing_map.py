#!/usr/bin/env python3
"""按 metro-lang/samples/beijing.m 重建北京地铁地图 JSON，把未来线网合进同一份文件。

做法与广州地铁一致（见 tools/ 里的广州重建记录）：

  1. 编译 `.m` 的 `%IF FUTURE_NETWORK` 段——里面 `LINE_DELETE && LINE_DEFINE` 的线路，
     就是「未来线网会取代现有线路」的那几条；
  2. 被取代的现有方向标 `is_future_removed = true`（现在有、未来没有）；
  3. 未来才有的方向标 `is_future = true`；
  4. 两个时间轴合并在同一份 JSON 里，App 用「未来模式」开关切换。

北京走这条路的是 13 号线拆分：

  * 现在：13 号线 = 东直门 → 西直门（U 形，经龙泽、西二旗），
          18 号线 = 马连洼 → 天通苑东；
  * 未来：13A（方向 id 仍叫 B13_*）= 东直门 → 马连洼，
          13B 改名 18 号线 = 车公庄 → 天通苑东（走西直门、大钟寺、西二旗、龙泽西）。

其余线路（B1 八通线延长、B3 东延曹各庄北、B19 北延生命谷、B22 平谷线）在现有 JSON 里
已经是「主段 + 支段/延伸段」的建模方式，等于 `.m` 里把两段接成一条贯通方向的写法，
未来段本来就是 `is_future`，不需要再动——脚本会逐条校验，发现 `%IF FUTURE_NETWORK`
里还有没落地的线路就报错退出。

输入：
  - metro-lang/samples/beijing.m      线路/方向/站序的权威定义（DISTANCE 用真实里程）
  - 现有 北京地铁.json                站点坐标、票价、换乘表、行车间隔等
输出：
  - app/src/main/assets/map/北京地铁.json
  - tools/out/beijing_rebuild_report.txt  本次改了什么、两条时间轴的里程核对
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

HAVERSINE_R = 6371.0088  # 与 App 里 DISTANCE AUTO 的口径一致（球面距离，km）

# 未来线网里被整条替换、需要重建的方向所在的线路
REBUILD_LINES = ("B13", "B18")

# 新方向 id 从 _7 开始排（_0.._6 留给 .m 里已有编号，广州也是这个约定）
NEW_DIR_START = 7


# --------------------------------------------------------------------------- #
# .m 解析
# --------------------------------------------------------------------------- #
def strip_comment(line: str) -> str:
    """去掉行尾 # 注释，但不动引号里的 #。"""
    out: list[str] = []
    quote: str | None = None
    for ch in line:
        if quote:
            out.append(ch)
            if ch == quote:
                quote = None
        elif ch in "'\"":
            quote = ch
            out.append(ch)
        elif ch == "#":
            break
        else:
            out.append(ch)
    return "".join(out)


def to_pylist(text: str) -> list:
    """把 .m 里的 ['a', 'b', NIL] 转成 Python list（NIL -> None）。"""
    body = text[text.index("[") + 1: text.rindex("]")]
    items: list = []
    for raw in body.split(","):
        tok = raw.strip()
        if not tok:
            continue
        if tok == "NIL":
            items.append(None)
        elif tok[0] in "'\"" and tok[-1] == tok[0]:
            items.append(tok[1:-1])
        else:
            try:
                items.append(float(tok))
            except ValueError:
                items.append(tok)
    return items


def _merge_statements(text: str) -> list[str]:
    """把跨行的 [ ... ] 语句拼回一条。"""
    stmts: list[str] = []
    buf = ""
    depth = 0
    for raw in text.splitlines():
        line = strip_comment(raw).strip()
        if not line:
            continue
        if depth == 0 and not buf:
            buf = line
        else:
            buf = buf + " " + line
        depth += line.count("[") - line.count("]")
        if depth <= 0:
            stmts.append(buf)
            buf = ""
            depth = 0
    if buf:
        stmts.append(buf)
    return stmts


def parse_metro_m(path: Path) -> tuple[dict, dict]:
    """返回 (现在线网, 未来线网) 两套 {lineId: {meta, dirs}}。"""
    now: dict = {}
    future: dict = {}
    mode = "now"
    cur_line: dict | None = None
    cur_dir: dict | None = None

    for stmt in _merge_statements(path.read_text(encoding="utf-8")):
        head = stmt.split()[0]

        if head == "%IF":
            if "FUTURE_NETWORK" in stmt:
                mode = "future"
            continue
        if head == "%ENDIF":
            mode = "now"
            cur_line, cur_dir = None, None
            continue
        if head.startswith("%"):
            continue

        bucket = now if mode == "now" else future

        if head == "LINE_DELETE":
            bucket.setdefault(stmt.split()[1], {"deleted": True, "meta": {}, "dirs": []})
            continue

        if head == "LINE_DEFINE":
            lid = stmt.split()[1]
            cur_line = {"meta": {}, "dirs": []}
            cur_line.update(bucket.get(lid, {}) if bucket.get(lid, {}).get("deleted") else {})
            cur_line.setdefault("meta", {})
            cur_line.setdefault("dirs", [])
            cur_line["deleted"] = False
            bucket[lid] = cur_line
            cur_dir = None
            continue

        if cur_line is None:
            continue

        if head == "DIRECTION_DEFINE":
            parts = stmt.split()
            cur_dir = {
                "id": parts[1],
                "rev_of": parts[3] if len(parts) > 3 and parts[2] == "REV" else None,
                "stations": [],
                "dist": None,
                "future": False,
                "branch": False,
                "loop": False,
                "routings": [],
            }
            cur_line["dirs"].append(cur_dir)
            continue

        if head == "END_DEFINE":
            cur_dir = None
            continue

        # 方向内部语句
        if cur_dir is not None:
            if head == "FUTURE":
                cur_dir["future"] = True
            elif head == "BRANCH":
                cur_dir["branch"] = True
            elif head == "LOOP":
                cur_dir["loop"] = True
            elif head == "STATIONS":
                cur_dir["stations"] = [s for s in to_pylist(stmt) if isinstance(s, str)]
            elif head == "DISTANCE":
                cur_dir["dist"] = "AUTO" if "AUTO" in stmt else to_pylist(stmt)
            elif head == "ROUTING":
                body = stmt[stmt.index("["):]
                name = stmt[stmt.index("'"): stmt.index("]")]
                name = name[: name.rindex("'") + 1]
                cur_dir["routings"].append(
                    {"name": name.strip().strip("'"), "stations": to_pylist(body)}
                )
            continue

        # 线路元数据
        if head in ("NAME", "COLOR", "FORMATION", "MAXSPEED", "POWER", "OPEN_YEAR", "LINK"):
            val = stmt[len(head):].strip()
            if val.startswith("'"):
                val = val.strip("'")
            if head == "LINK":
                cur_line["meta"].setdefault("links", []).append(val)
            else:
                cur_line["meta"][head] = val

    return now, future


# --------------------------------------------------------------------------- #
# 距离
# --------------------------------------------------------------------------- #
def haversine(coord: dict, a: str, b: str) -> float:
    """两点球面直线距离，单位 km。"""
    lon1, lat1 = coord[a]
    lon2, lat2 = coord[b]
    p1, p2 = math.radians(lat1), math.radians(lat2)
    h = (
        math.sin((p2 - p1) / 2) ** 2
        + math.cos(p1) * math.cos(p2) * math.sin(math.radians(lon2 - lon1) / 2) ** 2
    )
    return 2 * HAVERSINE_R * math.asin(math.sqrt(h))


def pair_key(a: str, b: str) -> tuple[str, str]:
    """返回无向的站点对键，保证顺序无关。"""
    return (a, b) if a <= b else (b, a)


def build_pair_map(parsed_now: dict, coord: dict, conflicts: list) -> dict:
    """收集 .m 现在线网里的真实里程（相邻站对 -> km）。"""
    pairs: dict = {}

    def put(a: str, b: str, km: float) -> None:
        """记录一对站点之间的区间里程。"""
        if a == b or km is None:
            return
        key = pair_key(a, b)
        if key in pairs and abs(pairs[key] - km) > 1e-6:
            conflicts.append((a, b, pairs[key], km))
            return
        pairs.setdefault(key, km)

    for line in parsed_now.values():
        for d in line["dirs"]:
            st = d["stations"]
            ds = d["dist"]
            if not st:
                continue
            if isinstance(ds, list) and len(ds) == len(st):
                for i in range(len(st) - 1):
                    if ds[i] is None:
                        continue
                    put(st[i], st[i + 1], ds[i])
            else:
                # DISTANCE AUTO 或长度对不上（.m 里未来段的数组是错位的）：按球面距离补
                for i in range(len(st) - 1):
                    if st[i] in coord and st[i + 1] in coord:
                        put(st[i], st[i + 1], haversine(coord, st[i], st[i + 1]))
    return pairs


def segment_km(stations: list[str], pairs: dict, coord: dict) -> list[float]:
    """计算站点序列中每个相邻区间的里程。"""
    out: list[float] = []
    for i in range(len(stations) - 1):
        a, b = stations[i], stations[i + 1]
        km = pairs.get(pair_key(a, b))
        if km is None:
            if a not in coord or b not in coord:
                raise SystemExit(f"缺少站点坐标，无法计算区间距离：{a} → {b}")
            km = haversine(coord, a, b)
        out.append(round(km, 2))
    return out


# --------------------------------------------------------------------------- #
# JSON 组装
# --------------------------------------------------------------------------- #
def make_direction(dir_id: str, stations: list[str], dists: list[float]) -> dict:
    """根据站序与坐标生成方向对象（含里程与几何）。"""
    node = []
    for i, name in enumerate(stations):
        node.append(
            {
                "name": name,
                "city": "北京",
                "next": dists[i] if i < len(dists) else None,
                "dwell_time": None,
            }
        )
    return {
        "id": dir_id,
        "start": stations[0],
        "end": stations[-1],
        "is_loop": False,
        "is_future": True,
        "direction_type": "",
        "station": node,
        "routings": [],
    }


def with_removed_flag(dr: dict) -> dict:
    """在 is_future 后面插入 is_future_removed = true，其余键序不变。"""
    out: dict = {}
    for k, v in dr.items():
        out[k] = v
        if k == "is_future":
            out["is_future_removed"] = True
    if "is_future_removed" not in out:
        out["is_future_removed"] = True
    return out


def next_free_id(dirs: list) -> int:
    """返回当前方向列表中未使用的最小整数 ID。"""
    used = set()
    for d in dirs:
        tail = d["id"].split("_")[-1]
        if tail.isdigit():
            used.add(int(tail))
    n = NEW_DIR_START
    while n in used:
        n += 1
    return n


def ensure_transfer(transfers: list, station: str, frm: str, to: str,
                    ttype: str, seconds: int) -> bool:
    """确保换乘列表包含指定站点与线路对，避免重复。"""
    for t in transfers:
        if (
            t["station"] == station
            and t["type"] == ttype
            and {t["from"], t["to"]} == {frm, to}
        ):
            return False
    transfers.append(
        {"type": ttype, "station": station, "from": frm, "to": to, "time": seconds}
    )
    return True


# --------------------------------------------------------------------------- #
# main
# --------------------------------------------------------------------------- #
def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--m", default="D:/Desktop/Workspace/Project/metro-lang/samples/beijing.m")
    ap.add_argument("--json", default="app/src/main/assets/map/北京地铁.json")
    ap.add_argument("--report", default="tools/out/beijing_rebuild_report.txt")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    m_path = Path(args.m)
    json_path = Path(args.json)
    now, future = parse_metro_m(m_path)

    data = json.loads(json_path.read_text(encoding="utf-8"))
    coord = {s["name"]: (s["lon"], s["lat"]) for s in data["stations"]}
    lines = data["lines"]

    conflicts: list = []
    pairs = build_pair_map(now, coord, conflicts)

    # 1) 找出 %IF FUTURE_NETWORK 里被整条重定义的线路
    redefined = [lid for lid, v in future.items() if not v.get("deleted") and v["dirs"]]
    report0: list[str] = []

    def covered_in_future(lid: str) -> list[tuple[str, str]]:
        """校验 .m 的未来走向在现有 JSON 的未来时间轴里每一段都有方向承载。"""
        have = set()
        for d in lines[lid]["direction"]:
            if d.get("is_future_removed"):
                continue  # 未来时间轴看不到
            st = [s["name"] for s in d["station"]]
            for i in range(len(st) - 1):
                have.add(pair_key(st[i], st[i + 1]))
        missing: list[tuple[str, str]] = []
        for d in future[lid]["dirs"]:
            if d["rev_of"]:
                continue
            st = d["stations"]
            for i in range(len(st) - 1):
                if pair_key(st[i], st[i + 1]) not in have:
                    missing.append((st[i], st[i + 1]))
        return missing

    for lid in redefined:
        if lid in REBUILD_LINES:
            continue
        missing = covered_in_future(lid)
        if missing:
            raise SystemExit(
                f"{lid} 在 .m 的未来线网里被重定义，现有 JSON 缺 {len(missing)} 段："
                + ", ".join(f"{a}→{b}" for a, b in missing[:6])
            )
        report0.append(f"  {lid}：未来走向已由现有方向承载，无需重建")

    report: list[str] = []
    report.append(f"源文件：{m_path}")
    report.append(f"目标：{json_path}")
    report.append("")
    report.append(f"由 %IF FUTURE_NETWORK 重定义的线路：{', '.join(redefined)}")
    report.extend(report0)
    report.append("")

    # 2) 逐条重建
    for lid in REBUILD_LINES:
        line = lines[lid]
        fut = future[lid]
        old_dirs = list(line["direction"])

        # 未来主方向（.m 里第一条非 REV 的方向；B18 的 id 在 .m 里误写成 B13_x，按顺序取）
        main = next(d for d in fut["dirs"] if not d["rev_of"])
        stations = list(main["stations"])
        dists = segment_km(stations, pairs, coord)

        kept: list = []
        dropped: list = []
        for d in old_dirs:
            # 已经标成 is_future 的短延伸段（13B/18 号线的半截定义）被贯通方向取代；
            # 脚本自己上次生成的贯通方向也要一并清掉，保证重复执行结果一致。
            if d.get("is_future"):
                dropped.append(d["id"])
            else:
                kept.append(with_removed_flag(d))

        base = next_free_id(kept)
        new_ids = [f"{lid}_{base}", f"{lid}_{base + 1}"]

        kept.append(make_direction(new_ids[0], stations, dists))
        kept.append(
            make_direction(new_ids[1], list(reversed(stations)), list(reversed(dists)))
        )
        line["direction"] = kept

        report.append(f"## {lid} {line.get('name', '')}")
        report.append(f"  未来走向：{stations[0]} → {stations[-1]}（{len(stations)} 站）")
        report.append(f"  标 is_future_removed：{', '.join(d['id'] for d in old_dirs if d['id'] not in dropped)}")
        report.append(f"  删除（被贯通方向取代）：{', '.join(dropped) or '无'}")
        report.append(f"  新增 is_future：{' / '.join(new_ids)}")
        report.append(f"  未来里程：{sum(dists):.1f} km")
        report.append("")

        # 3) 换乘表补齐（未来新线走到的站，原来只登记了旧线）
        added = []
        if lid == "B13":
            if ensure_transfer(data["transfers"], "龙泽西", "B13", "B18", "SAME", 120):
                added.append("龙泽西 B13↔B18 同台")
        if lid == "B18":
            for st, a, b, tt, sec in (
                ("西直门", "B2", "B18", "CHANNEL", 300),
                ("西直门", "B4", "B18", "CHANNEL", 300),
                ("东直门", "B2", "B18", "CHANNEL", 300),
                ("东直门", "B18", "SD", "OUT", 600),
                ("大钟寺", "B12", "B18", "OUT", 600),
                ("西二旗", "B18", "CP", "SAME", 120),
            ):
                if ensure_transfer(data["transfers"], st, a, b, tt, sec):
                    added.append(f"{st} {a}↔{b} {tt}")
        report.append(f"  换乘表新增：{'、'.join(added) or '无'}")
        report.append("")

    if conflicts:
        report.append(f"真实里程里同区间取值不一致 {len(conflicts)} 处（取先出现的）：")
        for a, b, x, y in conflicts[:10]:
            report.append(f"  {a} ↔ {b}: {x} / {y}")
        report.append("")

    # 4) 里程核对：口径与 App 的 NetworkMileage 一致——同一线路内同一站对只算一次
    #    （同一站对出现在多个方向时取最大值），线网总里程 = 各线路里程之和。
    def mileage(future_timeline: bool) -> tuple[float, dict]:
        """统计线网里程并按线路汇总。"""
        per_line: dict = {}       # lineId -> {站对: km}
        for lid, line in lines.items():
            seen: dict = {}
            for d in line["direction"]:
                if d.get("is_future") and not future_timeline:
                    continue
                if d.get("is_future_removed") and future_timeline:
                    continue
                st = d["station"]
                for i, s in enumerate(st):
                    if s.get("next") is None:
                        continue
                    nxt = st[i + 1] if i + 1 < len(st) else (
                        st[0] if d.get("is_loop") and len(st) > 1 else None
                    )
                    if nxt is None:
                        continue
                    key = pair_key(s["name"], nxt["name"])
                    seen[key] = max(seen.get(key, 0.0), s["next"])
            per_line[lid] = seen
        line_km = {lid: sum(v.values()) for lid, v in per_line.items()}
        return sum(line_km.values()), line_km

    now_total, now_km = mileage(False)
    fut_total, fut_km = mileage(True)
    report.append("## 里程核对（同一区间只算一次，与 App 的 NetworkMileage 同口径）")
    report.append(f"  现在：{now_total:.1f} km（{len([v for v in now_km.values() if v > 0.01])} 条线路）")
    report.append(f"  未来：{fut_total:.1f} km（{len([v for v in fut_km.values() if v > 0.01])} 条线路）")
    report.append(f"  13 号线：现在 {now_km.get('B13', 0):.1f} → 未来 {fut_km.get('B13', 0):.1f} km")
    report.append(f"  18 号线：现在 {now_km.get('B18', 0):.1f} → 未来 {fut_km.get('B18', 0):.1f} km")

    text = "\n".join(report)
    print(text)

    if args.dry_run:
        print("\n[dry-run] 未写入文件")
        return 0

    json_path.write_text(
        json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    out = Path(args.report)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text + "\n", encoding="utf-8")
    print(f"\n已写入 {json_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
