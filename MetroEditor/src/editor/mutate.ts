/** 数据变更层：所有编辑都改 store.data，然后 touch() 触发节流重绘 */
import { store, touch, showToast } from "../state";
import { havKm } from "../geo";

/** 地图文档对象的简写类型。 */
type Data = any;

/** 站名 → 站对象（data.stations 是数组） */
export function stationMap(data: Data): Record<string, any> {
  const m: Record<string, any> = {};
  for (const s of data.stations) m[s.name] = s;
  return m;
}

/** 按线路 ID 取线路对象。 */
function getLine(data: Data, lineId: string) {
  return data.lines[lineId];
}

/** 按线路 ID 与下标取方向对象。 */
function getDir(data: Data, lineId: string, dirIdx: number) {
  return data.lines[lineId]?.direction?.[dirIdx];
}

/** 取站点的 WGS-84 经纬度。 */
function stLonLat(data: Data, name: string): [number, number] | null {
  const s = stationMap(data)[name];
  return s && typeof s.lon === "number" ? [s.lon, s.lat] : null;
}

/** 查询两站之间的区间距离。 */
function nextDist(data: Data, aName: string, bName: string): number | null {
  const a = stLonLat(data, aName);
  const b = stLonLat(data, bName);
  if (!a || !b) return null;
  return +(havKm(a[0], a[1], b[0], b[1]) * store.nextFactor).toFixed(2);
}

/** 找到站序互逆的对向方向 */
export function findMirrorDir(data: Data, lineId: string, dirIdx: number): number {
  const line = getLine(data, lineId);
  if (!line) return -1;
  const names = line.direction[dirIdx]?.station?.map((s: any) => s.name) || [];
  for (let i = 0; i < line.direction.length; i++) {
    if (i === dirIdx) continue;
    const other = line.direction[i].station.map((s: any) => s.name);
    if (other.length !== names.length) continue;
    let rev = true;
    for (let k = 0; k < names.length; k++) {
      if (other[k] !== names[names.length - 1 - k]) { rev = false; break; }
    }
    if (rev) return i;
  }
  return -1;
}

/** 重建某线路在各站的 stations[].lines[] 条目（保持其他线路条目不动） */
export function rebuildStationLines(data: Data, lineId: string) {
  const line = getLine(data, lineId);
  if (!line) return;
  const sm = stationMap(data);
  const byStation = new Map<string, any[]>();
  for (const dir of line.direction || []) {
    for (const st of dir.station || []) {
      if (!byStation.has(st.name)) byStation.set(st.name, []);
      const entry: any = { id: lineId, start: dir.start, end: dir.end };
      if (st.status === "pending") entry.status = "pending";
      byStation.get(st.name)!.push(entry);
    }
  }
  for (const [name, entries] of byStation) {
    const s = sm[name];
    if (!s) continue;
    s.lines = [...(s.lines || []).filter((e: any) => e.id !== lineId), ...entries];
  }
  // 该线路不再服务的站，摘掉条目
  for (const s of data.stations) {
    if (!byStation.has(s.name) && (s.lines || []).some((e: any) => e.id === lineId)) {
      s.lines = s.lines.filter((e: any) => e.id !== lineId);
    }
  }
}

// ---------------------------------------------------------------- 站点

/** 修改站点经纬度并联动刷新视图。 */
export function setStationCoord(name: string, lon: number, lat: number, silent = false) {
  const s = stationMap(store.data)[name];
  if (!s) return;
  s.lon = +lon.toFixed(6);
  s.lat = +lat.toFixed(6);
  if (!silent) touch();
}

/** 分线站台坐标（换乘站按线路单独编辑）；coord=null 清除 */
export function setPlatformCoord(name: string, lineId: string, coord: { lon: number; lat: number } | null, silent = false) {
  const s = stationMap(store.data)[name];
  if (!s) return;
  s.lines = s.lines || [];
  let entry = s.lines.find((e: any) => e.id === lineId);
  if (!entry) {
    if (!coord) return;
    // 该站没有该线路条目（理论上不该发生），先重建一次
    rebuildStationLines(store.data, lineId);
    entry = (s.lines || []).find((e: any) => e.id === lineId);
    if (!entry) return;
  }
  if (coord) {
    entry.platform_coord = { lon: +coord.lon.toFixed(6), lat: +coord.lat.toFixed(6) };
  } else {
    delete entry.platform_coord;
  }
  if (!silent) touch();
}

