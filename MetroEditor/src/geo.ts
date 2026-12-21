/** 几何工具：WGS-84 球面距离、GCJ-02 → WGS-84 反算（与 inject 脚本同口径） */

const PI = Math.PI;
const A = 6378.137; // 赤道半径 km
const EE = 0.0066943799901413165;

/** 两个 WGS-84 经纬度点的大圆距离，km */
export function havKm(lon1: number, lat1: number, lon2: number, lat2: number): number {
  const rad = PI / 180;
  const dLat = (lat2 - lat1) * rad;
  const dLon = (lon2 - lon1) * rad;
  const s =
    Math.sin(dLat / 2) ** 2 +
    Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(dLon / 2) ** 2;
  return 6371 * 2 * Math.asin(Math.sqrt(s));
}

/** GCJ-02 偏移算法的纬度修正项。 */
function transformLat(x: number, y: number): number {
  let ret =
    -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
  ret += ((20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2) / 3;
  ret += ((20 * Math.sin(y * PI) + 40 * Math.sin((y / 3) * PI)) * 2) / 3;
  ret += ((160 * Math.sin((y / 12) * PI) + 320 * Math.sin((y * PI) / 30)) * 2) / 3;
  return ret;
}

/** GCJ-02 偏移算法的经度修正项。 */
function transformLon(x: number, y: number): number {
  let ret =
    300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
  ret += ((20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2) / 3;
  ret += ((20 * Math.sin(x * PI) + 40 * Math.sin((x / 3) * PI)) * 2) / 3;
  ret += ((150 * Math.sin((x / 12) * PI) + 300 * Math.sin((x / 30) * PI)) * 2) / 3;
  return ret;
}

/** 计算 GCJ-02 相对 WGS-84 的经纬度偏移量。 */
function delta(lon: number, lat: number): [number, number] {
  let dLat = transformLat(lon - 105, lat - 35);
  let dLon = transformLon(lon - 105, lat - 35);
  const radLat = (lat / 180) * PI;
  let magic = Math.sin(radLat);
  magic = 1 - EE * magic * magic;
  const sqrtMagic = Math.sqrt(magic);
  dLat = (dLat * 180) / (((A * (1 - EE)) / (magic * sqrtMagic)) * PI);
  dLon = (dLon * 180) / ((A / sqrtMagic) * Math.cos(radLat) * PI);
  return [dLon, dLat];
}

/** GCJ-02 → WGS-84 反算（迭代 3 次收敛，与 verify 脚本同口径） */
export function gcj2wgs(lon: number, lat: number): [number, number] {
  let wLon = lon, wLat = lat;
  for (let i = 0; i < 3; i++) {
    const [dLon, dLat] = delta(wLon, wLat);
    wLon = lon - dLon;
    wLat = lat - dLat;
  }
  return [wLon, wLat];
}

/** POI 名称过滤（与 tools/geo_amap.py 的 name_matches 同口径，宽松版） */
export function isUsableMetroPoi(poiName: string): boolean {
  if (!poiName) return false;
  if (/有轨电车|公交|枢纽|停车场|车辆段/.test(poiName)) return false;
  if (poiName.includes("出口")) return false;
  if (/[A-Za-z]?\d*号?口$/.test(poiName)) return false;
  return true;
}

/** 去掉站名里的括号附注与「站」后缀（匹配 POI 基名用） */
export function nameBase(name: string): string {
  return name
    .replace(/\([^)]*\)|（[^）]*）/g, "")
    .replace(/站$/, "");
}
