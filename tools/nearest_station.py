#!/usr/bin/env python3
"""根据地址查询最近的地铁站。

思路：
1. 如果地址文本里含有地图中的站名（如“深圳北站附近”），直接命中，无需联网。
2. 否则把地址转成经纬度，再用地图 JSON 自带的站点经纬度算 Haversine 直线距离。
3. 地理编码默认用 Nominatim（公开、无需 key）；同时保留 amap_web 爬虫 provider。
   实测高德网页 POI 接口会返回验证码页，所以爬虫只作为可选兜底，不作为默认。

本模块只依赖 requests；没有 requests 时会给出明确错误。
"""

from __future__ import annotations

import math
from typing import Any, Optional

try:
    import requests
except ImportError:  # pragma: no cover - 运行环境一般会安装 requests
    requests = None  # type: ignore[assignment]

from metro_route_core import MetroRouter

NOMINATIM_URL = "https://nominatim.openstreetmap.org/search"
AMAP_POI_URL = "https://www.amap.com/service/poiInfo"
USER_AGENT = "MetroAndroid-nearest-station/1.0 (local tool)"

_GEOCODE_CACHE: dict[tuple[str, str, str], dict[str, Any]] = {}


def haversine_km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """两点球面直线距离，单位 km。"""
    radius = 6371.0088
    phi1, phi2 = math.radians(lat1), math.radians(lat2)
    d_phi = math.radians(lat2 - lat1)
    d_lambda = math.radians(lon2 - lon1)
    a = (math.sin(d_phi / 2) ** 2
         + math.cos(phi1) * math.cos(phi2) * math.sin(d_lambda / 2) ** 2)
    return 2 * radius * math.asin(math.sqrt(min(1.0, a)))


def _require_requests() -> None:
    """检查 requests 依赖是否可用，缺失时给出安装提示。"""
    if requests is None:
        raise RuntimeError("缺少 requests 库，请先执行：python -m pip install requests")


def _geocode_nominatim(address: str, city: Optional[str], timeout: float) -> dict[str, Any]:
    """通过 Nominatim 按地址查询经纬度，失败时返回空结果。"""
    _require_requests()
    query = address.strip()
    if city and city not in query:
        query = f"{city} {query}"
    params: dict[str, Any] = {
        "q": query,
        "format": "jsonv2",
        "limit": 1,
        "addressdetails": 1,
    }
    if city:
        params["countrycodes"] = "cn"
    response = requests.get(
        NOMINATIM_URL,
        params=params,
        headers={"User-Agent": USER_AGENT},
        timeout=timeout,
    )
    response.raise_for_status()
    items = response.json()
    if not items:
        raise ValueError(f"地理编码未找到地址：{address}")
    item = items[0]
    return {
        "provider": "nominatim",
        "query": query,
        "latitude": float(item["lat"]),
        "longitude": float(item["lon"]),
        "display_name": item.get("display_name", ""),
    }


def _geocode_amap_web(address: str, city: Optional[str], timeout: float) -> dict[str, Any]:
    """高德网页 POI 爬虫兜底；被风控时会返回明确错误。"""
    _require_requests()
    query = address.strip()
    if city and city not in query:
        query = f"{city} {query}"
    params = {
        "query_type": "TQUERY",
        "pagesize": "10",
        "pagenum": "1",
        "qii": "true",
        "cluster_state": "5",
        "need_utd": "true",
        "utd_sceneid": "1000",
        "div": "PC1000",
        "addr_poi_merge": "true",
        "is_classify": "true",
        "zoom": "13",
        "keywords": query,
    }
    response = requests.get(
        AMAP_POI_URL,
        params=params,
        headers={"User-Agent": "Mozilla/5.0", "Referer": "https://www.amap.com/"},
        timeout=timeout,
    )
    response.raise_for_status()
    text = response.text.strip()
    if text.startswith("<"):
        raise RuntimeError(
            "高德网页 POI 接口返回了 HTML（风控或验证码），无法直接爬取；"
            "建议改用 provider='nominatim' 或配置高德官方 API key。"
        )
    data = response.json()
    poi_list = (data.get("data") or {}).get("poi_list") or []
    if not poi_list:
        raise ValueError(f"高德网页未找到地址：{address}")
    poi = poi_list[0]
    location = poi.get("location")
    if isinstance(location, str) and "," in location:
        lon, lat = location.split(",", 1)
    else:
        lon, lat = poi.get("lon"), poi.get("lat")
    if not isinstance(lon, (int, float, str)) or not isinstance(lat, (int, float, str)):
        raise ValueError("高德网页返回结果里没有可用的经纬度")
    return {
        "provider": "amap_web",
        "query": query,
        "latitude": float(lat),
        "longitude": float(lon),
        "display_name": poi.get("address") or poi.get("name") or "",
    }