/** 深度替换受限子树里的字符串（改名用） */
function deepReplace(obj: any, oldName: string, newName: string, depth = 0) {
  if (depth > 8 || obj == null) return;
  if (typeof obj === "string") return;
  if (Array.isArray(obj)) {
    for (let i = 0; i < obj.length; i++) {
      if (obj[i] === oldName) obj[i] = newName;
      else deepReplace(obj[i], oldName, newName, depth + 1);
    }
    return;
  }
  if (typeof obj === "object") {
    for (const k of Object.keys(obj)) {
      if (obj[k] === oldName) obj[k] = newName;
      else deepReplace(obj[k], oldName, newName, depth + 1);
    }
  }
}

// 重命名是全局操作：方向站序、换乘、切线与几何都要跟着改，否则会出现悬空引用。
/** 站名全局替换：站表 + 所有方向 + 关联元数据 + 历史 ops */
export function renameStation(oldName: string, newName: string): boolean {
  const data = store.data;
  if (!newName || newName === oldName) return false;
  if (stationMap(data)[newName]) {
    showToast(`已存在同名站「${newName}」`);
    return false;
  }
  const s = stationMap(data)[oldName];
  if (!s) return false;
  s.name = newName;
  for (const line of Object.values(data.lines) as any[]) {
    for (const dir of line.direction || []) {
      for (const st of dir.station || []) {
        if (st.name === oldName) st.name = newName;
      }
      if (dir.connect_station === oldName) dir.connect_station = newName;
      if (dir.waypoints) deepReplace(dir.waypoints, oldName, newName);
      if (dir.segment_types) deepReplace(dir.segment_types, oldName, newName);
      if (dir.express_stops) deepReplace(dir.express_stops, oldName, newName);
      if (dir.routings) deepReplace(dir.routings, oldName, newName);
      if (dir.tangents && dir.tangents[oldName]) {
        dir.tangents[newName] = dir.tangents[oldName];
        delete dir.tangents[oldName];
      }
    }
  }
  // 站表里其余站的 lines[].start/end / 关联元数据
  for (const st of data.stations) {
    for (const l of st.lines || []) {
      if (l.start === oldName) l.start = newName;
      if (l.end === oldName) l.end = newName;
    }
  }
  for (const key of ["transfers", "virtual_transfers"]) {
    if (Array.isArray(data[key])) deepReplace(data[key], oldName, newName);
  }
  if (data.history?.ops) deepReplace(data.history.ops, oldName, newName);
  touch();
  return true;
}

/** 从方向中删除站（重算断口 next；自动镜像对向） */
export function removeStationFromDir(lineId: string, dirIdx: number, name: string) {
  const data = store.data;
  const dir = getDir(data, lineId, dirIdx);
  if (!dir) return;
  const idx = dir.station.findIndex((s: any) => s.name === name);
  if (idx < 0) return;
  dir.station.splice(idx, 1);
  if (idx > 0 && idx < dir.station.length) {
    const d = nextDist(data, dir.station[idx - 1].name, dir.station[idx].name);
    if (d != null) dir.station[idx - 1].next = d;
  }
  // 方向起终点更新
  if (dir.station.length) {
    dir.start = dir.station[0].name;
    dir.end = dir.station[dir.station.length - 1].name;
  }
  const mi = findMirrorDir(data, lineId, dirIdx);
  if (mi >= 0) {
    const mdir = getDir(data, lineId, mi);
    const mIdx = mdir.station.findIndex((s: any) => s.name === name);
    if (mIdx >= 0) {
      mdir.station.splice(mIdx, 1);
      if (mIdx > 0 && mIdx < mdir.station.length) {
        const d = nextDist(data, mdir.station[mIdx - 1].name, mdir.station[mIdx].name);
        if (d != null) mdir.station[mIdx - 1].next = d;
      }
      if (mdir.station.length) {
        mdir.start = mdir.station[0].name;
        mdir.end = mdir.station[mdir.station.length - 1].name;
      }
    }
  }
  removeStationRefsEverywhere(name, lineId);
  rebuildStationLines(data, lineId);
  touch();
}

