/** map.js 渲染宿主：加载数据、节流刷新、afterDraw 钩子分发 */
import { store, touch } from "../state";
import { overlayAfterDraw } from "./overlay";

let refreshTimer: number | undefined;

/** 安装 map.js 的渲染后钩子，供覆盖层在每次重绘后同步。 */
export function initMapHost() {
  (window as any).__edHooks = {
    afterDraw: () => overlayAfterDraw(),
  };
}

/** 节流刷新：合并短时间内的多次修改，避免拖拽时反复重绘。 */
export function scheduleRefresh() {
  clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => refreshNow(), 120);
}

/** 立即用当前 store.data 重绘（保留当前缩放/平移，避免全量刷新重置取景） */
export function refreshNow() {
  if (!store.data || !store.baseUrl) return;
  const w = window as any;
  if (typeof w.loadDataFromAndroid !== "function") return;
  // drawMap 会按全图重置取景；若已有渲染结果，先把当前视图变换存下来，
  // 画完再恢复——编辑拖拽时视野不动。
  let saved: any = null;
  try {
    if (w.__svg?.node() && w.d3?.zoomTransform && w.__zoom) {
      saved = w.d3.zoomTransform(w.__svg.node());
    }
  } catch { /* 首次渲染前无变换 */ }
  const absBase = new URL(store.baseUrl, location.href).href;
  w.loadDataFromAndroid(
    JSON.stringify(store.data),
    store.mode === "future" ? "future" : "now",
    absBase
  );
  if (saved && w.__svg?.node() && w.__zoom) {
    try {
      w.__zoom.transform(w.__svg, saved); // 触发 zoom 事件 → overlay 同步
    } catch { /* 忽略恢复失败 */ }
  }
  // loadDataFromAndroid 内部调 drawMap → __edHooks.afterDraw → overlayAfterDraw
}

/** 判断底图渲染器是否已初始化完成。 */
export function mapReady(): boolean {
  return !!(window as any).__proj;
}

export { touch };
