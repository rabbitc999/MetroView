#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""抓取各城官方「车站无障碍设施」并写进 assets/map/<城市>.json 的 stations[].accessibility。

为什么不用一锅端
----------------
以前 App 里每个站的无障碍信息都是同一句「卫生间」——因为根本没有数据，
代码里 `else facBuilder.append("卫生间")` 兜底兜出来的。真实情况复杂得多：

  * 卫生间分「费区内 / 费区外 / 站外」三种，同一个换乘站四条线可能各有一个，
    位置写到「2号线站台 开往车公庄方向车尾」这种粒度；
  * 无障碍卫生间和普通卫生间不一定在同一个地方，有的站干脆没有；
  * 第三卫生间（家庭卫生间）、母婴室是两个独立设施，深圳和上海很多站没有；
  * 还有垂直电梯（地面↔站厅↔站台，分自助/非自助）、坡道、升降平台、爬楼车、
    盲道、宽闸机、招援按钮。

数据源（都是运营方官网，逐站可查）
--------------------------------
  北京  bjsubway.com/api/guanwang/v2/lineStations + getStationDetail
        → 卫生间 / 无障碍卫生间 / 母婴室 / 出入口直梯 / 站内直梯 / 扶梯 /
          升降平台 / 爬楼车 / 招援设备，按线路分行给位置
  上海  m.shmetro.com/interface/metromap/metromap.aspx?func=stationInfo
        → toilet_position（逐线、费区内/外、图标区分有无无障碍）、elevator
  深圳  szmc.net .../wuzhangaichengchezhinan/lineN
        → 逐线表格：无障碍卫生间 / 第三卫生间 / 盲道 / 无障碍电梯位置
  广州  官网只有一篇《无障碍乘车指引》，没有逐站数据 → 不写，界面显示「暂无收录」

跑法
----
    python tools/fetch_accessibility.py            # 增量抓取（有缓存）+ 写入
    python tools/fetch_accessibility.py --refresh  # 忽略缓存重抓
    python tools/fetch_accessibility.py --dry      # 只抓不写