/** 全城删除站点：站表 + 所有方向 + 挂联元数据 */
export function deleteStationEverywhere(name: string) {
  const data = store.data;
  data.stations = data.stations.filter((s: any) => s.name !== name);
  for (const [lineId, line] of Object.entries(data.lines) as any[]) {
    for (let di = 0; di < line.direction.length; di++) {
      const dir = line.direction[di];
      const idx = dir.station.findIndex((s: any) => s.name === name);
      if (idx < 0) continue;
      dir.station.splice(idx, 1);
      if (idx > 0 && idx < dir.station.length) {
        const d = nextDist(data, dir.station[idx - 1].name, dir.station[idx].name);
        if (d != null) dir.station[idx - 1].next = d;
      }
      if (dir.station.length) {
        dir.start = dir.station[0].name;
        dir.end = dir.station[dir.station.length - 1].name;
      }
    }
    removeStationRefsEverywhere(name, lineId);
    rebuildStationLines(data, lineId);
  }
  touch();
}

/** 清理方向外引用该站的元数据（waypoints/segment_types/tangents） */
function removeStationRefsEverywhere(name: string, lineId?: string) {
  const data = store.data;
  for (const [lid, line] of Object.entries(data.lines) as any[]) {
    if (lineId && lid !== lineId) continue;
    for (const dir of line.direction || []) {
      if (dir.waypoints) {
        dir.waypoints = dir.waypoints.filter((wp: any) => wp.after !== name);
      }
      if (dir.segment_types) {
        dir.segment_types = dir.segment_types.filter(
          (sg: any) => sg.from !== name && sg.to !== name
        );
      }
      if (dir.tangents) delete dir.tangents[name];
    }
  }
}

/** 在方向站序里插入新站（重算两侧 next；自动镜像对向） */
export function insertStation(
  lineId: string, dirIdx: number, afterName: string,
  newName: string, lon: number, lat: number
): boolean {
  const data = store.data;
  const dir = getDir(data, lineId, dirIdx);
  if (!dir) return false;
  if (stationMap(data)[newName]) {
    showToast(`已存在同名站「${newName}」`);
    return false;
  }
  const idx = dir.station.findIndex((s: any) => s.name === afterName);
  if (idx < 0) return false;
  // 站表登记
  const sm = stationMap(data);
  if (!sm[newName]) {
    data.stations.push({
      name: newName, lon: +lon.toFixed(6), lat: +lat.toFixed(6),
      city: data.key_city, otherNames: [], lines: [],
    });
  }
  const dPrev = nextDist(data, afterName, newName);
  dir.station.splice(idx + 1, 0, {
    name: newName, next: null, dwell_time: null,
  });
  if (dPrev != null) dir.station[idx].next = dPrev;
  const following = dir.station[idx + 2];
  if (following) {
    const dNext = nextDist(data, newName, following.name);
    dir.station[idx + 1].next = dNext;
  }
  if (dir.station.length) {
    dir.start = dir.station[0].name;
    dir.end = dir.station[dir.station.length - 1].name;
  }
  // 自动镜像对向方向
  const mi = findMirrorDirBeforeInsert(data, lineId, dirIdx, afterName);
  if (mi >= 0) {
    const mdir = getDir(data, lineId, mi);
    // 正向插入后：镜像插入位 = (L2 - 2 - idx)，L2 为正向插入后长度
    const L2 = dir.station.length;
    const mPos = L2 - 2 - idx;
    if (mPos >= 0 && mPos <= mdir.station.length) {
      mdir.station.splice(mPos, 0, { name: newName, next: null, dwell_time: null });
      // 重算镜像方向里新站两侧的 next
      if (mPos > 0) {
        const d = nextDist(data, mdir.station[mPos - 1].name, newName);
        if (d != null) mdir.station[mPos - 1].next = d;
      }
      if (mPos + 1 < mdir.station.length) {
        const d = nextDist(data, newName, mdir.station[mPos + 1].name);
        mdir.station[mPos].next = d;
      }
      if (mdir.station.length) {
        mdir.start = mdir.station[0].name;
        mdir.end = mdir.station[mdir.station.length - 1].name;
      }
    }
  }
  rebuildStationLines(data, lineId);
  touch();
  return true;
}

