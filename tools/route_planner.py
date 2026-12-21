# -*- coding: utf-8 -*-
"""route_planner.py —— MetroAndroid 路线规划算法的 Python 复刻。

与 App 内 MetroGraph/TimeCalculator/FareCalculator/TrainTimeCalculator 同一套语义：
  * 图结构：方向节点 "lineId|start|end|station"，同线有向边 + 换乘双向边 + 虚拟换乘步行边
  * 代价：距离/换乘/时间/站数加权，换乘含步行时间与候车时间（发车间隔 + 拥挤度）
  * 运行时间：Davis 阻力 + 恒功率牵引 + 恒减速度制动的功率模型（自适应辛普森积分），
    实测区间时间（run_time_seconds）优先
  * 票价：里程阶梯 + 线性扩展 + 特殊线路（完整票价/统一票价/附加费）+ 虚拟换乘切断独立计费
  * 三路 Dijkstra（排除特殊线路 / 允许特殊线路 / 最短距离计费基准）+ 前缀块过滤

用法：
  python tools/route_planner.py 上海 人民广场 陆家嘴
  python tools/route_planner.py 深圳 兴东 应人石 --strategy transfer --depart "08:00" --weekday mon
  python tools/route_planner.py 广州 建设六马路 淘金 --list-stations grep:体育西
"""
import argparse
import heapq
import json
import math
import os
import random
import re
import sys

# ==================== 常量（与 App 默认值一致） ====================
DEFAULT_AVG_TRANSFER = 120.0   # App 兜底值；JSON operation_params 会覆盖
DEFAULT_DWELL = 45.0
DEFAULT_OUT_STATION = 300.0
DEFAULT_ENTRY = 120.0
DEFAULT_BOARD = 3.0
DEFAULT_HEADWAY = 120          # findHeadway 兜底
DEFAULT_FARE = 2.0

# 防沉迷：默认随机/最长路线不超过 4 小时；--unlimited 关闭限制
UNLIMITED = False
DEFAULT_BRAKE = 0.85

MASS_PER_CAR = {'A': 36.5, 'B': 33.3, 'L': 30.0, 'C': 34.0, 'D': 37.5}
# Davis 阻力系数与 App 端 TrainTimeCalculator 保持一致，改这里会改变全部时间估算。
DAVIS_RAW = {'A': (2.0895, 0.0098, 0.006), 'B': (1.65, 0.0247, 0.00128),
             'L': (1.87, 0.0196, 0.00102), 'C': (1.80, 0.0200, 0.0015),
             'D': (2.3, 0.012, 0.007)}
DAVIS_SCALE = 1.2
GRAVITY = 9.81
CAR_TYPES = set(MASS_PER_CAR)

DAY_ABBR = {0: 'mon', 1: 'tue', 2: 'wed', 3: 'thu', 4: 'fri', 5: 'sat', 6: 'sun'}

# 策略 → SearchWeight(distance, transfer, money, time, station, crowd)
STRATEGIES = {
    'time':     (0.0, 0.0, math.inf, 1.0, 0.0, 0.0),     # 最短时间
    'transfer': (0.1, 1.0, math.inf, 0.0, 0.0, 0.0),     # 最少换乘
    'crowd':    (0.0, 0.1, math.inf, 0.0, 0.0, 1.0),     # 最不拥挤
    'distance': (1.0, 0.0, math.inf, 0.0, 0.0, 0.0),     # 最短距离
    'custom':   (0.02, 0.5, 0.2, 0.01, 0.1, 0.1),        # App 默认自定义权重
}


def clean_line_name(name):
    """对齐 TextMatchUtils.cleanLineDisplayName 的常用清洗：去空白。"""
    return (name or '').strip()


# ==================== 列车运行时间（功率模型） ====================
_delta_cache = {}
_short_cache = {}


def parse_consist(consist):
    """解析列车编组字符串，返回车型与编组数。"""
    if not consist:
        return 'B', 6
    car_count = 6
    for num in re.findall(r'\d+', consist):
        v = int(num)
        if v > car_count:
            car_count = v
    if car_count > 12:
        car_count = 6
    m = re.search(r'[A-Za-z]', consist)
    raw = m.group(0).upper() if m else 'B'
    return (raw if raw in CAR_TYPES else 'B'), car_count


def resistance(car_type, mass_ton):
    """按 Davis 公式计算列车运行阻力。"""
    a, b, c = DAVIS_RAW[car_type]
    w = mass_ton * GRAVITY
    return lambda v: (a * DAVIS_SCALE + b * DAVIS_SCALE * v + c * DAVIS_SCALE * v * v) * w


def find_power_limit_speed(power_w, R):
    """二分查找功率受限时的最高速度。"""
    v = 0.1
    while v <= 100.0:
        if v * R(v) > power_w:
            return v
        v += 0.05
    return 50.0


def _simpson(f, a, b, eps=1e-6, max_depth=200):
    """自适应辛普森积分，用于区间运行时间模型。"""
    if a > b:
        a, b = b, a
    if a == b:
        return 0.0
    mid = (a + b) / 2
    fa, fm, fb = f(a), f(mid), f(b)
    whole = (b - a) * (fa + 4 * fm + fb) / 6.0

    def rec(a, b, fa, fm, fb, whole, eps, depth):
        """自适应辛普森积分的递归细分函数。"""
        mid = (a + b) / 2
        lm, rm = (a + mid) / 2, (mid + b) / 2
        flm, frm = f(lm), f(rm)
        left = (mid - a) * (fa + 4 * flm + fm) / 6.0
        right = (b - mid) * (fm + 4 * frm + fb) / 6.0
        diff = left + right - whole
        if depth >= max_depth or abs(diff) < 15 * eps:
            return left + right + diff / 15.0
        return (rec(a, mid, fa, flm, fm, left, eps / 2, depth + 1)
                + rec(mid, b, fm, frm, fb, right, eps / 2, depth + 1))

    return rec(a, b, fa, fm, fb, whole, eps, 0)


def calc_acceleration(v_target, mass_kg, power_w, R):
    """按功率与阻力计算牵引加速度及达到目标速度所需时间。"""
    if v_target <= 0:
        return 0.0, 0.0
    v_eff = v_target * 0.99

    def t_integrand(v):
        """时间积分的被积函数。"""
        denom = power_w - v * R(v)
        return mass_kg * v / denom if denom > 1e-6 else 0.0

    def s_integrand(v):
        """距离积分的被积函数。"""
        denom = power_w - v * R(v)
        return mass_kg * v * v / denom if denom > 1e-6 else 0.0

    t = _simpson(t_integrand, 0, v_eff)
    s = _simpson(s_integrand, 0, v_eff)
    return t, s


def compute_run_time_exact(distance_m, consist, v_max_kmh, power_kw, brake_decel):
    """用积分模型精确计算区间运行时间（秒）。"""
    car_type, car_count = parse_consist(consist)
    mass_ton = MASS_PER_CAR[car_type] * car_count
    mass_kg = mass_ton * 1000.0
    power_w = power_kw * 1000.0
    v_max = v_max_kmh / 3.6
    R = resistance(car_type, mass_ton)

    v_limit = find_power_limit_speed(power_w, R)
    v_reach = min(v_max, v_limit * 0.99)

    t_acc, s_acc = calc_acceleration(v_reach, mass_kg, power_w, R)
    t_brake = v_reach / brake_decel
    s_brake = v_reach * v_reach / (2 * brake_decel)

    if s_acc + s_brake <= distance_m:
        s_cruise = distance_m - s_acc - s_brake
        return t_acc + s_cruise / v_reach + t_brake

    lo, hi = 0.0, v_reach
    for _ in range(60):
        mid = (lo + hi) / 2
        _, s_mid = calc_acceleration(mid, mass_kg, power_w, R)
        if s_mid + mid * mid / (2 * brake_decel) < distance_m:
            lo = mid
        else:
            hi = mid
    v_peak = (lo + hi) / 2
    t_peak, _ = calc_acceleration(v_peak, mass_kg, power_w, R)
    return t_peak + v_peak / brake_decel