"""
import argparse
import html
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
CACHE = os.path.join(ROOT, "tools", "out", "acc_raw")
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"

REFRESH = False


# ------------------------------------------------------------------ 网络

# 所有官网数据先落缓存，避免调试时反复请求触发风控。
def fetch(url, cache_key, binary=False):
    """从远端数据源抓取数据并写入本地缓存文件。"""
    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, cache_key)
    if os.path.exists(path) and not REFRESH:
        raw = open(path, "rb").read()
    else:
        req = urllib.request.Request(url, headers={
            "User-Agent": UA,
            "Accept": "*/*",
            "Accept-Encoding": "gzip, deflate",
        })
        last = None
        for attempt in range(3):
            try:
                with urllib.request.urlopen(req, timeout=45) as r:
                    raw = r.read()
                    if r.headers.get("Content-Encoding") == "gzip":
                        import gzip
                        raw = gzip.decompress(raw)
                last = None
                break
            except Exception as e:      # 官网偶发超时，重试两次基本都能过
                last = e
                time.sleep(1.5)
        if last is not None:
            raise last
        open(path, "wb").write(raw)
        time.sleep(0.15)
    return raw if binary else decode(raw)


def decode(raw):
    """官网编码不统一：bjsubway 的表格页 gb2312、JSON 接口 utf-8、深圳 utf-8。"""
    if raw[:3] == b"\xef\xbb\xbf":
        return raw.decode("utf-8-sig", "ignore")
    for enc in ("utf-8", "gb18030"):
        try:
            text = raw.decode(enc)
        except UnicodeDecodeError:
            continue
        # 中文页面里出现大量替换符说明编码猜错了
        if text.count("\ufffd") < 5:
            return text
    return raw.decode("utf-8", "ignore")


def cell_text(fragment):
    """去标签、还原实体、压平空白。"""
    text = re.sub(r"<br\s*/?>", "\n", fragment, flags=re.I)
    text = re.sub(r"<[^>]+>", "", text)
    text = html.unescape(text).replace("\u00a0", " ")
    lines = [re.sub(r"[ \t]+", " ", ln).strip() for ln in text.split("\n")]
    return "\n".join(ln for ln in lines if ln and ln not in ("无", "——", "-"))


AREA_PAID, AREA_UNPAID, AREA_OUTSIDE = "paid", "unpaid", "outside"


def norm(name):
    """官网站名和本地数据对不上的三个来源：尾部空格、·/・混用、带不带「站」字。"""
    if not name:
        return ""
    name = name.strip().replace("・", "·").replace("•", "·").replace("　", "")
    name = re.sub(r"\s+", "", name)
    if name.endswith("站") and len(name) > 2:
        name = name[:-1]
    return name


def area_from_text(where, default=None):
    """从位置描述里判断在不在付费区。

    只认明确写出来的字眼——「站台」是付费区、「站厅/出入口/通道」是非付费区，
    其余一律 unknown，宁可不说也别猜错（乘客按错找厕所要出站再进站）。
    """
    if not where:
        return default
    if "站外" in where or "车站外" in where or "口外" in where or "地面" in where:
        return AREA_OUTSIDE
    if "费区内" in where or "付费区" in where:
        return AREA_PAID
    if "费区外" in where or "非付费区" in where:
        return AREA_UNPAID
    if "站台" in where:
        return AREA_PAID
    if "站厅" in where or "出入口" in where or "通道" in where:
        return AREA_UNPAID
    return default


def split_by_line(text):
    """「2号线：站台 xx / 开往yy / 13号线：北厅」→ [(line, where), ...]。

    官网会把一个位置的补充说明单独放一行（「北厅东北角女卫旁」下面是
    「（与无障碍卫生间共用）」），括号开头的续行要并回上一条，
    否则会多出一条位置为空的假记录。
    """
    out, cur = [], None
    for ln in text.splitlines():
        ln = ln.strip()
        if not ln:
            continue
        m = re.match(r"^([0-9A-Za-z]+号线|[^：:]{1,8}线)\s*[：:]\s*(.+)$", ln)
        if m:
            cur = m.group(1)
            out.append((cur, m.group(2).strip()))
        elif cur is not None:
            if ln.startswith(("（", "(")) and out:
                out[-1] = (out[-1][0], out[-1][1] + ln)
            else:
                out.append((cur, ln))
    return out


def dedupe(items, keys):
    """删除过近的重复点，保留端点。"""
    seen, out = set(), []
    for it in items:
        k = tuple(it.get(x) for x in keys)
        if k in seen:
            continue
        seen.add(k)
        out.append(it)
    return out


# ------------------------------------------------------------------ 北京

def fetch_beijing():
    """抓取北京地铁官网的无障碍设施数据。"""
    listing = json.loads(fetch("https://bjsubway.com/api/guanwang/v2/lineStations",
                               "bj_lines.json"))
    rows = listing["data"]
    locs = {}
    for line in rows:
        for st in line.get("stations") or []:
            loc = st.get("accLocation")
            if loc and loc not in locs:
                locs[loc] = st.get("stationName")
    print(f"  北京：{len(locs)} 个站点待抓取")

    by_name = {}
    for i, (loc, name) in enumerate(sorted(locs.items()), 1):
        try:
            detail = json.loads(fetch(
                "https://bjsubway.com/api/guanwang/v2/getStationDetail?accLocation=%s" % loc,
                "bj_%s.json" % loc))
        except Exception as e:
            print(f"    ! {name} 抓取失败：{e}")
            continue
        acc = parse_beijing(detail.get("data") or {})
        if acc:
            by_name[name] = acc
        if i % 50 == 0:
            print(f"    {i}/{len(locs)}")
    return by_name


def parse_beijing(data):
    """解析北京官网返回的站点设施记录。"""
    station = data.get("station") or {}
    facilities = station.get("facilitys") or []
    toilets, nursing, elevators, ramps, help, extras = [], [], [], [], [], []
    tactile = None

    for group in facilities:
        for item in group.get("data") or []:
            name = (item.get("name") or "").strip()
            desc = (item.get("contentDesc") or "").strip()
            if not desc or desc == "无":
                continue
            pairs = split_by_line(desc) or [(None, desc.replace("\n", "；"))]
            if name in ("卫生间", "无障碍卫生间"):
                kind = "normal" if name == "卫生间" else "accessible"
                for line, where in pairs:
                    if where in ("无", ""):
                        continue
                    toilets.append({"kind": kind, "where": where, "line": line,
                                    "area": area_from_text(where)})
            elif name == "母婴室":
                for line, where in pairs:
                    if where in ("无", ""):
                        continue
                    nursing.append({"where": where, "line": line,
                                    "area": area_from_text(where)})
            elif "直梯" in name:
                scope = "entrance" if "出入口" in name else "concourse"
                for line, where in pairs:
                    if where in ("无", ""):
                        continue
                    elevators.append({"scope": scope, "where": where, "line": line})
            elif "升降平台" in name:
                extras.append({"name": "升降平台", "where": desc.replace("\n", "；")})
            elif "爬楼车" in name:
                extras.append({"name": "爬楼车", "where": desc.replace("\n", "；")})
            elif "坡道" in name:
                for line, where in pairs:
                    if where in ("无", ""):
                        continue
                    ramps.append({"where": where, "line": line})
            elif "招援" in name or "呼叫" in name:
                help.append({"where": desc.replace("\n", "；")})
            elif "盲道" in name:
                tactile = "available" if desc not in ("无", "") else "none"

    toilets = dedupe(toilets, ("kind", "line", "where"))
    nursing = dedupe(nursing, ("line", "where"))
    elevators = dedupe(elevators, ("line", "where"))

    acc = {}
    if toilets:
        acc["toilets"] = toilets
    if nursing:
        acc["nursing"] = nursing
    if elevators:
        acc["elevators"] = elevators
    if ramps:
        acc["ramps"] = ramps
    if help:
        acc["helpPoints"] = help
    if extras:
        acc["extras"] = extras
    if tactile:
        acc["tactilePaving"] = tactile
    if acc:
        acc["source"] = "北京地铁官网"
    return acc


# ------------------------------------------------------------------ 上海

SH_ICON_AREA = {
    "t_i": AREA_PAID, "t_o": AREA_UNPAID, "t_io": "mixed", "t_os": AREA_OUTSIDE,
    "w_i": AREA_PAID, "w_o": AREA_UNPAID, "w_io": "mixed", "w_os": None,
}


def fetch_shanghai():
    """抓取上海地铁官网的站点设施数据。"""
    raw = fetch("https://m.shmetro.com/core/shmetro/mdstationinfoback_new.ashx?act=getAllStations",
                "sh_stations.json")
    stations = json.loads(raw)
    print(f"  上海：{len(stations)} 个站点待抓取")
    by_name = {}
    for i, st in enumerate(stations, 1):
        key, name = st.get("key"), st.get("value")
        try:
            detail = json.loads(fetch(
                "https://m.shmetro.com/interface/metromap/metromap.aspx?func=stationInfo&stat_id=%s" % key,
                "sh_%s.json" % key))
        except Exception as e:
            print(f"    ! {name} 抓取失败：{e}")
            continue
        if not detail:
            continue
        acc = parse_shanghai(detail[0])
        if acc:
            by_name[name] = acc
        if i % 50 == 0:
            print(f"    {i}/{len(stations)}")
    return by_name


def _loads(maybe_str):
    """把可能是 JSON 字符串或已解析对象的值统一转成字典。"""
    if not maybe_str:
        return {}
    if isinstance(maybe_str, (dict, list)):
        return maybe_str
    try:
        return json.loads(maybe_str)
    except Exception:
        return {}


def parse_shanghai(rec):
    """解析上海官网返回的站点设施记录。"""
    toilets, nursing, elevators = [], [], []

    toilet_json = _loads(rec.get("toilet_position"))
    for t in toilet_json.get("toilet") or []:
        desc = (t.get("description") or "").strip()
        if not desc:
            continue
        line_no = t.get("lineno")
        where = re.sub(r"^费区内?外?\s*", "", desc).strip()
        where = re.sub(r"^非付费区\s*", "", where).strip()
        closed = None
        if t.get("status") == 1 and t.get("plan_close_date"):
            closed = t.get("plan_close_date")
        base = {"line": ("%s号线" % line_no) if line_no else None,
                "where": where, "area": area_from_text(desc)}

        # icon1 = 普通卫生间所在区域；icon2 = 无障碍卫生间所在区域（w_os 表示没有）
        toilets.append(dict(base, kind="normal"))
        acc_area = SH_ICON_AREA.get(t.get("icon2"))
        if acc_area:
            entry = dict(base, kind="accessible", area=acc_area)
            if closed:
                entry["note"] = "临时停用（%s 起）" % closed
            toilets.append(entry)
        if "母婴室" in desc:
            nursing.append(dict(base, note="与卫生间同址"))

    elevator_json = _loads(rec.get("elevator"))
    for line in elevator_json.get("line") or []:
        for e in line.get("elevator") or []:
            desc = (e.get("description") or "").strip()
            if not desc:
                continue
            m = re.search(r"(地面|站厅|站台)\s*[-—~至]\s*(地面|站厅|站台)", desc)
            scope = {"地面": "street", "站厅": "concourse", "站台": "platform"}
            item = {
                "line": ("%s号线" % line.get("lineno")) if line.get("lineno") else None,
                "where": desc,
                "from": scope.get(m.group(1)) if m else None,
                "to": scope.get(m.group(2)) if m else None,
                "selfService": "自助" in desc and "非自助" not in desc,
            }
            if e.get("status") == 1 and e.get("plan_close_date"):
                item["note"] = "临时停用（%s 起）" % e["plan_close_date"]
            elevators.append(item)

    toilets = dedupe(toilets, ("kind", "line", "where"))
    nursing = dedupe(nursing, ("line", "where"))
    elevators = dedupe(elevators, ("line", "where"))

    acc = {}
    if toilets:
        acc["toilets"] = toilets
    if nursing:
        acc["nursing"] = nursing
    if elevators:
        acc["elevators"] = elevators
    if acc:
        acc["source"] = "上海地铁官网"
    return acc


# ------------------------------------------------------------------ 深圳

# 各线的网址 slug 毫无规律（line6wzass / Line8 / Line6Z / line10wzass），
# 所以从 1 号线页面左侧导航里现抓，别硬编码。
SZ_BASE = "https://www.szmc.net/shentieyunying/yunyingzixun/wuzhangaichengchezhinan/%s/"


def sz_slugs():
    """抓取深圳地铁官网线路页的车站标识。"""
    text = fetch(SZ_BASE % "line1", "sz_line1.html")
    slugs = re.findall(r"wuzhangaichengchezhinan/([A-Za-z0-9]+)/\"[^>]*>([^<]{0,24})", text)
    out, seen = [], set()
    for slug, label in slugs:
        if slug in ("", "wuzhangaisheshi") or slug in seen:
            continue
        seen.add(slug)
        out.append((slug, label or slug))
    return out


def fetch_shenzhen():
    """抓取深圳地铁官网的无障碍设施数据。"""
    by_name = {}
    for slug, label in sz_slugs():
        try:
            text = fetch(SZ_BASE % slug, "sz_%s.html" % slug)
        except Exception as e:
            print(f"    ! {label} 抓取失败：{e}")
            continue
        rows = parse_shenzhen_table(text)
        print(f"  {label}：{len(rows)} 站")
        for name, acc in rows.items():
            if name in by_name:
                merge_sz(by_name[name], acc)
            else:
                by_name[name] = acc
    return by_name


def merge_sz(dst, src):
    """同一条线重复出现时合并（换乘站在每条线的表里各有一行）。"""
    for key in ("toilets", "elevators", "ramps"):
        if src.get(key):
            dst.setdefault(key, [])
            dst[key].extend(src[key])
    if src.get("tactilePaving"):
        dst["tactilePaving"] = src["tactilePaving"]


def parse_shenzhen_table(text):
    """解析深圳官网表格中的无障碍设施记录。"""
    out = {}
    for row in re.findall(r"<tr[^>]*>(.*?)</tr>", text, re.S | re.I):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S | re.I)
        if len(cells) < 6:
            continue
        name = cell_text(cells[1]).strip()
        if not name or not name.endswith("站"):
            continue
        name = name[:-1]
        accessible = cell_text(cells[2])
        third = cell_text(cells[3])
        tactile = cell_text(cells[4])
        lifts = cell_text(cells[5])

        toilets, elevators = [], []
        for kind, raw in (("accessible", accessible), ("third", third)):
            if not raw or raw in ("无", "——"):
                continue
            for line, where in split_by_line(raw):
                toilets.append({"kind": kind, "line": line,
                                "where": where.strip("；、 "), "area": area_from_text(where)})
        if lifts and lifts not in ("无", "——"):
            for seg in re.split(r"[；\n]", lifts):
                seg = seg.strip()
                if not seg:
                    continue
                scope = "concourse" if "站厅到站台" in seg else (
                    "entrance" if "站厅到站外" in seg else "concourse")
                elevators.append({"scope": scope, "where": seg})

        acc = {}
        if toilets:
            acc["toilets"] = toilets
        if elevators:
            acc["elevators"] = elevators
        if tactile and tactile not in ("无", "——"):
            acc["tactilePaving"] = "available"
        if acc:
            acc["source"] = "深圳地铁官网"
            out[name] = acc
    return out


# ------------------------------------------------------------------ 写入

CITIES = [
    ("北京地铁.json", fetch_beijing),
    ("上海地铁.json", fetch_shanghai),
    ("深圳地铁.json", fetch_shenzhen),
]


def write_city(fname, by_name, dry):
    """把无障碍设施信息写回城市地图 JSON。"""
    path = os.path.join(MAP_DIR, fname)
    raw = open(path, encoding="utf-8").read()
    data = json.loads(raw)
    pretty = "\n " in raw[:200]
    fmt = dict(ensure_ascii=False, indent=1) if pretty else dict(ensure_ascii=False, separators=(",", ":"))

    normed = {norm(k): v for k, v in by_name.items()}
    hit, miss = 0, []
    for st in data["stations"]:
        name = st.get("name")
        acc = normed.get(norm(name))
        if acc:
            rec = json.loads(json.dumps(acc))
            for key, keys in (("toilets", ("kind", "line", "where")),
                              ("nursing", ("line", "where")),
                              ("elevators", ("line", "where")),
                              ("ramps", ("line", "where"))):
                if rec.get(key):
                    rec[key] = dedupe(rec[key], keys)
            rec["updated"] = TODAY
            st["accessibility"] = rec
            hit += 1
        else:
            st.pop("accessibility", None)
            miss.append(name)

    print(f"  {fname}: 命中 {hit}/{len(data['stations'])}，未收录 {len(miss)}"
          f"{'（例：' + '、'.join(miss[:6]) + '）' if miss else ''}")
    if not dry:
        open(path, "w", encoding="utf-8").write(json.dumps(data, **fmt))
    return hit, len(data["stations"])


TODAY = time.strftime("%Y-%m-%d")


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    global REFRESH
    ap = argparse.ArgumentParser()
    ap.add_argument("--refresh", action="store_true")
    ap.add_argument("--dry", action="store_true")
    ap.add_argument("--city", default=None, help="只跑某城，如 北京")
    args = ap.parse_args()
    REFRESH = args.refresh

    for fname, fn in CITIES:
        if args.city and args.city not in fname:
            continue
        print(f"== {fname}")
        by_name = fn()
        print(f"  抓取到 {len(by_name)} 站")
        write_city(fname, by_name, args.dry)


if __name__ == "__main__":
    main()
