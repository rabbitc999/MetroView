/** 后端 API 封装（单城市文件版） */

export interface OpenResult {
  path: string;
  content: string;
  token: string;
  baseUrl: string;
}

/** 打开本地地图 JSON，返回文件内容、会话路径与静态资源基址。 */
export async function openFile(): Promise<OpenResult> {
  return await post("/api/file/open", {});
}

/** 直接打开指定路径（跳过原生对话框，供脚本/测试用） */
export async function openFilePath(path: string): Promise<OpenResult> {
  return await post("/api/file/open", { path });
}

/** 把当前内容写回已打开的地图文件。 */
export async function saveFile(path: string, content: string): Promise<void> {
  await post("/api/file/save", { path, content });
}

/** 另存为：弹出对话框选择路径并写入内容，返回新的会话信息。 */
export async function saveFileAs(suggestedName: string, content: string): Promise<OpenResult> {
  return await post("/api/file/save-as", { suggested_name: suggestedName, content });
}

/** 向本地后端 POST JSON 请求，非 2xx 时抛出带响应正文的错误。 */
async function post(url: string, body: any): Promise<any> {
  const resp = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!resp.ok) throw new Error(await resp.text());
  return resp.json();
}

/** 高德 POI 精简结构，location 为 "lon,lat" 形式的 GCJ-02 坐标。 */
export interface AmapPoi {
  name: string;
  address?: string;
  location: string; // "lon,lat"（GCJ-02）
  pname?: string;
  cityname?: string;
}

/**
 * 按关键字与城市查询高德 POI，返回可用于站点定位的候选。
 *
 * @param keyword - 检索关键字。
 * @param city - 限定城市。
 * @param page - 页码。
 */
export async function searchAmap(keyword: string, city: string, page = 1): Promise<AmapPoi[]> {
  const j = await post("/api/amap", { keyword, city, page });
  return j.pois || [];
}

// ---------------------------------------------------------------- 底图瓦片下载

/** 瓦片下载请求：范围、缩放级别、图片格式与底图样式。 */
export interface TilesRequest {
  name: string;
  bbox: [number, number, number, number]; // [lonMin, latMin, lonMax, latMax]
  zmin: number;
  zmax: number;
  ext: "webp" | "png" | "jpg";
  style: "vector" | "satellite";
}

/** 瓦片下载结果：输出路径、成功/失败数量与失败项。 */
export interface TilesResult {
  zipPath: string;
  total: number;
  written: number;
  failed: number;
  failures: string[];
}

/**
 * 请求后端下载指定 bbox 与缩放级别的底图瓦片。
 *
 * @param req - 瓦片下载请求。
 */
export async function downloadTiles(req: TilesRequest): Promise<TilesResult> {
  return await post("/api/tiles/download", req);
}

/** 按 bbox/z 估算瓦片总数（与后端同口径，用于前端预检提示） */
export function estimateTileCount(bbox: [number, number, number, number], zmin: number, zmax: number): number {
  const lonlat2tile = (lon: number, lat: number, z: number): [number, number] => {
    const n = 1 << z;
    const cl = Math.max(-85.05, Math.min(85.05, lat));
    const x = Math.min(n - 1, Math.max(0, Math.floor(((lon + 180) / 360) * n)));
    const s = Math.sin((cl * Math.PI) / 180);
    const y = Math.min(n - 1, Math.max(0, Math.floor(((0.5 - Math.log((1 + s) / (1 - s)) / 4) / Math.PI) * n)));
    return [x, y];
  };
  let total = 0;
  for (let z = zmin; z <= zmax; z++) {
    const [x0, y0] = lonlat2tile(bbox[0], bbox[3], z);
    const [x1, y1] = lonlat2tile(bbox[2], bbox[1], z);
    total += (x1 - x0 + 1) * (y1 - y0 + 1);
  }
  return total;
}