def get_delta_t(consist, power_kw, v_max_kmh, brake_decel):
    """计算长区间的 ΔT 近似系数并缓存结果。"""
    key = (consist, round(power_kw), round(v_max_kmh), round(brake_decel, 2))
    if key in _delta_cache:
        return _delta_cache[key]
    ref = 10000.0
    t_ref = compute_run_time_exact(ref, consist, v_max_kmh, power_kw, brake_decel)
    delta = t_ref - ref / (v_max_kmh / 3.6)
    _delta_cache[key] = delta
    return delta


def compute_segment_time(distance_km, consist, v_max_kmh, power_kw, brake_decel):
    """对齐 TrainTimeCalculator.computeSegmentTime：短区间精确积分，长区间 ΔT 近似。"""
    if distance_km <= 0:
        return 0.0
    if brake_decel is None or brake_decel <= 0:
        brake_decel = DEFAULT_BRAKE
    consist = consist or '6B'
    if power_kw is None or power_kw <= 0:
        power_kw = 2000.0
    if v_max_kmh is None or v_max_kmh <= 0:
        v_max_kmh = 80
    key = (round(round(distance_km * 100000) / 100000, 5), consist,
           round(power_kw), round(v_max_kmh), round(brake_decel, 2))
    if key in _short_cache:
        return _short_cache[key]
    if distance_km <= 1.5:
        result = compute_run_time_exact(distance_km * 1000.0, consist, v_max_kmh, power_kw, brake_decel)
        _short_cache[key] = result
    else:
        result = distance_km * 1000.0 / (v_max_kmh / 3.6) + get_delta_t(consist, power_kw, v_max_kmh, brake_decel)
    return result