def geocode_address(
    address: str,
    provider: str = "auto",
    city: Optional[str] = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    """把地址转成经纬度。provider: auto / nominatim / amap_web。"""
    address = (address or "").strip()
    if not address:
        raise ValueError("address 不能为空")
    cache_key = (address, city or "", provider)
    cached = _GEOCODE_CACHE.get(cache_key)
    if cached is not None:
        return dict(cached)

    errors: list[str] = []
    if provider in ("auto", "nominatim"):
        try:
            result = _geocode_nominatim(address, city, timeout)
        except Exception as exc:
            if provider == "nominatim":
                raise
            errors.append(f"nominatim: {exc}")
        else:
            _GEOCODE_CACHE[cache_key] = result
            return result

    if provider in ("auto", "amap_web"):
        try:
            result = _geocode_amap_web(address, city, timeout)
        except Exception as exc:
            if provider == "amap_web":
                raise
            errors.append(f"amap_web: {exc}")
        else:
            _GEOCODE_CACHE[cache_key] = result
            return result

    raise RuntimeError("地理编码失败；" + "；".join(errors))


_ADMIN_SUFFIXES = {"区", "街道", "镇", "村", "路", "街", "大道", "高速", "巷", "号", "栋", "室", "社区"}
_NEARBY_PREFIXES = {"附", "周", "旁", "边", "地", "出", "入", "口", "东", "西", "南", "北", "中", "站"}


def _looks_like_station_mention(address: str, name: str) -> bool:
    """避免把“南山区”里的“南山”误判成站名。"""
    start = 0
    while True:
        index = address.find(name, start)
        if index < 0:
            return False
        after = address[index + len(name):]
        if after[:1] in _ADMIN_SUFFIXES:
            start = index + 1
            continue
        if not after or after[0] in _NEARBY_PREFIXES or name.endswith("站"):
            return True
        start = index + 1


def _station_lines(router: MetroRouter, station: str) -> list[str]:
    """列出某站所属线路的可读名称。"""
    return sorted({
        router.lines.get(router.line_id(dir_key), {}).get("name", router.line_id(dir_key))
        for dir_key in router.station_lines.get(station, set())
    })


def find_nearest_station(
    address: str,
    router: MetroRouter,
    provider: str = "auto",
    city: Optional[str] = None,
    limit: int = 3,
    timeout: float = 10.0,
) -> dict[str, Any]:
    """输入地址，返回最近的 N 个地铁站。"""
    address = (address or "").strip()
    if not address:
        raise ValueError("address 不能为空")
    if not router.station_coords:
        raise ValueError("当前地图没有站点经纬度，无法计算最近站点")
    limit = max(1, min(int(limit), 20))

    name_hits = sorted(
        (name for name in router.station_coords if name and name in address),
        key=len,
        reverse=True,
    )
    matched = next(
        (name for name in name_hits if _looks_like_station_mention(address, name)),
        None,
    )
    if matched:
        lat, lon = router.station_coords[matched]
        geocode = {
            "provider": "local_name",
            "query": address,
            "latitude": lat,
            "longitude": lon,
            "display_name": f"地址文本包含站名：{matched}",
        }
    else:
        geocode = geocode_address(address, provider=provider, city=city, timeout=timeout)
        lat, lon = geocode["latitude"], geocode["longitude"]

    rows: list[dict[str, Any]] = []
    for station, (s_lat, s_lon) in router.station_coords.items():
        distance = haversine_km(lat, lon, s_lat, s_lon)
        rows.append({
            "station": station,
            "distance_km": round(distance, 4),
            "distance_m": int(round(distance * 1000)),
            "latitude": s_lat,
            "longitude": s_lon,
            "lines": _station_lines(router, station),
        })
    rows.sort(key=lambda item: item["distance_km"])
    top = rows[:limit]

    nearest = top[0]
    return {
        "ok": True,
        "address": address,
        "geocode": geocode,
        "map": router.map_path.name,
        "count": len(top),
        "nearest": top,
        "summary": (
            f"地址“{address}”最近的地铁站是 {nearest['station']}，"
            f"直线距离约 {nearest['distance_m']} 米。"
        ),
    }
