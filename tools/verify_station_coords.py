# -*- coding: utf-8 -*-
"""换乘站经纬度核查：用高德 POI 检索（types=150500 地铁站）核对四城 JSON 坐标。

高德返回 GCJ-02，站表是 WGS-84 —— 用迭代法反算后再比，偏差超过阈值的写回 JSON。

用法:
  python tools/verify_station_coords.py            # 只报告
  python tools/verify_station_coords.py --apply    # 把偏差 > APPLY_M 的站写回 JSON
"""
import json
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from geo_amap import geocode_metro  # noqa: E402

CITIES = ["北京地铁", "上海地铁", "广州地铁", "深圳地铁"]
CITY_SHORT = {"北京地铁": "北京", "上海地铁": "上海", "广州地铁": "广州", "深圳地铁": "深圳"}
APPLY_M = 200.0      # 偏差超过这个值（米）且名称匹配才修正
REPORT_M = 120.0     # 超过这个值就报告
NAME_CAP = 5000.0    # 名称匹配后仍超过此距离只报告不写回（疑似同名站）


# 坐标系转换只用于和高德 POI 对比；地图数据本身保持 WGS-84 不变。
def wgs2gcj(lon, lat):
    """把 WGS-84 坐标转换为 GCJ-02 坐标。"""
    # 高德返回 GCJ-02，App 存 WGS-84；先用克拉索夫斯基椭球参数计算偏移。
    a = 6378245.0
    ee = 0.00669342162296594323
    dlon = dlat = lon / lat  # placeholder
    def tlat(x, y):
        """GCJ-02 偏移算法的纬度修正项。"""
        ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * math.sqrt(abs(x))
        ret += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        ret += (20.0 * math.sin(y * math.pi) + 40.0 * math.sin(y / 3.0 * math.pi)) * 2.0 / 3.0
        ret += (160.0 * math.sin(y / 12.0 * math.pi) + 320 * math.sin(y * math.pi / 30.0)) * 2.0 / 3.0
        return ret
    def tlon(x, y):
        """GCJ-02 偏移算法的经度修正项。"""
        ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * math.sqrt(abs(x))
        ret += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        ret += (20.0 * math.sin(x * math.pi) + 40.0 * math.sin(x / 3.0 * math.pi)) * 2.0 / 3.0
        ret += (150.0 * math.sin(x / 12.0 * math.pi) + 300.0 * math.sin(x / 30.0 * math.pi)) * 2.0 / 3.0
        return ret
    dlat = tlat(lon - 105.0, lat - 35.0)
    dlon = tlon(lon - 105.0, lat - 35.0)
    radlat = lat / 180.0 * math.pi
    magic = math.sin(radlat)
    magic = 1 - ee * magic * magic
    sqrtmagic = math.sqrt(magic)
    dlat = (dlat * 180.0) / ((a * (1 - ee)) / (magic * sqrtmagic) * math.pi)
    dlon = (dlon * 180.0) / (a / sqrtmagic * math.cos(radlat) * math.pi)
    return (lon + dlon, lat + dlat)


def gcj2wgs(lon, lat):
    """迭代反算 GCJ-02 -> WGS-84（两次足够，残差 < 1e-6 度）。"""
    wlon, wlat = lon, lat
    for _ in range(3):
        glon, glat = wgs2gcj(wlon, wlat)
        wlon += lon - glon
        wlat += lat - glat
    return (wlon, wlat)


def dist_m(lon1, lat1, lon2, lat2):
    """计算两点球面距离（米）。"""
    rad = math.pi / 180
    dlat = (lat2 - lat1) * rad
    dlon = (lon2 - lon1) * rad
    a = math.sin(dlat / 2) ** 2 + math.cos(lat1 * rad) * math.cos(lat2 * rad) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(a))


def transfer_stations(d):
    """按方向表统计每站所属线路数（有轨电车等 special 线不计），>=2 即换乘站。

    松江有轨电车等 station POI 在高德是同名道路而非站点，核对无意义，跳过。
    """
    owners = {}
    for key, line in d['lines'].items():
        if line.get('special'):
            continue
        for dr in line.get('direction', []):
            for s in dr.get('station', []):
                owners.setdefault(s['name'], set()).add(key)
    out = []
    for s in d['stations']:
        if len(owners.get(s['name'], ())) >= 2:
            out.append(s)
    return out


# 跨市线路的候选城市回退（广州 JSON 含佛山段；北京平谷线/雄安线含河北段）
CITY_CHAIN = {
    "北京": ["北京", "廊坊", "雄安"],
    "上海": ["上海", "苏州"],
    "广州": ["广州", "佛山", "中山"],
    "深圳": ["深圳"],
}


def line_owners(d):
    """站名 -> JSON 线路号集合（如 {'2号线','8号线'}），口径同 transfer_stations。

    「2号线/8号线贯通」解析出两个线路号；special 线（有轨电车）排除。
    """
    import re
    owners = {}
    for key, line in d['lines'].items():
        if line.get('special'):
            continue
        nums = set()
        for m in re.finditer(r'(\d+)号线', line.get('name') or key):
            nums.add(m.group(1) + '号线')
        base = re.sub(r'(\d+号线|贯通|.*号线/)', '', line.get('name') or '').strip()
        if base and ('线' in base):
            nums.add(base)
        for dr in line.get('direction', []):
            for s in dr.get('station', []):
                owners.setdefault(s['name'], set()).update(nums)
    return owners