# ==================== 数据加载（对齐 forRouting + DataParser） ====================
class CityData(object):
    def __init__(self, path, future_mode=False):
        """加载城市地图并初始化线路、站点、图与计价规则。"""
        self.future = future_mode
        with open(path, encoding='utf-8') as f:
            raw = json.load(f)
        self.raw = raw
        self.key_city = raw.get('key_city') or '未知'

        op = raw.get('operation_params') or {}
        self.avg_transfer = op.get('inner_transfer_time', DEFAULT_AVG_TRANSFER)
        self.dwell = op.get('dwell_time', DEFAULT_DWELL)
        self.out_station_transfer = op.get('out_station_transfer_time', DEFAULT_OUT_STATION)
        self.entry_time = op.get('entry_time', DEFAULT_ENTRY)
        self.board_time = op.get('avg_board_time', DEFAULT_BOARD)

        price = raw.get('price') or {}
        self.pricing_type = price.get('pricingType')
        self.default_fare = price.get('default_fare')
        self.fare_segments = price.get('segments') or []
        self.linear_extension = price.get('linearExtension')
        self.special_rules = raw.get('special_line_rules') or []
        # App 的固定票价/区间价放在 price.specialLines（line/all/fare/segment），
        # CLI 以前只读根级 special_line_rules，导致机场线 25 元、大兴机场线 35 元
        # 都被当成普通地铁阶梯价。这里转成 fare_details 认识的规则。
        # 根级 special_line_rules 与 price.specialLines 合并（后者补前者）
        rules = list(self.special_rules or [])
        for e in price.get('specialLines') or []:
            if not isinstance(e, dict):
                continue
            lid = e.get('line') or e.get('lineId')
            if not lid:
                continue
            if e.get('all'):
                rules.append({'line_id': lid, 'all': e.get('fare')})
            elif e.get('segment'):
                seg = e['segment']
                # 区间固定价（大兴机场线 35/25/15）：不是附加费，是整段票价
                rules.append({'use_lines': [lid], 'fixed': [{
                    'a': seg.get('from'), 'b': seg.get('to'),
                    'fare': e.get('fare')}]})
        self.special_rules = rules

        # 计价系统：线路用 lines[].fare_system 引用，缺省 metro（= 根级阶梯表）。
        # 同系统内是否合并由 systems[].combine 决定，跨系统默认各自收一次起步价。
        self.fare_systems = {s.get('id'): s for s in (price.get('systems') or []) if s.get('id')}
        self.merge_across = bool(price.get('mergeAcrossSystems'))
        metro = self.fare_systems.setdefault(
            'metro', {'id': 'metro', 'name': '地铁', 'mode': 'ladder'})
        metro['inherited'] = True   # 根级阶梯就是它，不另算

        # ---- 站点索引 + 换乘注入（applyTransfers）----
        self.stations = {}
        types = {t.get('id'): t for t in (raw.get('transfer_types') or [])}
        for item in raw.get('stations') or []:
            name = item.get('name')
            if not name:
                continue
            st = dict(item)
            st['lines'] = item.get('lines') or []
            st['_transfers'] = {}
            self.stations[name] = st
        for tr in raw.get('transfers') or []:
            st = self.stations.get(tr.get('station'))
            if st is None:
                continue
            type_id = tr.get('type') or ''
            t = types.get(type_id)
            rule = {}
            time_v = tr.get('time')
            if time_v is None and t is not None:
                time_v = t.get('time')
            if time_v is not None:
                rule['time'] = time_v
            rule['status'] = ((t.get('status') if t else None) or type_id).lower()
            st['_transfers']['%s|%s' % (tr.get('from'), tr.get('to'))] = rule

        # ---- 线路 / 方向 ----
        self.lines = raw.get('lines') or {}
        self.dir_stations = {}          # dirKey -> [station names]
        self.dir_loop = {}              # dirKey -> bool
        self.dir_direction_type = {}    # dirKey -> INNER/OUTER
        self.dir_future = {}            # dirKey -> bool
        self.line_adj = {}              # dirKey -> {a: {b: km}}
        self.measured = {}              # (dirKey, a, b) -> seconds
        self.line_max_speed = {}
        self.line_formation = {}
        self.line_power = {}
        self.line_brake = {}
        self.line_special = {}
        self.line_fare_system = {}
        self.line_city = {}
        self.line_name = {}
        self.has_loop = {}
        self.station_stop_time = {}
        self.stop_time_map = {}         # (station, dirKey) -> seconds

        for line_id, line in self.lines.items():
            city = line.get('city') or self.key_city
            self.line_city[line_id] = city
            base = clean_line_name(line.get('name')) or line_id
            # 非主场城市的线路加城市前缀便于区分；但数据里的 name 若已自带城市名
            # （如「东莞1号线」）就不再重复拼，否则会出现「东莞东莞1号线」。
            if city == self.key_city or base.startswith(city):
                self.line_name[line_id] = base
            else:
                self.line_name[line_id] = city + base
            self.line_max_speed[line_id] = line.get('maxspeed') or 80
            formation = line.get('formation')
            if isinstance(formation, list):
                formation = ' / '.join(x for x in formation if x)
            if formation:
                self.line_formation[line_id] = formation
            if line.get('power_kw') and line.get('power_kw') > 0:
                self.line_power[line_id] = line.get('power_kw')
            if line.get('brake') and line.get('brake') > 0:
                self.line_brake[line_id] = line.get('brake')
            self.line_special[line_id] = bool(line.get('special'))
            self.line_fare_system[line_id] = line.get('fare_system') or 'metro'
            self.has_loop[line_id] = False

            for d in line.get('direction') or []:
                if d.get('is_fast'):
                    continue
                if d.get('is_future') and not self.future:
                    continue
                if d.get('is_future_removed') and self.future:
                    continue
                start, end = d.get('start'), d.get('end')
                if not start or not end:
                    continue
                dir_key = '%s|%s|%s' % (line_id, start, end)
                self.dir_future[dir_key] = bool(d.get('is_future'))
                self.dir_loop[dir_key] = bool(d.get('is_loop'))
                if d.get('is_loop'):
                    self.has_loop[line_id] = True
                    if d.get('direction_type'):
                        self.dir_direction_type[dir_key] = d['direction_type']

                names, adj = [], {}
                self.line_adj[dir_key] = adj
                stations = d.get('station') or []
                for i, ds in enumerate(stations):
                    nm = ds.get('name')
                    if nm is None:
                        continue
                    names.append(nm)
                    dwell = ds.get('dwell_time')
                    if dwell is not None and dwell > 0:
                        self.stop_time_map[(nm, dir_key)] = dwell
                    run_s = ds.get('run_time_seconds')
                    if i < len(stations) - 1:
                        nxt = stations[i + 1].get('name')
                        if nxt is not None:
                            if run_s is not None and run_s > 0:
                                self.measured[(dir_key, nm, nxt)] = run_s
                            nx = ds.get('next')
                            if nx is not None:
                                adj.setdefault(nm, {})[nxt] = nx
                                adj.setdefault(nxt, {})[nm] = nx
                    else:
                        if run_s is not None and run_s > 0:
                            self.measured[(dir_key, nm, names[0])] = run_s
                        if d.get('is_loop') and len(stations) > 1 and ds.get('next') is not None:
                            adj.setdefault(nm, {})[names[0]] = ds['next']
                            adj.setdefault(names[0], {})[nm] = ds['next']

                self.dir_stations[dir_key] = names
                # 同线有向邻接边（按站序）
                for i in range(len(names) - 1):
                    pass  # 图边在 MetroGraph.addEdge 里按站序建，见 build_graph

        self._fill_missing_reverse()
        self._build_virtual()
        self._build_graph()

    # ---- fillMissingReverseDistances：反向补漏 ----
    def _fill_missing_reverse(self):
        """用正向区间数据补齐缺失的反向距离，保证往返对称。"""
        for dir_key, stations in self.dir_stations.items():
            parts = dir_key.split('|')
            if len(parts) < 3:
                continue
            rev_key = '%s|%s|%s' % (parts[0], parts[2], parts[1])
            adj = self.line_adj.get(dir_key)
            rev_adj = self.line_adj.get(rev_key)
            if adj is None or rev_adj is None or rev_key == dir_key:
                continue
            for i in range(len(stations) - 1):
                a, b = stations[i], stations[i + 1]
                if b in adj.get(a, {}):
                    continue
                d = rev_adj.get(b, {}).get(a)
                if d is not None and d > 0:
                    adj.setdefault(a, {})[b] = d
                    adj.setdefault(b, {})[a] = d

    # ---- 虚拟换乘 ----
    def _build_virtual(self):
        """把虚拟换乘（出站步行）配置整理成可查询的索引。"""
        self.virtual_walk = {}
        for vt in self.raw.get('virtual_transfers') or []:
            a, b = vt.get('station_a'), vt.get('station_b')
            if not a or not b or a == b:
                continue
            # 未来撤销的虚拟换乘（深理工↔梅塘步行）在未来模式不存在
            if vt.get('future_removed') and getattr(self, 'future', False):
                continue
            secs = max(0, vt.get('time_minutes') or 0) * 60
            self.virtual_walk[tuple(sorted((a, b)))] = secs

    def virtual_walk_seconds(self, a, b):
        """查询两站之间虚拟换乘的步行时间。"""
        if not a or not b or a == b:
            return -1
        return self.virtual_walk.get(tuple(sorted((a, b))), -1)

    # ---- 站点状态 / 换乘状态 ----
    def station_line_status(self, station, line_id):
        """查询站点在某线路上的运营状态。"""
        st = self.stations.get(station)
        if st is None:
            return 'operating'
        for sl in st.get('lines') or []:
            if sl.get('id') == line_id:
                return sl.get('status') or 'operating'
        return 'operating'

    def is_closed(self, status):
        """判断站点或换乘状态是否不可通行。"""
        if status is None or status in ('operating', 'out_station'):
            return False
        if self.future and status == 'pending':
            return False
        return True

    def transfer_status(self, station, dir1, dir2):
        """查询两方向之间的换乘状态。"""
        st = self.stations.get(station)
        if st is None:
            return 'operating'
        l1, l2 = dir1.split('|')[0], dir2.split('|')[0]
        if not l1 or not l2:
            return 'operating'
        key = '%s|%s' % (l1, l2) if l1 <= l2 else '%s|%s' % (l2, l1)
        rule = (st.get('_transfers') or {}).get(key)
        return rule.get('status', 'operating') if rule else 'operating'

    def transfer_time(self, station, dir1, dir2):
        """查询站点内换乘所需时间，优先使用特殊配置。"""
        st = self.stations.get(station)
        if st is None:
            return self.avg_transfer
        l1, l2 = dir1.split('|')[0], dir2.split('|')[0]
        rule = (st.get('_transfers') or {}).get('%s|%s' % (l1, l2))
        if rule is None:
            rule = (st.get('_transfers') or {}).get('%s|%s' % (l2, l1))
        if rule is not None and rule.get('time') and rule['time'] > 0:
            return rule['time']
        status = self.transfer_status(station, dir1, dir2)
        return self.out_station_transfer if status == 'out_station' else self.avg_transfer

    def special_transfer_time(self, station, dir1, dir2):
        """对齐 DataParser.specialTransferTimeMap：注入的 time 字段（秒）。"""
        st = self.stations.get(station)
        if st is None:
            return -1
        l1, l2 = dir1.split('|')[0], dir2.split('|')[0]
        for key in ('%s|%s' % (l1, l2), '%s|%s' % (l2, l1)):
            rule = (st.get('_transfers') or {}).get(key)
            if rule is not None and rule.get('time') and rule['time'] > 0:
                return rule['time']
        return -1

    # ---- 图构建（对齐 MetroGraph.buildGraphs）----
    def _build_graph(self):
        """根据方向站点表构建分层图：方向内为有向边，同站换乘为无向边。"""
        self.graph = {}          # node -> [(neighbor,)]
        self.station_dirs = {}   # station -> set(dirKey)

        def add_directed(n1, n2):
            """添加单向边，保证环线内外环不会走反。"""
            self.graph.setdefault(n1, []).append(n2)

        def add_undirected(n1, n2):
            """添加双向边，用于换乘站的同站连通。"""
            if n1 == n2:
                return
            self.graph.setdefault(n1, []).append(n2)
            self.graph.setdefault(n2, []).append(n1)

        for dir_key, names in self.dir_stations.items():
            for i in range(len(names) - 1):
                add_directed(dir_key + '|' + names[i], dir_key + '|' + names[i + 1])
                self.station_dirs.setdefault(names[i], set()).add(dir_key)
                self.station_dirs.setdefault(names[i + 1], set()).add(dir_key)
            if self.dir_loop.get(dir_key) and len(names) > 1:
                add_directed(dir_key + '|' + names[-1], dir_key + '|' + names[0])

        # 换乘边（同站不同方向；换乘状态关闭不建）
        for station, dirs in self.station_dirs.items():
            dl = sorted(dirs)
            for i in range(len(dl)):
                for j in range(i + 1, len(dl)):
                    if self.is_closed(self.transfer_status(station, dl[i], dl[j])):
                        continue
                    add_undirected(dl[i] + '|' + station, dl[j] + '|' + station)

        # 虚拟换乘边（异名站间步行；一头不存在则不建）
        for (a, b), secs in self.virtual_walk.items():
            da = self.station_dirs.get(a)
            db = self.station_dirs.get(b)
            if not da or not db:
                continue
            for x in da:
                for y in db:
                    add_undirected(x + '|' + a, y + '|' + b)

    def is_special_dir(self, dir_key):
        """判断方向是否属于特殊线路。"""
        return self.line_special.get(dir_key.split('|')[0], False)

    def filter_special(self, dirs):
        """过滤掉特殊线路方向，用于普通线路路径搜索。"""
        return set(d for d in dirs if not self.is_special_dir(d))

    def is_future_station(self, station):
        """判断站点是否仅在未来线网中。"""
        if self.future:
            return False
        dirs = self.station_dirs.get(station)
        if not dirs:
            return False
        if all(self.dir_future.get(d, False) for d in dirs):
            return True
        st = self.stations.get(station)
        if st is None or not (st.get('lines') or []):
            return False
        line_ids = set(d.split('|')[0] for d in dirs)
        for line_id in line_ids:
            status = self.station_line_status(station, line_id)
            if status != 'pending':
                return False
        return True

    def distance_in_direction(self, dir_key, a, b):
        """查询指定方向内两站的距离，缺失时返回 None。"""
        adj = self.line_adj.get(dir_key)
        if adj is None:
            return -1
        d = adj.get(a, {}).get(b)
        if d is None:
            d = adj.get(b, {}).get(a)
        return d if d is not None else -1

    def run_time(self, distance_km, line_id, dir_key, a, b):
        """查询区间运行时间：优先实测值，否则按模型估算。"""
        m = self.measured.get((dir_key, a, b))
        if m is not None:
            return m
        speed = self.line_max_speed.get(line_id, 80)
        return compute_segment_time(distance_km, self.line_formation.get(line_id),
                                    speed, self.line_power.get(line_id),
                                    self.line_brake.get(line_id))

    # ---- 拥挤度 / 发车间隔 ----
    def _in_period(self, periods, weekday, minutes):
        """判断给定星期与时刻是否落在规则的生效时段内。"""
        for p in periods:
            days = p.get('days')
            if days and not any(str(x).strip().lower()[:3] == weekday for x in days):
                continue
            sh, sm = (int(x) for x in (p.get('from') or '00:00').split(':'))
            eh, em = (int(x) for x in (p.get('to') or '00:00').split(':'))
            if minutes >= sh * 60 + sm and minutes < eh * 60 + em:
                return p
        return None

    def crowd_factor(self, dir_key, weekday, minutes):
        """按方向与时刻查询拥挤度系数。"""
        for rule in self.raw.get('crowd_rules') or []:
            if rule.get('id') != dir_key:
                continue
            p = self._in_period(rule.get('periods') or [], weekday, minutes)
            if p is not None:
                f = p.get('factor')
                if f is not None and f > 0:
                    return f
        return 1.0

    def headway(self, line_id, weekday, minutes):
        """按线路与时刻查询发车间隔（秒）。"""
        for rule in self.raw.get('headway_rules') or []:
            if rule.get('id') != line_id:
                continue
            p = self._in_period(rule.get('periods') or [], weekday, minutes)
            if p is not None and p.get('seconds'):
                return p['seconds']
        return DEFAULT_HEADWAY

    def wait_time(self, dir_key, weekday, minutes):
        """按发车间隔估算平均候车时间。"""
        line_id = dir_key.split('|')[0]
        headway = self.headway(line_id, weekday, minutes)
        crowd = self.crowd_factor(dir_key, weekday, minutes)
        # E[W] = T/2 + t_board + (crowd - 1) * T
        return headway / 2.0 + self.board_time + (crowd - 1) * headway


