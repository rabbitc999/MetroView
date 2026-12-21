# -*- coding: utf-8 -*-
"""高德地理编码批量查询（带本地缓存）。

用法（作为模块导入）:
    from geo_amap import geocode
    lon, lat = geocode("北京", "香山")   # 返回 (lon, lat) 或 None

缓存写入 tools/out/geo_cache.json，key 为 f"{city}|{keyword}"。
未命中缓存时依次尝试:
  1. types=150500（地铁站）
  2. 无类型过滤
  3. keyword + "站"
"""
import json
import os
import time
import urllib.parse
import urllib.request

KEY = "e9116d60f87787a53d66b9a79afecf4a"

_HERE = os.path.dirname(os.path.abspath(__file__))
CACHE_PATH = os.path.join(_HERE, "out", "geo_cache.json")
_CACHE = None
_LAST_REQ = 0.0


def _cache():
    """惰性初始化模块级缓存，避免重复读取磁盘。"""
    global _CACHE
    if _CACHE is None:
        if os.path.exists(CACHE_PATH):
            with open(CACHE_PATH, encoding="utf-8") as f:
                _CACHE = json.load(f)
        else:
            _CACHE = {}
    return _CACHE


def _save():
    """把位置查询结果持久化到磁盘缓存。"""
    os.makedirs(os.path.dirname(CACHE_PATH), exist_ok=True)
    with open(CACHE_PATH, "w", encoding="utf-8") as f:
        json.dump(_CACHE, f, ensure_ascii=False, indent=1)


def _request(params):
    """带限流与重试地调用高德 Web 服务接口。"""
    global _LAST_REQ
    # 免费个人 key QPS 限制，简单限流
    wait = 0.35 - (time.time() - _LAST_REQ)
    if wait > 0:
        time.sleep(wait)
    _LAST_REQ = time.time()
    url = "https://restapi.amap.com/v3/place/text?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": "MetroAndroid-data/1.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _pick(pois):
    """从 POI 候选中按优先级挑出最合适的一个。"""
    if not pois:
        return None
    p = pois[0]
    loc = p.get("location", "")
    if "," not in loc:
        return None
    lon_s, lat_s = loc.split(",")
    return (float(lon_s), float(lat_s), p.get("name", ""), p.get("address", ""))


def _pick_tram(pois):
    """从候选中挑出名称带「有轨电车站」的 POI（有轨电车站点专属）。"""
    for p in pois:
        if "有轨电车站" in p.get("name", ""):
            return _pick([p])
    return None


def _query_pois(city, keyword, types=None, offset=5, national=False):
    """向高德 POI 搜索接口发起查询并翻译为统一位置结构。"""
    params = {
        "key": KEY,
        "keywords": keyword,
        "offset": offset,
        "page": 1,
    }
    if not national and city:
        params["city"] = city
        params["citylimit"] = "true"
    if types:
        params["types"] = types
    data = _request(params)
    if data.get("status") != "1":
        raise RuntimeError(f"amap error: {data.get('info')} ({keyword})")
    return data.get("pois") or []


def _query_around(keyword, lon, lat, radius=2500, types=None, offset=25):
    """周边检索：以 (lon, lat)（GCJ-02）为圆心，按距离升序返回候选。"""
    params = {
        "key": KEY,
        "keywords": keyword,
        "location": f"{lon:.6f},{lat:.6f}",
        "radius": radius,
        "sortrule": "distance",
        "offset": offset,
        "page": 1,
    }
    if types:
        params["types"] = types
    data = _request(params)
    if data.get("status") != "1":
        raise RuntimeError(f"amap error: {data.get('info')} ({keyword})")
    return data.get("pois") or []


def _name_base(poi_name):
    """去掉 POI 名的括号附注与「站」后缀，得到基名。"""
    import re as _re
    s = _re.sub(r"[（(].*?[)）]", "", poi_name or "")
    s = s.replace("地铁站", "")
    if s.endswith("站"):
        s = s[:-1]
    return s.strip()


def name_matches(station_name, poi_name, exact=False, allow_bus=False):
    """POI 名称校验：拒绝有轨电车/公交兜底与出入口 POI。

    exact=True 时仅接受基名与站名完全相等（防止 福田->福田口岸、岗厦->岗厦北、
    湾华->粤泰荔湾华府 这类互含误匹配）；exact=False 允许互含。
    allow_bus=True 时放行公交站名（在建站周边公交兜底档专用），仍拒有轨电车。
    """
    import re as _re
    if not poi_name:
        return False
    if "有轨电车" in poi_name:
        return False
    if "公交" in poi_name and not allow_bus:
        return False
    if "出口" in poi_name or _re.search(r"[A-Za-z]?\d*号?口$", poi_name):
        return False
    base = _name_base(poi_name)
    if not base:
        return False
    if exact:
        return base == station_name
    return base == station_name or base in station_name or station_name in base


