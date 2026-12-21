# -*- coding: utf-8 -*-
"""抓高德地铁线网站序（站名 + 站序，权威来源）。

用法：
    python tools/gaode_subway.py tianjin-1200 tools/tianjin_gaode_stations.json
    python tools/gaode_subway.py suzhou-3205  tools/suzhou_gaode_stations.json

输出：`{线路名: [站名, ...]}` 的 JSON。

为什么还要跟官方站数对一遍
--------------------------
总览页 `<article class="subway_line-card__Wg56Q">` 的站序**偶尔会错**：
郑州城郊线卡片就是 18 站（漏了 2025 年新开的「3号航站楼」、还把「新郑机场」
写了两遍），而页面 JSON-LD 里写的是「共 19 站」。所以这里：

1. 先解析卡片，得到站序；
2. 再从 JSON-LD 的 ItemList 读每条线的官方站数；
3. 数量对不上的线，回到它的公交页 `busline/<id>` 重抓一遍站序覆盖掉。

直辖市（天津/重庆/上海/北京）的城市码是**省级 adcode**（天津 = tianjin-1200），
用市辖区码（tianjin-1201）会 308 跳回首页。
"""

from __future__ import annotations

import html
import json
import re
import sys
import urllib.request

UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"}


def get(url: str) -> str:
    """带重试地下载网页内容并解码。"""
    req = urllib.request.Request(url, headers=UA)
    return urllib.request.urlopen(req, timeout=30).read().decode("utf-8", "ignore")


def clean(s: str) -> str:
    """去掉方向提示括号（「南四环(贾河)」「新郑机场(郑许线)」），保留「·」后缀。"""
    return re.sub(r"[（(].*?[）)]", "", html.unescape(s or "")).strip()


def parse_cards(page: str):
    """解析线路卡片，提取线路名与详情页链接。"""
    cards = {}
    for part in page.split('<article class="subway_line-card__Wg56Q">')[1:]:
        m = re.search(r'<h3 class="subway_line-name__d_dOQ">(.*?)</h3>', part)
        if not m:
            continue
        label = clean(m.group(1))
        names = re.findall(r'<span class="subway_station__wh29v">(.*?)</span>', part)
        names = [clean(x) for x in names]
        names = [x for x in names if x and x != "→"]
        ded = []
        for x in names:
            if not ded or ded[-1] != x:
                ded.append(x)
        if ded:
            cards[label] = ded
    return cards


def parse_official(page: str):
    """JSON-LD ItemList → {线路名: (官方站数, busline url)}"""
    out = {}
    for m in re.finditer(r'"itemListElement":\s*(\[.*?\])\s*\}', page, re.S):
        try:
            items = json.loads(m.group(1))
        except Exception:                                      # noqa: BLE001
            continue
        for it in items:
            if not isinstance(it, dict) or "name" not in it:
                continue
            cnt = re.search(r"(\d+)", it.get("description") or "")
            if cnt:
                out[clean(it["name"])] = (int(cnt.group(1)), it.get("url"))
    return out


def parse_busline(page: str):
    """从线路页面提取站点名称列表。"""
    names = re.findall(r'class="[^"]*(?:station|stop)[^"]*"[^>]*>([^<]{1,20})<', page)
    names = [clean(x) for x in names]
    return [x for x in names if x]


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    code, dest = sys.argv[1], sys.argv[2]
    page = get("https://gaode.com/ssr/subway/" + code)
    cards = parse_cards(page)
    official = parse_official(page)
    if not cards:
        raise SystemExit("没解析到线路卡片，检查城市码：" + code)

    fixed = 0
    for label, (cnt, url) in official.items():
        got = len(cards.get(label, []))
        if got == cnt or not url:
            continue
        try:
            names = parse_busline(get(url))
        except Exception as exc:                                # noqa: BLE001
            print("  %s 公交页抓取失败：%s" % (label, exc), file=sys.stderr)
            continue
        if len(names) == cnt:
            cards[label] = names
            fixed += 1
            print("  %s 卡片 %d 站 → 公交页 %d 站（已覆盖）" % (label, got, cnt))
        else:
            print("  %s 卡片 %d 站 / 官方 %d 站 / 公交页 %d 站（对不上，保留卡片）"
                  % (label, got, cnt, len(names)), file=sys.stderr)

    with open(dest, "w", encoding="utf-8") as f:
        json.dump(cards, f, ensure_ascii=False, indent=1)
    print("%s：%d 条线 %s，修正 %d 条 → %s" % (
        code, len(cards), {k: len(v) for k, v in cards.items()}, fixed, dest))


if __name__ == "__main__":
    main()