# ==================== Dijkstra（对齐 MetroGraph.findTransferPathInternal） ====================
def dijkstra(city, start, end, weight, weekday, minutes, exclude_special):
    """返回 (transfers, cost, path) 或 None（不可达）。"""
    if start == end:
        dirs = city.station_dirs.get(start) or set()
        if exclude_special:
            dirs = city.filter_special(dirs)
        if dirs:
            return 0, 0.0, [sorted(dirs)[0] + '|' + start]
        return None

    start_dirs = city.station_dirs.get(start)
    end_dirs = city.station_dirs.get(end)
    if not start_dirs or not end_dirs:
        return None
    if exclude_special:
        start_dirs = city.filter_special(start_dirs)
        end_dirs = city.filter_special(end_dirs)
        if not start_dirs or not end_dirs:
            return None

    dist = {}
    prev = {}
    heap = []
    for d in sorted(start_dirs):
        line_id = d.split('|')[0]
        if city.is_closed(city.station_line_status(start, line_id)):
            continue
        if city.is_future_station(start):
            continue
        node = d + '|' + start
        dist[node] = 0.0
        heapq.heappush(heap, (0.0, node))

    found = None
    cost_value = 0.0
    while heap:
        cur_cost, cur = heapq.heappop(heap)
        if dist.get(cur, math.inf) < cur_cost - 1e-9:
            continue
        dir_key, station = cur.rsplit('|', 1)

        if station == end:
            if exclude_special and city.is_special_dir(dir_key):
                continue
            if city.is_closed(city.station_line_status(end, dir_key.split('|')[0])):
                continue
            found = cur
            cost_value = cur_cost
            break

        for nxt in city.graph.get(cur, ()):
            c = edge_cost(city, cur, nxt, weight, exclude_special, weekday, minutes)
            if c < 0:
                continue
            nc = cur_cost + c
            if nc < dist.get(nxt, math.inf) - 1e-9:
                cost_value = nc
                dist[nxt] = nc
                prev[nxt] = cur
                heapq.heappush(heap, (nc, nxt))

    if found is None:
        return None
    path = []
    node = found
    while node in prev:
        path.append(node)
        node = prev[node]
    path.append(node)
    path.reverse()
    return count_transfers(city, path), cost_value, path


def edge_cost(city, cur, nxt, weight, exclude_special, weekday, minutes):
    """计算一条边的通行代价，综合距离、时间与换乘。"""
    cur_dir, cur_st = cur.rsplit('|', 1)
    nxt_dir, nxt_st = nxt.rsplit('|', 1)

    # 虚拟换乘（异名站间步行）
    if cur_st != nxt_st:
        walk = city.virtual_walk_seconds(cur_st, nxt_st)
        if walk >= 0:
            return weight[1] + weight[3] * walk

    if cur_dir != nxt_dir:
        if city.is_closed(city.transfer_status(cur_st, cur_dir, nxt_dir)):
            return -1
        t = city.transfer_time(cur_st, cur_dir, nxt_dir)
        wait = city.wait_time(nxt_dir, weekday, minutes)
        return weight[1] + weight[3] * (t + wait)

    # 同方向：必须有距离
    if exclude_special and city.is_special_dir(cur_dir):
        return -1
    d = city.distance_in_direction(cur_dir, cur_st, nxt_st)
    if d is None or d < 0:
        return -1
    line_id = cur_dir.split('|')[0]
    seg_time = city.run_time(d, line_id, cur_dir, cur_st, nxt_st)
    cost = weight[0] * d + weight[3] * seg_time + weight[4] * 1
    if weight[5] > 0:
        crowd = city.crowd_factor(cur_dir, weekday, minutes)
        if crowd > 1.0:
            cost += weight[5] * (crowd - 1.0)
    return cost


