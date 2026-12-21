#!/usr/bin/env python3
"""为内置地图的站点补齐资料链接（百度百科 + 中文维基，与线路 link 同口径）。

百度词条页对脚本直连返回 403，改走 BaikeLemmaCardApi 核验；维基走
MediaWiki API，并用条目摘要校验城市是否匹配，避免同名站串到别的城市。

用法：
    python tools/add_station_links.py                 # 预览：只统计不写盘
    python tools/add_station_links.py --write         # 写入 stations[].link 数组
    python tools/add_station_links.py --force         # 覆盖已有 link
    python tools/add_station_links.py --check         # 校验现有 link 是否仍能查到词条
"""

from __future__ import annotations

import argparse
import concurrent.futures
import io
import json
import os
import sys
import time
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "map")
CACHE_PATH = os.path.join(ROOT, "tools", "out", "baike_link_cache.json")
MAP_FILES = ["北京地铁.json", "上海地铁.json", "广州地铁.json", "深圳地铁.json"]

API = ("https://baike.baidu.com/api/openapi/BaikeLemmaCardApi"
       "?scope=103&format=json&appid=379020&bk_key=")
ITEM = "https://baike.baidu.com/item/"
WIKI_API = "https://zh.wikipedia.org/w/api.php?action=query&format=json&redirects=1" \
           "&prop=extracts&exintro=1&explaintext=1&titles="
WIKI_ITEM = "https://zh.wikipedia.org/wiki/"
HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                         "AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"}
WIKI_HEADERS = {"User-Agent": "MetroAndroidLinkTool/1.0 "
                              "(local map data maintenance; python-urllib/3)"}
CACHED_ONLY = False


def load_json(path: str):
    """读取 JSON 或 gzip 压缩的地图文件。"""
    with io.open(path, encoding="utf-8") as handle:
        return json.load(handle)


def dump_json(path: str, data) -> None:
    """以 UTF-8、保留中文的缩进格式写出 JSON。"""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    text = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    with io.open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)


def load_cache() -> dict:
    """读取站点链接缓存，不存在时返回空字典。"""
    if not os.path.exists(CACHE_PATH):
        return {}
    try:
        return load_json(CACHE_PATH)
    except Exception:
        return {}


def save_cache(cache: dict) -> None:
    """持久化站点链接缓存。"""
    dump_json(CACHE_PATH, cache)


def query_api(word: str, cache: dict) -> dict | None:
    """查询百科卡片接口；确认无词条才缓存空值，网络失败不缓存。"""
    if word in cache:
        return cache[word]
    if CACHED_ONLY:
        return None
    for attempt in range(4):
        try:
            url = API + urllib.parse.quote(word)
            request = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(request, timeout=15) as response:
                parsed = json.loads(response.read().decode("utf-8"))
            if parsed.get("key") and parsed.get("title") and parsed.get("id"):
                result = {
                    "key": str(parsed["key"]),
                    "title": str(parsed["title"]),
                    "desc": str(parsed.get("desc") or ""),
                    "id": parsed["id"],
                }
                cache[word] = result
                return result
            # 空响应也可能是限流，不缓存，留给后续运行重试。
            if attempt < 3:
                time.sleep(0.5 * (attempt + 1))
        except Exception:
            # 限流/超时造成的失败不能写成「无词条」，否则后续运行永远补不上。
            if attempt < 3:
                time.sleep(0.8 * (attempt + 1))
    return None


def query_wiki(word: str, cache: dict) -> dict | None:
    """查询中文维基条目；缓存键加前缀，和百度百科结果隔离。"""
    key = "wiki:" + word
    if key in cache:
        return cache[key]
    if CACHED_ONLY:
        return None
    for attempt in range(4):
        try:
            request = urllib.request.Request(WIKI_API + urllib.parse.quote(word),
                                             headers=WIKI_HEADERS)
            with urllib.request.urlopen(request, timeout=15) as response:
                parsed = json.loads(response.read().decode("utf-8"))
            page = next(iter(parsed.get("query", {}).get("pages", {}).values()), None)
            result = None
            if page and "missing" not in page and page.get("title"):
                result = {
                    "title": str(page["title"]),
                    "extract": str(page.get("extract") or ""),
                }
                cache[key] = result
                return result
            if attempt < 3:
                time.sleep(0.5 * (attempt + 1))
        except Exception:
            if attempt < 3:
                time.sleep(0.8 * (attempt + 1))
    return None


def is_station_lemma(name: str, city: str, lemma: dict | None) -> bool:
    """判断百科词条名是否确实对应目标站点。"""
    if not lemma:
        return False
    title = lemma["title"]
    desc = lemma["desc"]
    if not title.endswith("站") or name not in title:
        return False
    return ("地铁" in desc) or ("车站" in desc) or ("轨道交通" in desc)