/** 插入前的镜像判断（正向插入会破坏互逆，需按插入前状态判断） */
function findMirrorDirBeforeInsert(data: Data, lineId: string, dirIdx: number, afterName: string): number {
  const line = getLine(data, lineId);
  const names = line.direction[dirIdx].station.map((s: any) => s.name);
  for (let i = 0; i < line.direction.length; i++) {
    if (i === dirIdx) continue;
    const other = line.direction[i].station.map((s: any) => s.name);
    if (other.length !== names.length) continue;
    let rev = true;
    for (let k = 0; k < names.length; k++) {
      if (other[k] !== names[names.length - 1 - k]) { rev = false; break; }
    }
    if (rev) return i;
  }
  return -1;
}

/** 重算某站两侧的 next（拖站后手动触发） */
export function recomputeNextAround(lineId: string, dirIdx: number, stationName: string) {
  const data = store.data;
  /** 对一个方向应用区间距离重算。 */
  const apply = (dir: any) => {
    const idx = dir.station.findIndex((s: any) => s.name === stationName);
    if (idx < 0) return;
    if (idx > 0) {
      const d = nextDist(data, dir.station[idx - 1].name, stationName);
      if (d != null) dir.station[idx - 1].next = d;
    }
    if (idx + 1 < dir.station.length) {
      const d = nextDist(data, stationName, dir.station[idx + 1].name);
      dir.station[idx].next = d;
    }
  };
  const dir = getDir(data, lineId, dirIdx);
  if (dir) apply(dir);
  const mi = findMirrorDir(data, lineId, dirIdx);
  if (mi >= 0) apply(getDir(data, lineId, mi));
  touch();
}

/** 站序拖拽重排：只重算受影响断口 */
export function moveStationInDir(lineId: string, dirIdx: number, from: number, to: number) {
  const data = store.data;
  const dir = getDir(data, lineId, dirIdx);
  if (!dir || from === to || from < 0 || to < 0 || from >= dir.station.length) return;
  const [moved] = dir.station.splice(from, 1);
  dir.station.splice(to, 0, moved);
  /** 把旧下标映射到移动后的新下标。 */
  const re = (i: number) => {
    if (i >= 0 && i + 1 < dir.station.length) {
      const d = nextDist(data, dir.station[i].name, dir.station[i + 1].name);
      if (d != null) dir.station[i].next = d;
    }
  };
  re(from - 1);           // 原断口
  if (to !== from) { re(to - 1); re(to); }
  if (dir.station.length) {
    dir.start = dir.station[0].name;
    dir.end = dir.station[dir.station.length - 1].name;
  }
  rebuildStationLines(data, lineId);
  touch();
}

// ---------------------------------------------------------------- 线路 / 方向

/** 设置线路属性并标记数据已修改。 */
export function setLineAttr(lineId: string, key: string, value: any) {
  const line = getLine(store.data, lineId);
  if (!line) return;
  line[key] = value;
  touch();
}

/** 设置方向属性并标记数据已修改。 */
export function setDirAttr(lineId: string, dirIdx: number, key: string, value: any) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir) return;
  if (value === "" || value === undefined) delete dir[key];
  else dir[key] = value;
  touch();
}