def count_transfers(city, path):
    """按 lineId 变化统计；最后一跳若是虚拟换乘不算。"""
    transfers = 0
    for i in range(len(path) - 1):
        l1 = path[i].rsplit('|', 1)[0].split('|')[0]
        l2 = path[i + 1].rsplit('|', 1)[0].split('|')[0]
        if l1 != l2:
            if i == len(path) - 2:
                a = path[i].rsplit('|', 1)[1]
                b = path[i + 1].rsplit('|', 1)[1]
                if a != b and city.virtual_walk_seconds(a, b) >= 0:
                    continue
            transfers += 1
    return transfers


# ==================== 前缀块过滤（对齐 PrefixFilter） ====================
def prefix_filter(path):
    """按首个 '|' 前缀（lineId）分块；孤立块删除，首尾块保留。"""
    if not path:
        return [], 0

    def prefix(node):
        """返回节点的方向键前缀（线路 ID）。"""
        return node.split('|', 1)[0]

    result, removed = [], 0
    i = 0
    while i < len(path):
        p = prefix(path[i])
        j = i
        while j < len(path) and prefix(path[j]) == p:
            j += 1
        head_tail = (i == 0) or (j == len(path))
        if (j - i) > 1 or head_tail:
            result.extend(path[i:j])
        else:
            removed += j - i
        i = j
    return result, removed


# ==================== 票价（对齐 FareCalculator） ====================
def calc_base_fare(city, distance):
    """按基础里程票价表计算票价。"""
    if distance <= 0:
        return 0.0
    for fs in city.fare_segments:
        if distance >= fs.get('rangeStart', 0) and distance < fs.get('rangeEnd', 0):
            return fs.get('fare', 0)
    le = city.linear_extension
    if le and distance >= le.get('threshold', math.inf):
        return le.get('baseFare', 0) + (distance - le['threshold']) * le.get('ratePerKm', 0)
    return city.default_fare if city.default_fare is not None else DEFAULT_FARE


def find_special_rule(city, line_id):
    """查找适用于指定线路的特殊票价规则。"""
    for r in city.special_rules:
        if line_id in (r.get('use_lines') or r.get('useLines') or []):
            return r
    for r in city.special_rules:
        if line_id == r.get('line_id') or line_id == r.get('lineId'):
            return r
    return None


# 票价按计价系统分段累计；跨系统不合并，城际里程不能套地铁阶梯价。
def fare_details(city, path):
    """返回 [(is_special, distance, base_fare, surcharge, total, line_id, start, end)]。"""
    if not path or len(path) < 2:
        return []
    # 虚拟换乘切断：各段独立计费
    runs, part_start = [], 0
    for i in range(1, len(path)):
        a = path[i - 1].rsplit('|', 1)[1]
        b = path[i].rsplit('|', 1)[1]
        if a != b and city.virtual_walk_seconds(a, b) >= 0:
            if i - 1 > part_start:
                runs.append(path[part_start:i])
            part_start = i
    if len(path) - 1 > part_start:
        runs.append(path[part_start:])

    details = []
    for run in runs:
        # 按方向拆段
        segments, cur_dir, cur_st = [], None, []
        for node in run:
            d, s = node.rsplit('|', 1)
            if cur_dir is None:
                cur_dir, cur_st = d, [s]
            elif d == cur_dir:
                cur_st.append(s)
            else:
                segments.append((cur_dir, cur_st))
                cur_dir, cur_st = d, [s]
        if cur_st:
            segments.append((cur_dir, cur_st))

        acc = _SysAcc(city)
        for dir_key, sts in segments:
            line_id = dir_key.split('|')[0]
            dist = 0.0
            for i in range(len(sts) - 1):
                d = city.distance_in_direction(dir_key, sts[i], sts[i + 1])
                if d > 0:
                    dist += d
            if dist <= 0 and len(sts) < 2:
                continue
            seg = (dist, line_id, sts[0], sts[-1])
            rule = find_special_rule(city, line_id)
            complete = rule is not None and (
                rule.get('defaultFare') is not None or rule.get('default_fare') is not None
                or rule.get('segments') or rule.get('all') is not None)
            surcharge = rule.get('surcharge') if rule else None
            if rule is not None and complete:
                # 完整特殊票价会截断当前系统累积，确保两套规则互不污染
                details.extend(acc.flush())
                if rule.get('all') is not None:
                    fare = rule['all']
                else:
                    fare = _special_config_fare(dist, rule)
                details.append((True, dist, fare, 0.0, fare, line_id, sts[0], sts[-1]))
                continue
            if rule is not None and surcharge:
                # 附加费：普通里程照算 + 单独附加费明细（区间精确匹配否则取最大值）
                extra = 0.0
                max_price = 0.0
                for s in surcharge:
                    if sts[0] == s.get('node_a') and sts[-1] == s.get('node_b'):
                        extra = s.get('price', 0)
                        break
                    max_price = max(max_price, s.get('price', 0))
                if extra == 0:
                    extra = max_price
                details.extend(acc.accumulate(seg, _system_of(city, line_id)))
                details.append((True, dist, 0.0, extra, extra, line_id, sts[0], sts[-1]))
                continue
            details.extend(acc.accumulate(seg, _system_of(city, line_id)))
        details.extend(acc.flush())
    return details


def _system_of(city, line_id):
    """这一段归哪个计价系统；mergeAcrossSystems 打开时全部并回 metro。"""
    if city.merge_across:
        return 'metro'
    return city.line_fare_system.get(line_id, 'metro')


def _round_half_up(value, digits):
    """按四舍五入（half up）规则保留指定小数位。"""
    p = 10 ** digits
    return math.floor(value * p + 0.5) / p


def system_fare(rule, distance):
    """按计价系统规则算价；未配置（ladder 且无自带阶梯）返回 None 让调用方回落。"""
    if distance <= 0:
        return 0.0
    mode = rule.get('mode') or 'ladder'
    raw = None
    if mode == 'flat':
        raw = rule.get('baseFare')
        if raw is None:
            raw = rule.get('defaultFare')
    elif mode == 'perKm':
        raw = (rule.get('baseFare') or 0.0) + (rule.get('ratePerKm') or 0.0) * distance
    else:
        segs = rule.get('segments') or []
        if not segs:
            return None
        max_fare = 0.0
        for fs in segs:
            if distance >= fs.get('rangeStart', 0) and distance < fs.get('rangeEnd', 0):
                raw = fs.get('fare', 0)
                break
            max_fare = max(max_fare, fs.get('fare', 0))
        if raw is None:
            le = rule.get('linearExtension')
            if le and distance >= le.get('threshold', 0):
                raw = le.get('baseFare', 0) + (distance - le.get('threshold', 0)) * le.get('ratePerKm', 0)
            else:
                raw = max_fare
    if raw is None:
        return None
    mn = rule.get('minFare')
    if mn is not None and raw < mn:
        raw = mn
    rt = rule.get('roundTo')
    if rt is not None:
        raw = _round_half_up(raw, int(rt))
    return raw