def candidates_for(name: str, city: str) -> list[str]:
    """生成站名对应的百科词条候选标题。"""
    base = name if name.endswith("站") else name + "站"
    words = [f"{city}地铁{base}"] if city else []
    words += [base]
    if city:
        words += [f"{city}{base}"]
    return list(dict.fromkeys(words))


def resolve_station_links(name: str, city: str, cache: dict) -> list[str]:
    """生成百度百科 + 中文维基两组链接，均逐词核验词条存在。"""
    results: list[str] = []
    for word in candidates_for(name, city):
        lemma = query_api(word, cache)
        if is_station_lemma(name, city, lemma):
            results.append(ITEM + urllib.parse.quote(lemma["title"]))
            break

    for word in candidates_for(name, city):
        lemma = query_wiki(word, cache)
        if not lemma:
            continue
        title = lemma["title"]
        extract = lemma["extract"]
        if not title.endswith("站") or "可以指" in extract:
            continue
        if name not in title and name not in extract:
            continue
        if city and city not in extract:
            continue
        if not any(token in extract for token in ("地铁", "軌道", "轨道", "车站", "車站")):
            continue
        results.append(WIKI_ITEM + urllib.parse.quote(title.replace(" ", "_")))
        break
    return results


def check_existing(link: str, cache: dict) -> bool:
    """链接里的词条标题仍能查到即视为有效。"""
    parsed = urllib.parse.urlparse(link)
    host = parsed.netloc.lower()
    if host.endswith("wikipedia.org"):
        title = urllib.parse.unquote(parsed.path[len("/wiki/"):]).replace("_", " ")
        if not title:
            return False
        if CACHED_ONLY:
            return any(isinstance(item, dict) and item.get("title") == title
                       for item in cache.values())
        lemma = query_wiki(title, cache)
        return bool(lemma and lemma["title"] == title)

    if host != "baike.baidu.com" or not parsed.path.startswith("/item/"):
        return False
    title = urllib.parse.unquote(parsed.path[len("/item/"):]).split("/")[0]
    if not title:
        return False
    if CACHED_ONLY:
        # 缓存以「查询词」为键，链接里存的是规范标题，按值反查。
        return any(isinstance(item, dict) and item.get("title") == title
                   for item in cache.values())
    lemma = query_api(title, cache)
    return bool(lemma and lemma["title"] == title)


def collect_stations(doc: dict) -> list[tuple[str, str]]:
    """从地图文档中收集站点名称与所属城市。"""
    city = doc.get("key_city") or ""
    result = []
    for station in doc.get("stations") or []:
        name = station.get("name")
        if name:
            result.append((name, station.get("city") or city))
    return result


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--write", action="store_true", help="写入 stations[].link")
    parser.add_argument("--force", action="store_true", help="覆盖已有 link")
    parser.add_argument("--check", action="store_true", help="校验现有 link")
    parser.add_argument("--cached-only", action="store_true", help="只用本地缓存，不联网")
    parser.add_argument("--workers", type=int, default=8)
    args = parser.parse_args()

    global CACHED_ONLY
    CACHED_ONLY = args.cached_only
    cache = load_cache()
    docs = {name: load_json(os.path.join(MAP_DIR, name)) for name in MAP_FILES}
    dirty = False

    if args.check:
        pairs = []
        for filename, doc in docs.items():
            for station in doc.get("stations") or []:
                links = station.get("link") or []
                for link in links if isinstance(links, list) else [links]:
                    if link:
                        pairs.append((filename, station["name"], link))
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
            states = list(pool.map(lambda p: check_existing(p[2], cache), pairs))
        broken = [(p[0], p[1], p[2]) for p, ok in zip(pairs, states) if not ok]
        save_cache(cache)
        print(f"校验 {len(pairs)} 条站点链接，失效 {len(broken)} 条")
        for item in broken[:30]:
            print("  ", item)
        return 1 if broken else 0

    for filename, doc in docs.items():
        stations = collect_stations(doc)
        # 每次按两个来源重算，已验证的结果来自缓存，脚本本身幂等。
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
            results = list(pool.map(lambda s: resolve_station_links(s[0], s[1], cache), stations))

        by_name = {station["name"]: station for station in doc["stations"]}
        total_links = 0
        missing = []
        for (name, _city), links in zip(stations, results):
            if links:
                by_name[name]["link"] = links
                total_links += len(links)
            else:
                missing.append(name)
        print(f"{filename}: 站点 {len(stations)}，链接 {total_links} 条，未找到词条 {len(missing)}")
        if missing:
            print("  未找到：" + "、".join(missing[:20]))
        dirty = True

    save_cache(cache)
    if args.write and dirty:
        for filename, doc in docs.items():
            dump_json(os.path.join(MAP_DIR, filename), doc)
        print("已写入四张内置地图")
    elif not args.write:
        print("预览模式，未写盘；加 --write 落盘")
    return 0


if __name__ == "__main__":
    sys.exit(main())