/** 为线路新增一个空方向。 */
export function addDirection(lineId: string) {
  const line = getLine(store.data, lineId);
  if (!line) return;
  const n = line.direction.length;
  line.direction.push({
    id: `${lineId}_${n}`, start: "", end: "", is_loop: false, is_fast: false,
    direction_type: "", station: [], routings: [], express_stops: [],
    is_future: false, is_future_removed: false, connect_station: null,
    via_directions: [], segment_types: [],
  });
  touch();
}

/** 删除线路指定下标的方向。 */
export function deleteDirection(lineId: string, dirIdx: number) {
  const line = getLine(store.data, lineId);
  if (!line || line.direction.length <= 1) {
    showToast("至少保留一个方向");
    return;
  }
  line.direction.splice(dirIdx, 1);
  line.direction.forEach((d: any, i: number) => { d.id = `${lineId}_${i}`; });
  showToast("已删除方向；history.canon 若指向旧方向 id 请检查");
  rebuildStationLines(store.data, lineId);
  touch();
}

/** 新增线路，返回新线路 ID；重名时返回 null。 */
export function addLine(name: string, color: string, openYear: number): string | null {
  const data = store.data;
  let id = "N1";
  for (let i = 1; data.lines[id]; i++) id = "N" + (i + 1);
  data.lines[id] = {
    name, color, open_year: openYear, maxspeed: 80, formation: ["6B"],
    special: false, disabled: false, pending: [], link: [], resource_links: [],
    direction: [{
      id: `${id}_0`, start: "", end: "", is_loop: false, is_fast: false,
      direction_type: "", station: [], routings: [], express_stops: [],
      is_future: false, is_future_removed: false, connect_station: null,
      via_directions: [], segment_types: [],
    }],
  };
  touch();
  showToast(`已创建线路 ${id}，请到方向里添加站点`);
  return id;
}

// ---------------------------------------------------------------- segment_types（高架/地面）

/** 为区间设置分段类型，并尽量同步镜像方向。 */
export function addSegment(lineId: string, dirIdx: number, from: string, to: string, segType: string) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir) return;
  dir.segment_types = dir.segment_types || [];
  const exists = dir.segment_types.findIndex((s: any) => s.from === from && s.to === to);
  if (exists >= 0) dir.segment_types[exists].type = segType;
  else dir.segment_types.push({ from, to, type: segType });
  // 对向镜像（若站序互逆且没有自己的 segment_types）
  const mi = findMirrorDir(store.data, lineId, dirIdx);
  if (mi >= 0) {
    const mdir = getDir(store.data, lineId, mi);
    const mirrorHasOwn = (mdir.segment_types || []).length > 0;
    if (!mirrorHasOwn) {
      mdir.segment_types = dir.segment_types.map((s: any) => ({
        from: s.to, to: s.from, type: s.type, ...(s.r0 != null ? { r0: s.r1, r1: s.r0 } : {}),
      }));
    }
  }
  touch();
}

/** 删除区间分段配置。 */
export function removeSegment(lineId: string, dirIdx: number, segIdx: number) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir || !dir.segment_types) return;
  const removed = dir.segment_types.splice(segIdx, 1);
  const mi = findMirrorDir(store.data, lineId, dirIdx);
  if (mi >= 0) {
    const mdir = getDir(store.data, lineId, mi);
    const m = (mdir.segment_types || []).findIndex(
      (s: any) => removed[0] && s.from === removed[0].to && s.to === removed[0].from
    );
    if (m >= 0) mdir.segment_types.splice(m, 1);
  }
  touch();
}

/** 设置区间分段的形状参数。 */
export function setSegmentAttr(lineId: string, dirIdx: number, segIdx: number, key: "type" | "r0" | "r1", value: any) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir?.segment_types?.[segIdx]) return;
  if (value === "" || value == null) delete dir.segment_types[segIdx][key];
  else dir.segment_types[segIdx][key] = key === "type" ? value : +value;
  touch();
}

// ---------------------------------------------------------------- waypoints（关键点）