class _SysAcc:
    """按计价系统累积里程（对齐 FareCalculator.SysAccumulator）。

    系统一切换就结算——否则「地铁 5 km + 城际 100 km」会被同一张阶梯表吃掉，
    105 km 按地铁算是 16 元，按城际算才是 60 多元。
    """

    def __init__(self, city):
        """加载城市地图并初始化线路、站点、图与计价规则。"""
        self.city = city
        self.sys_id = None
        self.dist = 0.0
        self.line_id = None
        self.start = None
        self.end = None

    def accumulate(self, seg, sys_id):
        """把连续同计价系统的区间累积成一段，供票价分段统计。"""
        dist, line_id, start, end = seg
        out = []
        target = 'metro' if self.city.merge_across else (sys_id or 'metro')
        if self.sys_id is not None:
            combine = True
            if not self.city.merge_across:
                rule = self.city.fare_systems.get(self.sys_id)
                if rule is not None:
                    combine = rule.get('combine', True)
            if self.sys_id != target or not combine or self.dist == 0:
                out.extend(self.flush())
        if self.sys_id is None:
            self.sys_id = target
        self.dist += dist
        if self.line_id is None:
            self.line_id, self.start = line_id, start
        self.end = end
        return out

    def flush(self):
        """把当前累积的区间写入结果并重置状态。"""
        if self.line_id is None or self.dist <= 0:
            self.reset()
            return []
        rule = self.city.fare_systems.get(self.sys_id or 'metro')
        base = None
        special = False
        if rule is not None and not rule.get('inherited'):
            base = system_fare(rule, self.dist)
            special = base is not None
        if base is None:
            base = calc_base_fare(self.city, self.dist)
            special = False
        result = [(special, self.dist, base, 0.0, base,
                   self.line_id, self.start, self.end)]
        self.reset()
        return result

    def reset(self):
        """重置累积器的状态。"""
        self.sys_id = None
        self.dist = 0.0
        self.line_id = None
        self.start = None
        self.end = None


def _special_config_fare(distance, rule):
    """按特殊票价规则的分段里程计算票价。"""
    if distance <= 0:
        return 0.0
    start_price = rule.get('defaultFare', rule.get('default_fare'))
    segs = rule.get('segments')
    if segs:
        max_fare = 0.0
        for fs in segs:
            if distance >= fs.get('rangeStart', 0) and distance < fs.get('rangeEnd', 0):
                return fs.get('fare', 0)
            max_fare = max(max_fare, fs.get('fare', 0))
        return max_fare
    return start_price if start_price is not None else 2.0


def fare_without_special(city, path):
    """忽略 specialLines 的特殊票价，但**仍按计价系统分段**。

    以前这里是「整条路径里程加起来算一次阶梯」，只要行程全在一条
    非地铁线路上（怀密线 144 km、穗深城际 76 km），就会算出一个
    漂亮的「地铁价」，跟真实票价差一倍。计价系统上线后，即使不看
    特殊规则，城际/市郊也得走各自的表。
    """
    if not path or len(path) < 2:
        return city.default_fare if city.default_fare is not None else DEFAULT_FARE
    total = 0.0
    acc = _SysAcc(city)
    cur_dir, cur_st = None, []
    details = []

    def close_segment():
        """结束当前区间并写入结果列表。"""
        if cur_dir is None or len(cur_st) < 2:
            return
        dist = 0.0
        for i in range(len(cur_st) - 1):
            d = city.distance_in_direction(cur_dir, cur_st[i], cur_st[i + 1])
            if d and d > 0:
                dist += d
        if dist <= 0:
            return
        line_id = cur_dir.split('|')[0]
        details.extend(acc.accumulate(
            (dist, line_id, cur_st[0], cur_st[-1]), _system_of(city, line_id)))

    for i in range(len(path) - 1):
        d1, s1 = path[i].rsplit('|', 1)
        d2, s2 = path[i + 1].rsplit('|', 1)
        if s1 != s2 and d1 == d2:
            if d1 != cur_dir:
                close_segment()
                cur_dir, cur_st = d1, [s1]
            cur_st.append(s2)
        else:
            close_segment()
            cur_dir, cur_st = None, []
    close_segment()
    details.extend(acc.flush())
    for d in details:
        total += d[4]
    return total


def fare_with_special(city, path):
    """按路径分段计算含特殊规则的票价。"""
    details = fare_details(city, path)
    total = sum(d[4] for d in details)
    special = sum(d[4] if d[0] else d[3] for d in details)
    return total, special


# ==================== 总时间（对齐 TimeCalculator.computeTotalTime） ====================
def compute_total_time(city, path, weight, weekday, minutes):
    # 1. 列车运行
    """汇总乘车、换乘、停站与进出站时间。"""
    train = 0.0
    cur_dir, prev_st = None, None
    for node in path:
        d, s = node.rsplit('|', 1)
        if cur_dir is None or d != cur_dir:
            cur_dir, prev_st = d, s
            continue
        dist = city.distance_in_direction(d, prev_st, s)
        if dist > 0:
            train += city.run_time(dist, d.split('|')[0], d, prev_st, s)
        prev_st = s

    # 2. 换乘（步行 + 候车）
    # 只有「换过去之后确实要坐车」才加候车时间；纯步行段（虚拟换乘直达）
    # 不能把目标线路的发车间隔算进去，否则昌平→昌平北会变成 63 分钟。
    has_ride = False
    for i in range(len(path) - 1):
        d1, s1 = path[i].rsplit('|', 1)
        d2, s2 = path[i + 1].rsplit('|', 1)
        if d1 == d2:
            dist = city.distance_in_direction(d1, s1, s2)
            if dist > 0:
                has_ride = True
                break

    transfer_total = 0.0
    prev_dir = None
    for i, node in enumerate(path):
        d, s = node.rsplit('|', 1)
        if i == 0:
            prev_dir = d
            continue
        if d != prev_dir:
            transfer_station = path[i - 1].rsplit('|', 1)[1]
            walk = city.transfer_time(transfer_station, prev_dir, d)
            virtual = city.virtual_walk_seconds(transfer_station, s)
            if virtual >= 0:
                walk = virtual
            # 这一换乘之后是否还有同方向的乘车段
            ride_after = False
            for j in range(i + 1, len(path)):
                dj, sj = path[j].rsplit('|', 1)
                if dj != d:
                    break
                prev_sj = path[j - 1].rsplit('|', 1)[1]
                if city.distance_in_direction(d, prev_sj, sj) > 0:
                    ride_after = True
                    break
            transfer_total += walk + (city.wait_time(d, weekday, minutes) if ride_after else 0.0)
            prev_dir = d

    # 3. 停站
    stop = 0.0
    for node in path[:-1]:
        d, s = node.rsplit('|', 1)
        stop += city.stop_time_map.get((s, d), city.dwell)

    # 4. 进站 + 起点候车（纯步行不计进站/候车）
    first_dir = path[0].rsplit('|', 1)[0]
    if not has_ride:
        return transfer_total
    start_wait = city.wait_time(first_dir, weekday, minutes)
    return train + transfer_total + stop + city.entry_time * 2 + start_wait


def path_distance(city, path):
    """累计路径中所有同方向相邻站的距离。"""
    total = 0.0
    for i in range(len(path) - 1):
        d1, s1 = path[i].rsplit('|', 1)
        d2, s2 = path[i + 1].rsplit('|', 1)
        if s1 == s2 or d1 != d2:
            continue
        d = city.distance_in_direction(d1, s1, s2)
        if d is not None and d > 0:
            total += d
    return total