def geocode(city, keyword, use_cache=True):
    """返回 (lon, lat, poi_name, address) 或 None。"""
    ck = f"{city}|{keyword}"
    cache = _cache()
    if use_cache and ck in cache:
        v = cache[ck]
        return tuple(v) if v is not None else None

    result = None
    # 顺序：有轨电车站 POI 优先（部分道路 POI 被高德误归类为地铁站类型，
    # 必须先试电车 POI，否则会命中同名道路/商圈）。
    for attempt in ("tram_exact", "tram", "metro", "any", "suffixed"):
        try:
            if attempt == "tram_exact":
                result = _pick(_query_pois(city, keyword + "(有轨电车站)"))
            elif attempt == "tram":
                result = _pick_tram(_query_pois(city, keyword, offset=25))
            elif attempt == "metro":
                result = _pick(_query_pois(city, keyword, types="150500"))
            elif attempt == "any":
                result = _pick(_query_pois(city, keyword))
            else:
                result = _pick(_query_pois(city, keyword + "站", types="150500"))
        except RuntimeError as e:
            print(f"  [warn] {ck}: {e}")
            result = None
        if result:
            break
    cache[ck] = list(result) if result else None
    if use_cache:
        _save()
    if not result:
        print(f"  [miss] {ck}")
    return result


def geocode_metro(city, keyword, use_cache=True, hint=None):
    """地铁站专属检索：只采信名称匹配的 POI（拒绝有轨电车/公交兜底）。

    检索链（前者优先，逐级放宽）:
      1. 城市内 地铁类型 站名
      2. 城市内 地铁类型 站名+「站」
      3. 周边检索 hint 半径 2.5km 地铁类型（hint 为 JSON 现坐标 GCJ-02）
      4. 城市内 全类型 名称匹配
      5. 周边检索 全类型 / 公交站 150400（在建站常已有同名公交站先行）
      6. 全国 地铁类型（仅精确同名，防异地同名误匹配）
    返回 (lon, lat, poi_name, address, hit_stage) 或 None。缓存 key 前缀 m3|。
    """
    ck = f"m3|{city}|{keyword}"
    cache = _cache()
    if use_cache and ck in cache:
        v = cache[ck]
        return tuple(v) if v is not None else None

    def _match(pois, allow_bus=False, exact_only=False):
        """在 POI 候选中按名称规则挑选最可信的地铁站。"""
        for exact in ((True,) if exact_only else (True, False)):
            for p in pois:
                if name_matches(keyword, p.get("name", ""), exact, allow_bus=allow_bus):
                    r = _pick([p])
                    if r:
                        return r
        return None

    result = None
    attempts = [
        ("metro", lambda: _match(_query_pois(city, keyword, types="150500", offset=25))),
        ("metro_sfx", lambda: _match(_query_pois(city, keyword + "站", types="150500", offset=25))),
    ]
    if hint:
        hlon, hlat = hint
        # 周边兜底仅精确同名：防止在建站「清湖学校」互含误命中既有站「清湖」
        attempts += [
            ("around_metro", lambda: _match(_query_around(keyword, hlon, hlat, types="150500"), exact_only=True)),
        ]
    attempts.append(("any", lambda: _match(_query_pois(city, keyword, offset=25))))
    if hint:
        hlon, hlat = hint
        attempts += [
            ("around_any", lambda: _match(_query_around(keyword, hlon, hlat), exact_only=True)),
            # 在建地铁站常已有同名公交站先行布设：允许公交名，但仍拒有轨电车
            ("around_bus", lambda: _match(_query_around(keyword, hlon, hlat, types="150400"), allow_bus=True, exact_only=True)),
        ]
    # 全国兜底：仅精确同名地铁站，防止「花桥」命中崇明这类异地同名
    attempts.append(("national", lambda: _match([
        p for p in _query_pois(None, keyword, types="150500", offset=25, national=True)
        if name_matches(keyword, p.get("name", ""), True)
    ]) or None))

    for stage, fn in attempts:
        try:
            result = fn()
        except RuntimeError as e:
            print(f"  [warn] {ck}: {e}")
            continue
        if result:
            result = result + (stage,)
            break
    cache[ck] = list(result) if result else None
    _save()
    if not result:
        print(f"  [metro-miss] {ck}")
    return result


def geocode_all(city, keywords):
    """批量查询，返回 {keyword: (lon, lat) | None}。"""
    out = {}
    for kw in keywords:
        r = geocode(city, kw)
        out[kw] = (r[0], r[1]) if r else None
    return out


if __name__ == "__main__":
    import sys

    city = sys.argv[1]
    for kw in sys.argv[2:]:
        r = geocode(city, kw)
        print(kw, "->", r)
