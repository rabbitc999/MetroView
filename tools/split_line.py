# -*- coding: utf-8 -*-
"""把一条线的方向在指定车站处切成两段（用于只高亮/展示某一段的场景）。

用法：
    python tools/split_line.py 北京 B1 西单 --dry
    python tools/split_line.py 北京 B1 西单 --apply

切分后：
- 原方向 L1_0 变成 L1_0a（起点→切点）和 L1_0b（切点→终点）；
- next 原样保留（切点前一段的最后一个 next 置 None，切点后一段保持原 next）；
- 线级 geometry 的 spans 不动（站对没变，渲染仍按原线位画）。
"""
import argparse
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")


def split_direction(dir_obj, at):
    """在指定站点处把一个方向拆成两个方向。"""
    sts = dir_obj.get("station") or []
    names = [s["name"] for s in sts]
    if at not in names:
        return []
    idx = names.index(at)
    if idx <= 0 or idx >= len(sts) - 1:
        return []
    first = dict(dir_obj)
    second = dict(dir_obj)
    first["station"] = [dict(s) for s in sts[: idx + 1]]
    second["station"] = [dict(s) for s in sts[idx:]]
    first["station"][-1]["next"] = None
    second["station"][-1]["next"] = None
    first["id"] = dir_obj.get("id", "") + "a"
    second["id"] = dir_obj.get("id", "") + "b"
    first["start"], first["end"] = names[0], at
    second["start"], second["end"] = at, names[-1]
    return [first, second]


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("city")
    ap.add_argument("line")
    ap.add_argument("at")
    ap.add_argument("--apply", action="store_true")
    ap.add_argument("--dry", action="store_true")
    args = ap.parse_args()

    path = os.path.join(MAP_DIR, args.city + "地铁.json")
    data = json.load(open(path, encoding="utf-8"))
    line = data["lines"].get(args.line)
    if not line:
        raise SystemExit("没有这条线: %s" % args.line)

    old = line.get("direction") or []
    new = []
    changed = 0
    for d in old:
        pieces = split_direction(d, args.at)
        if pieces:
            changed += 1
            new.extend(pieces)
            print("  %s → %s / %s" % (d.get("id"), pieces[0]["id"], pieces[1]["id"]))
        else:
            new.append(d)

    print("directions %d → %d（切分 %d 条）" % (len(old), len(new), changed))
    if not args.apply:
        print("dry-run：加 --apply 写回")
        return
    line["direction"] = new
    json.dump(data, open(path, "w", encoding="utf-8", newline="\n"),
              ensure_ascii=False, indent=1)
    print("written", path)


if __name__ == "__main__":
    main()