# ==================== 分段展示（对齐 getRouteSegments） ====================
def route_segments(city, path):
    """把路径切分为按线路与方向的分段。"""
    if not path or len(path) < 2:
        return []
    raw = []
    cur_dir, cur_sts = None, []
    for node in path:
        d, s = node.rsplit('|', 1)
        if d == cur_dir:
            cur_sts.append(s)
        else:
            if cur_sts:
                raw.append((cur_dir, cur_sts))
            cur_dir, cur_sts = d, [s]
    if cur_sts:
        raw.append((cur_dir, cur_sts))

    segs = []
    origin = path[0].rsplit('|', 1)[1] if path else None
    for idx, (dir_key, sts) in enumerate(raw):
        line_id = dir_key.split('|')[0]
        # 出发前 / 换乘时的站外步行：插一条步行段
        prev_end = None
        if idx > 0:
            prev_end = raw[idx - 1][1][-1] if raw[idx - 1][1] else None
        else:
            prev_end = origin
        if prev_end and sts and prev_end != sts[0]:
            w = city.virtual_walk_seconds(prev_end, sts[0])
            if w >= 0:
                segs.append({'is_walk': True, 'from': prev_end, 'to': sts[0],
                             'minutes': max(1, round(w / 60))})
        if len(sts) < 2:
            # 纯步行落点：记到上一段的出站信息
            if segs and segs[-1].get('end') and segs[-1]['end'] != sts[0]:
                w = city.virtual_walk_seconds(segs[-1]['end'], sts[0])
                if w >= 0:
                    segs[-1]['walk_out'] = max(1, round(w / 60))
                    segs[-1]['walk_out_to'] = sts[0]
            continue
        out_station = False
        virtual_walk_min = 0
        if idx > 0:
            prev_dir, prev_sts = raw[idx - 1]
            prev_end = prev_sts[-1] if prev_sts else None
            if city.transfer_status(sts[0], prev_dir, dir_key) == 'out_station':
                out_station = True
            if prev_end and prev_end != sts[0]:
                w = city.virtual_walk_seconds(prev_end, sts[0])
                if w >= 0:
                    out_station = True
                    virtual_walk_min = max(1, round(w / 60))

        parts = dir_key.split('|')
        st_list = city.dir_stations.get(dir_key) or []
        actual_end = parts[2]
        if len(sts) >= 2 and st_list:
            i_first, i_last = st_list.index(sts[0]) if sts[0] in st_list else -1, \
                st_list.index(sts[-1]) if sts[-1] in st_list else -1
            if i_first >= 0 and i_last >= 0:
                actual_end = parts[2] if i_first < i_last else parts[1]

        direction = actual_end
        if city.has_loop.get(line_id):
            dtype = city.dir_direction_type.get(dir_key, '')
            if len(sts) > 1 and dtype.lower() == 'inner':
                direction = sts[1] + '（内环）'
            elif len(sts) > 1 and dtype.lower() == 'outer':
                direction = sts[1] + '（外环）'

        seg = {'line_id': line_id, 'line_name': city.line_name.get(line_id, line_id),
               'start': sts[0], 'end': sts[-1], 'count': len(sts) - 1,
               'direction': direction, 'out_station': out_station,
               'virtual_walk': virtual_walk_min, 'walk_out': 0}
        segs.append(seg)

    # 合并同线相邻段（方向键可能因分段运营切换，但乘客看到的是一条连续线）
    merged = []
    for cur in segs:
        if merged:
            prev = merged[-1]
            if (not prev.get('is_walk') and not cur.get('is_walk')
                    and prev.get('line_id') == cur.get('line_id')
                    and not prev['out_station']
                    and not cur['out_station'] and prev['end'] == cur['start']):
                prev['end'] = cur['end']
                prev['count'] += cur['count']
                prev['direction'] = cur['direction']
                continue
        merged.append(cur)
    return merged


# ==================== 随机游走（对齐 MetroGraph.findRandomPath） ====================
def random_walk_path(city, start, end, rng, step_limit=None):
    """随机化 DFS + 回退：每步在当前节点的邻居里随机挑一个没走过的，走不通就退回。"""
    if start == end:
        dirs = sorted(city.station_dirs.get(start) or ())
        return [dirs[0] + '|' + start] if dirs else []
    starts = [d + '|' + start for d in (city.station_dirs.get(start) or ())]
    if not starts or not city.station_dirs.get(end):
        return None
    rng.shuffle(starts)
    limit = step_limit or (200 + 4 * len(city.graph))

    def shuffled(node):
        """打乱邻居顺序，用于随机游走路径测试。"""
        opts = list(city.graph.get(node) or ())
        rng.shuffle(opts)
        return opts

    for restart in range(3):
        first = starts[restart % len(starts)]
        path = [first]
        visited = {first}
        visited_st = {first.rsplit('|', 1)[1]}
        frames = [{'node': first, 'opts': shuffled(first), 'i': 0}]
        while frames:
            frame = frames[-1]
            if frame['i'] >= len(frame['opts']):
                frames.pop()
                if len(path) > 1:
                    path.pop()
                continue
            nxt = frame['opts'][frame['i']]
            frame['i'] += 1
            if not nxt or nxt in visited:
                continue
            st = nxt.rsplit('|', 1)[1]
            if st in visited_st:
                continue
            visited.add(nxt)
            visited_st.add(st)
            path.append(nxt)
            if st == end:
                return path
            if len(path) > limit:
                break
            frames.append({'node': nxt, 'opts': shuffled(nxt), 'i': 0})
    return None


def find_random_path(city, start, end, weight, weekday, minutes, attempts=8):
    """随机游走找一条「绕路但有效」的路线；不合格（太短/超过 4 小时）就重试。"""
    shortest = find_transfer_path(city, start, end, weight, weekday, minutes)
    base_sec = None
    if shortest and shortest.get('path'):
        base_sec = compute_total_time(city, shortest['path'], weight, weekday, minutes)
    rng = random.Random()
    for _ in range(max(1, attempts)):
        path = random_walk_path(city, start, end, rng)
        if not path:
            continue
        total = compute_total_time(city, path, weight, weekday, minutes)
        if not UNLIMITED and total > 4 * 3600:
            continue
        if base_sec is not None and total < base_sec * 1.2:
            continue
        fare, special = fare_with_special(city, path)
        return {'path': path, 'transfers': count_transfers(city, path), 'fare': fare,
                'random': True}
    return shortest


# ==================== 最长路线（4 小时以内尽量绕） ====================
def find_longest_path(city, start, end, weight, weekday, minutes,
                      budget=None, candidates=40):
    """4 小时内尽量长的路线：绕经离起终点最远的中转站。

    步骤：
    1. 先算最短路线作为下限基准（必须 >= 1.2 倍）；
    2. 按「直线绕行距离 d(起,s)+d(s,终)-d(起,终)」给所有站排序，取前 N 个候选；
    3. 每个候选 s 拼 起→s、s→终 两段最短路，算总时间；
    4. 选总时间最长且 <= 4 小时、>= 1.2 倍最短的那条。
    """
    if budget is None:
        budget = 24 * 365 * 3600 if UNLIMITED else 4 * 3600
    shortest = find_transfer_path(city, start, end, weight, weekday, minutes)
    base_sec = compute_total_time(city, shortest['path'], weight, weekday, minutes) \
        if shortest and shortest.get('path') else 0

    coords = {}
    for name, st in city.stations.items():
        if st.get('lon') is not None and st.get('lat') is not None:
            coords[name] = (st['lon'], st['lat'])
    if start not in coords or end not in coords:
        return shortest

    def d(a, b):
        """平面近似距离，用于挑选取绕行中转站。"""
        (x1, y1), (x2, y2) = coords[a], coords[b]
        return math.hypot((x1 - x2) * 96.0, (y1 - y2) * 111.0)

    direct = d(start, end)
    ranked = sorted(((d(start, nm) + d(nm, end) - direct, nm) for nm in coords
                     if nm != start and nm != end), reverse=True)[:max(1, candidates)]

    best, best_sec = None, 0.0
    for _, mid in ranked:
        p1 = find_transfer_path(city, start, mid, weight, weekday, minutes)
        p2 = find_transfer_path(city, mid, end, weight, weekday, minutes)
        if not p1 or not p2 or not p1.get('path') or not p2.get('path'):
            continue
        path = list(p1['path']) + list(p2['path'])[1:]
        total = compute_total_time(city, path, weight, weekday, minutes)
        if total > budget:
            continue
        if total < base_sec * 1.2:
            continue
        if total > best_sec:
            best_sec = total
            best = path

    # 再试「两个中转站」的组合，把时长往 4 小时推
    top = [nm for _, nm in ranked[:6]]
    for a in top:
        p1 = find_transfer_path(city, start, a, weight, weekday, minutes)
        if not p1 or not p1.get('path'):
            continue
        for b in top:
            if b == a:
                continue
            p2 = find_transfer_path(city, a, b, weight, weekday, minutes)
            p3 = find_transfer_path(city, b, end, weight, weekday, minutes)
            if not p2 or not p3 or not p2.get('path') or not p3.get('path'):
                continue
            path = list(p1['path']) + list(p2['path'])[1:] + list(p3['path'])[1:]
            total = compute_total_time(city, path, weight, weekday, minutes)
            if total > budget or total < base_sec * 1.2:
                continue
            if total > best_sec:
                best_sec = total
                best = path

    if not best:
        return shortest
    fare, special = fare_with_special(city, best)
    return {'path': best, 'transfers': count_transfers(city, best), 'fare': fare,
            'longest': True}