def poi_line_names(addr):
    """解析高德 POI address 的线路集合：「10号线;13号线」「(在建)20号线一期东段;10号线」。

    返回 (lines, has_line_info)：has_line_info=False 表示 addr 是纯道路/地名锚点。
    """
    import re
    s = (addr or '').replace('（', '(').replace('）', ')')
    segs = [t.strip() for t in re.split(r'[;；、,，]', s) if t.strip()]
    lines, has_num = set(), False
    for seg in segs:
        m = re.search(r'(\d+)号线', seg)
        if m:
            lines.add(m.group(1) + '号线')
            has_num = True
        elif '线' in seg:   # 非编号线路：市域机场线、浦江线…
            lines.add(re.sub(r'\(在建\)|在建', '', seg).strip())
            has_num = has_num or '市域' in seg
        else:
            lines.add(seg)
    return lines, has_num


def cand_line_ok(json_lines, addr):
    """候选 POI 线路归属校验：True 吻合 / False 明确不匹配 / None 无法判定。"""
    lines, has_info = poi_line_names(addr)
    if not has_info:
        return None
    return bool(lines & json_lines)


def kw_variants(name):
    """站名检索变体：去括号主名、分隔符拆段、去「站」尾。

    注意：括号内名不进变体——多为地名注解（如「区少年宫(萝岗)」的「萝岗」），
    会误命中同名地铁站。
    """
    import re
    v = [name]
    s = re.sub(r"[（(].*?[)）]", "", name).strip()
    if s and s != name and len(s) >= 2:
        v.append(s)
    for sep in ("・", "·", "—", "－"):
        if sep in name:
            for part in name.split(sep):
                p = part.strip()
                if len(p) >= 2 and p not in v:
                    v.append(p)
    if name.endswith("站") and len(name) > 3 and name[:-1] not in v:
        v.append(name[:-1])
    return v


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    apply = '--apply' in sys.argv
    all_stations = '--all' in sys.argv
    json_report = '--json' in sys.argv
    report = []
    for c in CITIES:
        p = f'app/src/main/assets/map/{c}.json'
        d = json.load(open(p, encoding='utf-8'))
        city = CITY_SHORT[c]
        owners = line_owners(d)
        tss = transfer_stations(d) if not all_stations else d['stations']
        print(f'== {c}: {len(tss)} 站（{"全部" if all_stations else "换乘站"}）==', flush=True)
        changed = 0
        for s in tss:
            name = s['name']
            json_lines = owners.get(name, set())
            # hint：JSON 现坐标转 GCJ-02，供周边检索兜底
            hint = wgs2gcj(s['lon'], s['lat'])
            # 多城择优：线路吻合 > 名称/距离；线路明确不匹配的候选降级为 fallback
            best = fallback = None
            for cty in CITY_CHAIN[city]:
                for kw in kw_variants(name):
                    r = geocode_metro(cty, kw, hint=hint)
                    if not r:
                        continue
                    wlon, wlat = gcj2wgs(r[0], r[1])
                    dm = dist_m(s['lon'], s['lat'], wlon, wlat)
                    cand = (dm, wlon, wlat, r[2], r[3], cty)
                    lok = cand_line_ok(json_lines, r[3])
                    if dm < 1500:
                        if lok is not False:
                            best = cand
                            break
                        if fallback is None or dm < fallback[0]:
                            fallback = cand
                        continue
                    if lok is not False and (best is None or dm < best[0]):
                        best = cand
                if best and best[0] < 1500:
                    break
            if not best and fallback:
                best = fallback
            if not best:
                report.append((c, name, '名称不匹配/无结果', None, None, None, None))
                continue
            dm, wlon, wlat, poi, addr, cty = best
            lok = cand_line_ok(json_lines, addr)
            if dm > REPORT_M:
                tag = f'{dm:.0f}m'
                if dm >= NAME_CAP:
                    tag += '(疑似同名站,不写回)'
                elif lok is False:
                    tag += '(线路不匹配,不写回)'
                report.append((c, name, tag,
                               (s['lon'], s['lat']), (wlon, wlat), poi, addr))
                # 只写回「高德地铁站 POI」类：POI 即高德瓦片上显示的地铁站位置，
                # 写回后与瓦片天然重合。道路/小区锚点类 POI 不盲写（另行精修）。
                # 线路归属不吻合的候选（同名异线/公交站误命中）不写回。
                # 偏差 <1000m 排除同名站误匹配；>120m 才需要动。
                is_metro_poi = '地铁站' in (poi or '')
                if apply and REPORT_M < dm < 1000 and is_metro_poi and lok is not False:
                    s['lon'] = round(wlon, 6)
                    s['lat'] = round(wlat, 6)
                    changed += 1
        if apply and changed:
            json.dump(d, open(p, 'w', encoding='utf-8', newline='\n'), ensure_ascii=False, indent=2)
            print(f'  已修正 {changed} 站')
    print(f'\n===== 报告（>{REPORT_M:.0f}m）共 {len(report)} 条 =====')
    for c, name, dm, old, new, poi, addr in report:
        if old is None:
            print(f'{c} {name}: 高德无结果')
        else:
            print(f'{c} {name}: 偏差 {dm}  JSON=({old[0]:.4f},{old[1]:.4f})  高德WGS=({new[0]:.4f},{new[1]:.4f})  POI={poi}')
    if json_report:
        out = []
        for c, name, dm, old, new, poi, addr in report:
            out.append({
                'city': c, 'name': name, 'delta': dm,
                'old': old, 'new': new, 'poi': poi, 'addr': addr,
            })
        rp = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'out', 'coord_report.json')
        json.dump(out, open(rp, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
        print(f'JSON 报告 -> {rp}')


if __name__ == '__main__':
    main()