/** 在指定站后新增一个几何控制点。 */
export function addWaypointPoint(lineId: string, dirIdx: number, after: string, lon: number, lat: number) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir) return;
  dir.waypoints = dir.waypoints || [];
  let wp = dir.waypoints.find((w: any) => w.after === after);
  if (!wp) {
    wp = { after, points: [] };
    dir.waypoints.push(wp);
  }
  wp.points.push([+lon.toFixed(6), +lat.toFixed(6)]);
  touch();
}

/** 修改几何控制点的坐标。 */
export function setWaypointPoint(lineId: string, dirIdx: number, wpIdx: number, ptIdx: number, lon: number, lat: number, silent = false) {
  const dir = getDir(store.data, lineId, dirIdx);
  const wp = dir?.waypoints?.[wpIdx];
  if (!wp?.points?.[ptIdx]) return;
  wp.points[ptIdx] = [+lon.toFixed(6), +lat.toFixed(6)];
  if (!silent) touch();
}

/** 删除几何控制点。 */
export function removeWaypointPoint(lineId: string, dirIdx: number, wpIdx: number, ptIdx: number) {
  const dir = getDir(store.data, lineId, dirIdx);
  const wp = dir?.waypoints?.[wpIdx];
  if (!wp) return;
  wp.points.splice(ptIdx, 1);
  if (wp.points.length === 0) dir.waypoints.splice(wpIdx, 1);
  touch();
}

// ---------------------------------------------------------------- tangents（切线）

/** 切线覆盖：站级向量 [dLon, dLat]（度）。map.js 编辑器副本已支持渲染。
 *  站序互逆的对向自动写入取反向量（曲线反向遍历切向量取反），两侧几何一致。 */
export function setTangent(lineId: string, dirIdx: number, name: string, dLon: number, dLat: number, silent = false) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (!dir) return;
  dir.tangents = dir.tangents || {};
  dir.tangents[name] = [
    +dLon.toFixed(6),
    +dLat.toFixed(6),
  ];
  // 镜像到站序互逆的对向（取反向量）
  const mi = findMirrorDir(store.data, lineId, dirIdx);
  if (mi >= 0) {
    const mdir = getDir(store.data, lineId, mi);
    if (mdir) {
      mdir.tangents = mdir.tangents || {};
      mdir.tangents[name] = [-dLon, -dLat].map((v) => +v.toFixed(6));
    }
  }
  if (!silent) touch();
}

/** 清除站点处的切线覆盖。 */
export function clearTangent(lineId: string, dirIdx: number, name: string) {
  const dir = getDir(store.data, lineId, dirIdx);
  if (dir?.tangents) {
    delete dir.tangents[name];
    if (Object.keys(dir.tangents).length === 0) delete dir.tangents;
  }
  // 对向同步清除
  const mi = findMirrorDir(store.data, lineId, dirIdx);
  if (mi >= 0) {
    const mdir = getDir(store.data, lineId, mi);
    if (mdir?.tangents) {
      delete mdir.tangents[name];
      if (Object.keys(mdir.tangents).length === 0) delete mdir.tangents;
    }
  }
  touch();
}

/** 拖站后重算受影响站点的 next（station 面板的按钮也走这里） */
export function recomputeNextAllDirs(lineId: string, dirIdx: number, name: string) {
  recomputeNextAround(lineId, dirIdx, name);
}

// ---------------------------------------------------------------- 全局自动补齐

// 非末站的 next 为空会导致该区间禁行，因此补的是直线距离乘系数，仅作兜底。
/** 一键补齐所有方向缺失的 next（直线 × next 系数，与插站/重算同口径）。
 *  pending 站间距同样按坐标计算；两端点站（末站）不补。 */
export function fixNullNextAll(): number {
  const data = store.data;
  if (!data) return 0;
  let fixed = 0;
  for (const line of Object.values<any>(data.lines || {})) {
    for (const dir of line.direction || []) {
      const sts = dir.station || [];
      for (let i = 0; i < sts.length - 1; i++) {
        if (sts[i].next == null) {
          const d = nextDist(data, sts[i].name, sts[i + 1].name);
          if (d != null) {
            sts[i].next = d;
            fixed++;
          }
        }
      }
    }
  }
  if (fixed) touch();
  return fixed;
}