# ==================== 主入口（对齐 findTransferPath 三路搜索） ====================
# 先搜普通线路，再搜含特殊线路的方案，最后按权重择优。
def find_transfer_path(city, start, end, weight, weekday, minutes):
    """比较普通与特殊线路候选，选出最优换乘路径。"""
    w_excl = weight[:5] + (weight[5],)
    r1 = dijkstra(city, start, end, weight, weekday, minutes, True)
    r2 = dijkstra(city, start, end, weight, weekday, minutes, False)
    shortest = dijkstra(city, start, end, (1.0, 0.0, math.inf, 0.0, 0.0, 0.0), weekday, minutes, True)

    def post(r):
        """把原始搜索结果补充票价与特殊规则字段。"""
        if r is None:
            return None
        t, cost, path = r
        path, _ = prefix_filter(path)
        return {'transfers': count_transfers(city, path) if path else -1,
                'cost': cost, 'path': path}

    r1, r2, shortest = post(r1), post(r2), post(shortest)
    shortest_path = shortest['path'] if shortest else []

    fare1, special1 = fare_with_special(city, shortest_path)
    fare2, special2 = fare_with_special(city, r2['path']) if r2 and r2['path'] else (2.0, 0.0)

    def attach(r, fare, special):
        """把票价与特殊规则附到路线结果上。"""
        if r is None:
            return None
        r['fare'] = fare
        r['special'] = special
        return r

    attach(r1, fare1, 0.0)
    attach(r2, fare2, special2)

    money_w = weight[2]
    if money_w == math.inf and r1 and r1['transfers'] != -1:
        return r1
    if r1 is None or r1['transfers'] == -1:
        return r2
    r1['cost'] = fare1 * money_w + r1['cost']
    r2['cost'] = fare2 * money_w + r2['cost']
    return r1 if r1['cost'] < r2['cost'] else r2


def resolve_station(city, name):
    """站名解析：精确 → 前缀唯一匹配 → 其他站名。"""
    if name in city.stations:
        return name
    hits = [s for s in city.stations if s.startswith(name)]
    if len(hits) == 1:
        return hits[0]
    for s in city.stations.values():
        if name in (s.get('otherNames') or []):
            return s['name']
    if hits:
        raise SystemExit('站名 "%s" 有多个候选：%s' % (name, '、'.join(hits[:8])))
    raise SystemExit('站名 "%s" 不存在' % name)


def format_result(city, result, weekday, minutes, weight):
    """把路线结果格式化为命令行输出文本。"""
    if result is None or result['transfers'] == -1:
        print('不可达')
        return
    path = result['path']
    total_time = compute_total_time(city, path, weight, weekday, minutes)
    distance = path_distance(city, path)
    fare = result.get('fare', 0)

    print('=' * 56)
    print('%s → %s' % (path[0].rsplit('|', 1)[1], path[-1].rsplit('|', 1)[1]))
    print('=' * 56)
    print('总时间  %.1f 分钟' % (total_time / 60.0))
    print('距离    %.1f 千米' % distance)
    print('换乘    %d 次' % result['transfers'])
    # 城际里程远超地铁阶梯，走线性扩展后会算出 18.5587 这种小数，显示到 0.1 元即可
    print('票价    %g 元' % round(fare, 1))
    print('-' * 56)

    segs = route_segments(city, path)
    if not segs:
        print('全程站外步行（虚拟换乘），不产生乘车段与车费')
        return
    for i, seg in enumerate(segs):
        if seg.get('is_walk'):
            print('出站步行 %d 分钟：%s → %s（虚拟换乘）'
                  % (seg['minutes'], seg['from'], seg['to']))
            continue
        prefix = '乘坐' if (i == 0 or segs[i - 1].get('is_walk')) else '再换乘'
        out = '（出站）' if seg['out_station'] else ''
        line = '%s%s' % (seg['line_name'], out)
        print('%s开往「%s」的%s，%d 站后到达「%s」'
              % (prefix, seg['direction'], line, seg['count'], seg['end']))
        if seg.get('walk_out'):
            print('  出站步行 %d 分钟到「%s」' % (seg['walk_out'], seg['walk_out_to']))
    if len(path) <= 1:
        print('无需乘坐地铁')
    print('-' * 56)
    print('节点路径（%d 节点）:' % len(path))
    for node in path:
        d, s = node.rsplit('|', 1)
        print('  [%s] %s' % (d, s))


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser(description='MetroAndroid 路线规划 Python 复刻')
    ap.add_argument('city', help='城市名，如 上海/广州/深圳/北京/合肥')
    ap.add_argument('start', help='起点站名（支持前缀）')
    ap.add_argument('end', help='终点站名（支持前缀）')
    ap.add_argument('--strategy', default='time', choices=sorted(STRATEGIES),
                    help='time=最短时间 transfer=最少换乘 crowd=最不拥挤 distance=最短距离 custom=自定义权重')
    ap.add_argument('--depart', default='08:00', help='出发时刻 HH:MM（影响候车/拥挤）')
    ap.add_argument('--weekday', default='mon', help='星期 mon/tue/wed/thu/fri/sat/sun')
    ap.add_argument('--future', action='store_true', help='未来模式（暂缓线路参与规划）')
    ap.add_argument('--random', action='store_true', help='随机游走：随机绕路，而不是最短路径')
    ap.add_argument('--longest', action='store_true', help='最长路线：4 小时内尽量绕远')
    ap.add_argument('--unlimited', action='store_true', help='关闭防沉迷的 4 小时上限')
    ap.add_argument('--map-dir', default=None, help='地图 JSON 目录（默认 app/src/main/assets/map）')
    args = ap.parse_args()

    map_dir = args.map_dir or os.path.join(os.path.dirname(__file__), '..',
                                           'app', 'src', 'main', 'assets', 'map')
    path = None
    for fn in os.listdir(map_dir):
        if fn.endswith('.json') and args.city in fn:
            path = os.path.join(map_dir, fn)
            break
    if path is None:
        raise SystemExit('找不到城市地图：%s（目录 %s）' % (args.city, map_dir))

    city = CityData(path, future_mode=args.future)
    start = resolve_station(city, args.start)
    end = resolve_station(city, args.end)

    hh, mm = (int(x) for x in args.depart.split(':'))
    weekday = args.weekday.strip().lower()[:3]
    if weekday not in DAY_ABBR.values():
        raise SystemExit('星期必须是 %s' % '/'.join(sorted(DAY_ABBR.values())))

    weight = STRATEGIES[args.strategy]
    if args.longest:
        result = find_longest_path(city, start, end, weight, weekday, hh * 60 + mm)
    elif args.random:
        result = find_random_path(city, start, end, weight, weekday, hh * 60 + mm)
    else:
        result = find_transfer_path(city, start, end, weight, weekday, hh * 60 + mm)
    format_result(city, result, weekday, hh * 60 + mm, weight)


if __name__ == '__main__':
    main()
