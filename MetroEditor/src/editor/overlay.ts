/**
 * 编辑覆盖层：全屏 SVG 叠在 map.js 渲染之上。
 * - 站点手柄（拖拽改坐标）
 * - 分线站台手柄（拖拽改 platform_coord，换乘站按线路单独编辑）
 * - 选中线路的关键点（waypoints）手柄与切线（tangents）箭头
 * 与 map.js 的缩放变换通过监听其 zoom 事件保持同步。
 */
import { store, showToast, touch } from "../state";
import {
  setStationCoord, setPlatformCoord, setWaypointPoint, setTangent,
  addSegment, addWaypointPoint, removeWaypointPoint,
} from "./mutate";
import { refreshNow } from "./mapHost";

const NS = "http://www.w3.org/2000/svg";
let svg: SVGSVGElement;
let gStations: SVGGElement;
let gPlat: SVGGElement;
let gSpecial: SVGGElement;

let t = { x: 0, y: 0, k: 1 };
let initialized = false;

/** 拖拽操作的公共字段：起点、当前位置与关联元素。 */
interface DragBase {
  startX: number; startY: number; moved: boolean;
  origLon: number; origLat: number;
}
/** 编辑器支持的拖拽操作类型（站点、站台、控制点等）。 */
type DragOp =
  | (DragBase & { kind: "station"; name: string; el: SVGCircleElement })
  | (DragBase & { kind: "platform"; name: string; lineId: string; el: SVGRectElement })
  | (DragBase & { kind: "waypoint"; lineId: string; dirIdx: number; wpIdx: number; ptIdx: number; el: any })
  | (DragBase & { kind: "tangent"; lineId: string; dirIdx: number; name: string })
  | (DragBase & { kind: "temp-wp" })
  | null;

let drag: DragOp = null;

/** 初始化编辑覆盖层：绑定指针事件并监听渲染完成。 */
export function initOverlay() {
  svg = document.createElementNS(NS, "svg");
  svg.id = "ed-overlay";
  svg.setAttribute("width", "100%");
  svg.setAttribute("height", "100%");
  gStations = mk("g");
  gPlat = mk("g");
  gSpecial = mk("g");
  svg.append(gStations, gPlat, gSpecial);
  document.body.appendChild(svg);

  window.addEventListener("pointermove", onPointerMove);
  window.addEventListener("pointerup", onPointerUp, true);
  window.addEventListener("keydown", (e) => {
    // 输入框内不响应编辑快捷键
    const tgt = e.target as HTMLElement | null;
    if (tgt && (tgt.tagName === "INPUT" || tgt.tagName === "TEXTAREA" || tgt.tagName === "SELECT")) return;
    if (e.key === "Escape") {
      if (tempWp) { cancelTempWp(); showToast("已取消控制点"); }
      if (store.pick) { store.pick = null; rebuild(); }
    }
    // Delete / Backspace：删除选中的关键点
    if ((e.key === "Delete" || e.key === "Backspace") && store.sel?.kind === "waypoint") {
      e.preventDefault();
      const sel = store.sel;
      removeWaypointPoint(sel.lineId, sel.dirIdx, sel.wpIdx, sel.ptIdx);
      showToast("已删除控制点（对向渲染自动镜像）");
      store.sel = { kind: "line", lineId: sel.lineId };
    }
  });
  // 供自动化/测试使用（与 App.__edDebug 配套）
  (window as any).__edOverlay = { rebuild, cancelTempWp };
  initialized = true;
}

/** 创建带命名空间的 SVG 元素。 */
function mk(tag: string): any {
  return document.createElementNS(NS, tag);
}

/** map.js 每次 drawMap 后回调：重挂 zoom 监听 + 重建手柄 */
export function overlayAfterDraw() {
  if (!initialized) return;
  const w = window as any;
  if (!w.__svg || !w.__proj) return;
  // 初始变换：从 g 的 transform 属性解析
  const gt = w.__svg.select("g").attr("transform");
  if (gt) {
    const mt = /translate\(([-\d.e+]+)[,\s]+([-\d.e+]+)\)\s*scale\(([-\d.e+]+)\)/.exec(gt);
    if (mt) t = { x: +mt[1], y: +mt[2], k: +mt[3] };
  }
  // 后续缩放/平移：挂在 zoomBehavior 上（drawMap 会重建 svg 和 behavior，每次都要重挂）。
  // 注意 d3.zoom 的 "zoom" 是 behavior 级 dispatch，不是 DOM 事件，
  // 挂在 svg 元素上的监听永远收不到——必须挂 w.__zoom。
  const zb = w.__zoom;
  if (zb && typeof zb.on === "function") {
    zb.on("zoom.ed", (ev: any) => {
      const tr = ev?.transform;
      if (!tr) return;
      t = { x: tr.x, y: tr.y, k: tr.k };
      rebuild();
    });
  }
  rebuild();
}

// ---------------------------------------------------------------- 坐标换算

/** 取当前地图投影变换。 */
function proj(): any {
  return (window as any).__proj;
}

/** 屏幕坐标 → 经纬度（WGS-84，与数据同口径） */
function screenToLonLat(sx: number, sy: number): [number, number] {
  const p = proj();
  const mx = (sx - t.x) / t.k;
  const my = (sy - t.y) / t.k;
  return [p.xScale.invert(mx), p.yScale.invert(my)];
}

/** 经纬度换算成屏幕像素坐标。 */
function lonLatToScreen(lon: number, lat: number): [number, number] {
  const p = proj();
  return [t.x + t.k * p.xScale(lon), t.y + t.k * p.yScale(lat)];
}

/** 屏幕位移 → 经纬度位移（同一点的线性投影） */
function screenDeltaToLonLat(dx: number, dy: number): [number, number] {
  const p = proj();
  const [lon0, lat0] = screenToLonLat(0, 0);
  const [lon1, lat1] = screenToLonLat(dx, dy);
  void p;
  return [lon1 - lon0, lat1 - lat0];
}

// ---------------------------------------------------------------- 手柄构建

/** 取线路颜色；缺失时回落到默认色。 */
function lineColor(lineId: string): string {
  return store.data?.lines?.[lineId]?.color || "#888";
}

/** 清空 SVG 分组的子节点。 */
function clearChildren(g: SVGGElement) {
  while (g.firstChild) g.removeChild(g.firstChild);
}

/** 重建覆盖层中的全部编辑元素。 */
export function rebuild() {
  if (!initialized || !store.data) return;
  if (!proj()) return;
  rebuildStations();
  rebuildPlatforms();
  rebuildSpecial();
}

/** 返回当前选中的站点名。 */
function selName(): string | null {
  if (store.sel?.kind === "station") return store.sel.name;
  if (store.sel?.kind === "platform") return store.sel.name;
  return null;
}

/** 重建站点拖拽手柄。 */
function rebuildStations() {
  clearChildren(gStations);
  const sd = (window as any).__stationData || [];
  for (const d of sd) {
    if (typeof d.x !== "number") continue;
    const [sx, sy] = [t.x + t.k * d.x, t.y + t.k * d.y];
    if (sx < -30 || sy < -30 || sx > innerWidth + 30 || sy > innerHeight + 30) continue;
    const c = mk("circle");
    c.setAttribute("class", "ed-handle");
    c.setAttribute("cx", sx); c.setAttribute("cy", sy);
    c.setAttribute("r", 7);
    c.setAttribute("fill", "rgba(255,255,255,0.01)");
    const sel = selName() === d.name;
    c.setAttribute("stroke", sel ? "#12B7F5" : "rgba(90,100,110,0.55)");
    c.setAttribute("stroke-width", sel ? 2.5 : 1.2);
    c.addEventListener("pointerdown", (e: PointerEvent) => startStationDrag(e, d.name, c));
    gStations.appendChild(c);
  }
}

/** 重建分线站台拖拽手柄。 */
function rebuildPlatforms() {
  clearChildren(gPlat);
  if (!store.data) return;
  const showAll = store.showPlatHandles;
  for (const s of store.data.stations) {
    for (const l of s.lines || []) {
      const pc = l.platform_coord;
      if (!pc) continue;
      const selected =
        (store.sel?.kind === "platform" && store.sel.name === s.name && store.sel.lineId === l.id) ||
        (store.sel?.kind === "station" && store.sel.name === s.name);
      if (!showAll && !selected) continue;
      const [sx, sy] = lonLatToScreen(pc.lon, pc.lat);
      const r = mk("rect");
      r.setAttribute("class", "ed-handle");
      r.setAttribute("x", sx - 5); r.setAttribute("y", sy - 5);
      r.setAttribute("width", 10); r.setAttribute("height", 10);
      r.setAttribute("rx", 2);
      r.setAttribute("fill", lineColor(l.id));
      r.setAttribute("stroke", selected ? "#12B7F5" : "#fff");
      r.setAttribute("stroke-width", selected ? 2.5 : 1.5);
      r.addEventListener("pointerdown", (e: PointerEvent) =>
        startPlatformDrag(e, s.name, l.id, pc, r));
      gPlat.appendChild(r);
    }
  }
}

/** 选中线路的关键点（菱形+导引虚线）与切线（橙色箭头） */
function rebuildSpecial() {
  clearChildren(gSpecial);
  const sel = store.sel;
  if (!sel) return;
  const lineId = (sel as any).lineId;
  if (!lineId) return;
  const line = store.data?.lines?.[lineId];
  if (!line) return;
  const sm = stationDict();
  // 三层绘制保证抓取优先级：命中线(底) → 切线箭头 → 关键点菱形(顶)
  line.direction.forEach((dir: any, dirIdx: number) => {
    buildPathHit(lineId, dirIdx);
  });
  line.direction.forEach((dir: any, dirIdx: number) => {
    // —— 切线箭头先画（在菱形下层），线杆不拦截鼠标，只有箭头头部可抓
    const ov = dir.tangents || {};
    (dir.station || []).forEach((stEntry: any) => {
      const name = stEntry.name;
      const st = sm[name];
      if (!st || typeof st.lon !== "number") return;
      const [dLon, dLat] = ov[name] || defaultTangent(dir, name, sm);
      const [x0, y0] = lonLatToScreen(st.lon, st.lat);
      const [x1, y1] = lonLatToScreen(st.lon + dLon, st.lat + dLat);
      let dx = x1 - x0, dy = y1 - y0;
      const len = Math.hypot(dx, dy) || 1;
      const sc = Math.max(30, Math.min(80, len)) / len;
      dx *= sc; dy *= sc;
      const g = mk("g");
      g.setAttribute("class", "ed-handle");
      g.setAttribute("opacity", ov[name] ? "1" : "0.55"); // 默认箭头半透明提示可拖
      const ln = mk("line");
      ln.setAttribute("x1", x0); ln.setAttribute("y1", y0);
      ln.setAttribute("x2", x0 + dx); ln.setAttribute("y2", y0 + dy);
      ln.setAttribute("stroke", "#E6A23C");
      ln.setAttribute("stroke-width", 2.5);
      ln.setAttribute("stroke-linecap", "round");
      ln.style.pointerEvents = "none"; // 线杆不参与命中，避免抢走菱形/路径的点击
      const hd = mk("polygon");
      const ax = x0 + dx, ay = y0 + dy;
      const ul = Math.hypot(dx, dy) || 1;
      const ux = dx / ul, uy = dy / ul;
      const px = -uy, py = ux;
      hd.setAttribute("points",
        `${ax},${ay} ${ax - 10 * ux + 5 * px},${ay - 10 * uy + 5 * py} ${ax - 10 * ux - 5 * px},${ay - 10 * uy - 5 * py}`);
      hd.setAttribute("fill", "#E6A23C");
      g.append(ln, hd);
      g.addEventListener("pointerdown", (e: PointerEvent) => {
        e.stopPropagation(); e.preventDefault();
        drag = { kind: "tangent", lineId, dirIdx, name,
          startX: e.clientX, startY: e.clientY, moved: false,
          origLon: 0, origLat: 0 };
        store.sel = { kind: "tangent", lineId, dirIdx, name };
      });
      gSpecial.appendChild(g);
    });
  });
  line.direction.forEach((dir: any, dirIdx: number) => {
    // —— 关键点（最上层，保证可抓取）
    (dir.waypoints || []).forEach((wp: any, wpIdx: number) => {
      const pts: [number, number][] = wp.points || [];
      const afterIdx = (dir.station || []).findIndex((s: any) => s.name === wp.after);
      const anchorLL = afterIdx >= 0 ? [sm[wp.after]?.lon, sm[wp.after]?.lat] : null;
      const nxt = afterIdx >= 0 ? dir.station[afterIdx + 1] : null;
      const nxtLL = nxt ? [sm[nxt.name]?.lon, sm[nxt.name]?.lat] : null;
      const pathPts: [number, number][] = [];
      if (anchorLL && anchorLL[0] != null) pathPts.push(anchorLL as [number, number]);
      pts.forEach((p) => pathPts.push(p));
      if (nxtLL && nxtLL[0] != null) pathPts.push(nxtLL as [number, number]);
      if (pathPts.length >= 2) {
        const pl = mk("polyline");
        pl.setAttribute("points", pathPts.map((p) => lonLatToScreen(p[0], p[1]).join(",")).join(" "));
        pl.setAttribute("fill", "none");
        pl.setAttribute("stroke", lineColor(lineId));
        pl.setAttribute("stroke-width", 1.2);
        pl.setAttribute("stroke-dasharray", "4,3");
        pl.setAttribute("opacity", 0.8);
        pl.style.pointerEvents = "none"; // 导引线不参与命中
        gSpecial.appendChild(pl);
      }
      pts.forEach((pt: [number, number], ptIdx: number) => {
        const [sx, sy] = lonLatToScreen(pt[0], pt[1]);
        const isSel = sel.kind === "waypoint" &&
          (sel as any).dirIdx === dirIdx && (sel as any).wpIdx === wpIdx && (sel as any).ptIdx === ptIdx;
        const d = mk("rect");
        d.setAttribute("class", "ed-handle");
        const s = 9;
        d.setAttribute("x", sx - s / 2); d.setAttribute("y", sy - s / 2);
        d.setAttribute("width", s); d.setAttribute("height", s);
        d.setAttribute("transform", `rotate(45 ${sx} ${sy})`);
        d.setAttribute("fill", lineColor(lineId));
        d.setAttribute("stroke", isSel ? "#12B7F5" : "#fff");
        d.setAttribute("stroke-width", isSel ? 2.5 : 1.5);
        d.addEventListener("pointerdown", (e: PointerEvent) => {
          e.stopPropagation(); e.preventDefault();
          drag = { kind: "waypoint", lineId, dirIdx, wpIdx, ptIdx, el: d,
            startX: e.clientX, startY: e.clientY, moved: false,
            origLon: pt[0], origLat: pt[1] };
          if (sel.kind === "waypoint") store.sel = sel;
        });
        gSpecial.appendChild(d);
      });
    });
  });
}

/** 按站名建立站点对象索引。 */
function stationDict(): Record<string, any> {
  const m: Record<string, any> = {};
  for (const s of store.data?.stations || []) m[s.name] = s;
  return m;
}

/** 无显式切线时的默认切线方向：取路径几何方向（前邻→后邻） */
function defaultTangent(dir: any, name: string, sm: Record<string, any>): [number, number] {
  const sts: string[] = (dir.station || []).map((s: any) => s.name);
  const i = sts.indexOf(name);
  const self = sm[name];
  const prev = i > 0 ? sm[sts[i - 1]] : null;
  const next = i >= 0 && i + 1 < sts.length ? sm[sts[i + 1]] : null;
  if (prev && next && typeof prev.lon === "number" && typeof next.lon === "number") {
    return [next.lon - prev.lon, next.lat - prev.lat];
  }
  if (next && typeof next.lon === "number" && self) return [next.lon - self.lon, next.lat - self.lat];
  if (prev && self && typeof prev.lon === "number") return [self.lon - prev.lon, self.lat - prev.lat];
  return [0.002, 0];
}

// ---------------------------------------------------------------- 路径点击 → 临时控制点

/** 拖拽过程中临时控制点的中间状态。 */
interface TempWp {
  lineId: string; dirIdx: number; after: string;
  lon: number; lat: number; el: SVGRectElement;
}
let tempWp: TempWp | null = null;

/** 方向的锚点序列（站 + 其后的关键点），用于路径命中与插入定位 */
function dirAnchors(lineId: string, dirIdx: number) {
  const dir = store.data?.lines?.[lineId]?.direction?.[dirIdx];
  if (!dir) return [];
  const sm = stationDict();
  const anchors: Array<{ type: "station" | "wp"; name?: string; after?: string; lon: number; lat: number }> = [];
  for (const st of dir.station || []) {
    const s = sm[st.name];
    if (s && typeof s.lon === "number") anchors.push({ type: "station", name: st.name, lon: s.lon, lat: s.lat });
    for (const wp of dir.waypoints || []) {
      if (wp.after !== st.name) continue;
      for (const p of wp.points || []) {
        if (typeof p[0] === "number") anchors.push({ type: "wp", after: st.name, lon: p[0], lat: p[1] });
      }
    }
  }
  return anchors;
}

/** 命中路径： invis 宽描边折线，点击即在最近段上生成临时控制点 */
function buildPathHit(lineId: string, dirIdx: number) {
  const anchors = dirAnchors(lineId, dirIdx);
  if (anchors.length < 2) return;
  const pts = anchors.map((a) => lonLatToScreen(a.lon, a.lat));
  const pl = mk("polyline");
  pl.setAttribute("class", "ed-handle");
  pl.setAttribute("points", pts.map((p) => p.join(",")).join(" "));
  pl.setAttribute("fill", "none");
  pl.setAttribute("stroke", "transparent");
  pl.setAttribute("stroke-width", "18");
  pl.style.pointerEvents = "stroke";
  pl.style.cursor = "crosshair";
  pl.addEventListener("pointerdown", (e: PointerEvent) => {
    e.stopPropagation();
    e.preventDefault();
    // 最近段 + 段上的投影点
    let bestD = Infinity, bestAfter = "", bestX = 0, bestY = 0;
    for (let i = 0; i + 1 < anchors.length; i++) {
      const [ax, ay] = pts[i], [bx, by] = pts[i + 1];
      const vx = bx - ax, vy = by - ay;
      const len2 = vx * vx + vy * vy || 1;
      let tt = ((e.clientX - ax) * vx + (e.clientY - ay) * vy) / len2;
      tt = Math.max(0, Math.min(1, tt));
      const px = ax + tt * vx, py = ay + tt * vy;
      const d = Math.hypot(e.clientX - px, e.clientY - py);
      if (d < bestD) {
        bestD = d;
        bestAfter = anchors[i].type === "station" ? anchors[i].name! : anchors[i].after!;
        bestX = px; bestY = py;
      }
    }
    if (!bestAfter) return;
    const [lon, lat] = screenToLonLat(bestX, bestY);
    const el = mk("rect");
    el.setAttribute("class", "ed-handle");
    const s = 11;
    el.setAttribute("x", bestX - s / 2); el.setAttribute("y", bestY - s / 2);
    el.setAttribute("width", s); el.setAttribute("height", s);
    el.setAttribute("transform", `rotate(45 ${bestX} ${bestY})`);
    el.setAttribute("fill", "#12B7F5");
    el.setAttribute("stroke", "#fff");
    el.setAttribute("stroke-width", 2);
    gSpecial.appendChild(el);
    tempWp = { lineId, dirIdx, after: bestAfter, lon, lat, el };
    drag = {
      kind: "temp-wp",
      startX: e.clientX, startY: e.clientY, moved: false,
      origLon: lon, origLat: lat,
    };
    showToast(`松手后在「${bestAfter}」之后插入控制点（Esc 取消）`);
  });
  gSpecial.appendChild(pl);
}

/** 把拖拽产生的临时控制点写入数据。 */
function commitTempWp() {
  const tw = tempWp;
  tempWp = null;
  if (!tw) return;
  tw.el.remove();
  addWaypointPoint(tw.lineId, tw.dirIdx, tw.after, tw.lon, tw.lat);
  showToast(`已在「${tw.after}」之后添加控制点（对向自动镜像）`);
}

/** 取消临时控制点，恢复原有几何。 */
function cancelTempWp() {
  if (!tempWp) return;
  tempWp.el.remove();
  tempWp = null;
  drag = null;
}

// ---------------------------------------------------------------- 拖拽引擎

/** 开始站点拖拽，记录初始状态。 */
function startStationDrag(e: PointerEvent, name: string, el: SVGCircleElement) {
  e.stopPropagation(); e.preventDefault();
  const st = stationDict()[name];
  if (!st) return;
  if (store.pick?.kind === "segment") { handleSegmentPick(name); return; }
  drag = { kind: "station", name, el,
    startX: e.clientX, startY: e.clientY, moved: false,
    origLon: st.lon, origLat: st.lat };
}

/** 开始分线站台拖拽，记录初始状态。 */
function startPlatformDrag(e: PointerEvent, name: string, lineId: string, pc: any, el: SVGRectElement) {
  e.stopPropagation(); e.preventDefault();
  drag = { kind: "platform", name, lineId, el,
    startX: e.clientX, startY: e.clientY, moved: false,
    origLon: pc.lon, origLat: pc.lat };
}

/** 指针移动时更新拖拽预览。 */
function onPointerMove(e: PointerEvent) {
  if (!drag) return;
  const dx = e.clientX - drag.startX;
  const dy = e.clientY - drag.startY;
  if (!drag.moved && Math.abs(dx) + Math.abs(dy) > 3) drag.moved = true;
  if (!drag.moved) return;
  const [dLon, dLat] = screenDeltaToLonLat(dx, dy);
  if (drag.kind === "station") {
    drag.el.setAttribute("cx", String(e.clientX));
    drag.el.setAttribute("cy", String(e.clientY));
    setStationCoord(drag.name, drag.origLon + dLon, drag.origLat + dLat, true);
  } else if (drag.kind === "platform") {
    drag.el.setAttribute("x", String(e.clientX - 5));
    drag.el.setAttribute("y", String(e.clientY - 5));
    setPlatformCoord(drag.name, drag.lineId, { lon: drag.origLon + dLon, lat: drag.origLat + dLat }, true);
  } else if (drag.kind === "waypoint") {
    drag.el.setAttribute("x", String(e.clientX - 4.5));
    drag.el.setAttribute("y", String(e.clientY - 4.5));
    // 菱形用 rotate(45 cx cy) 定位，旋转中心必须跟随，否则拖动时视觉上偏离光标
    drag.el.setAttribute("transform", `rotate(45 ${e.clientX} ${e.clientY})`);
    setWaypointPoint(drag.lineId, drag.dirIdx, drag.wpIdx, drag.ptIdx,
      drag.origLon + dLon, drag.origLat + dLat, true);
  } else if (drag.kind === "tangent") {
    const st = stationDict()[drag.name];
    if (!st) return;
    const [lon, lat] = screenToLonLat(e.clientX, e.clientY);
    setTangent(drag.lineId, drag.dirIdx, drag.name, lon - st.lon, lat - st.lat, true);
    rebuildSpecial();
  } else if (drag.kind === "temp-wp") {
    if (!tempWp) return;
    const [lon, lat] = screenToLonLat(e.clientX, e.clientY);
    tempWp.lon = lon; tempWp.lat = lat;
    const s = 11;
    tempWp.el.setAttribute("x", String(e.clientX - s / 2));
    tempWp.el.setAttribute("y", String(e.clientY - s / 2));
    tempWp.el.setAttribute("transform", `rotate(45 ${e.clientX} ${e.clientY})`);
  }
}

/** 指针抬起时提交或取消拖拽。 */
function onPointerUp(e: PointerEvent) {
  if (!drag) { handleEmptyClick(e); return; }
  const d = drag;
  drag = null;
  if (d.kind === "temp-wp") {
    // 点击或拖动后松手都提交（位置即松手位置）
    commitTempWp();
    return;
  }
  if (d.moved) {
    touch();
    refreshNow(); // 重绘曲线（afterDraw 会重建手柄）
    return;
  }
  // 未移动 = 点击选中
  if (d.kind === "station") {
    if (store.pick?.kind === "segment") return; // 拾取在 down 时已路由
    store.sel = { kind: "station", name: d.name };
  } else if (d.kind === "platform") {
    store.sel = { kind: "platform", name: d.name, lineId: d.lineId };
  } else if (d.kind === "waypoint") {
    store.sel = { kind: "waypoint", lineId: d.lineId, dirIdx: d.dirIdx, wpIdx: d.wpIdx, ptIdx: d.ptIdx };
  }
  rebuild();
}

// ---------------------------------------------------------------- 拾取模式

/** 处理用户在地图上点选区间起终点的操作。 */
function handleSegmentPick(name: string) {
  const pick = store.pick!;
  if (pick.kind !== "segment") return;
  if (!pick.from) {
    pick.from = name;
    showToast(`已选起点「${name}」，请点相邻的终点站`);
    rebuild();
  } else if (pick.from !== name) {
    finishSegmentPick(pick.lineId, pick.dirIdx, pick.from, name, pick.segType);
    store.pick = null;
    rebuild();
  }
}

/** 完成区间点选并把分段类型写回数据。 */
function finishSegmentPick(lineId: string, dirIdx: number, from: string, to: string, segType: string) {
  const dir = store.data?.lines?.[lineId]?.direction?.[dirIdx];
  if (!dir) return;
  const names = dir.station.map((s: any) => s.name);
  const i0 = names.indexOf(from), i1 = names.indexOf(to);
  if (i0 < 0 || i1 < 0 || Math.abs(i1 - i0) !== 1) {
    showToast(`「${from}」与「${to}」在该方向不相邻`);
    return;
  }
  const a = i0 < i1 ? from : to;
  const b = i0 < i1 ? to : from;
  addSegment(lineId, dirIdx, a, b, segType);
  showToast(`已添加 ${segType === "elevated" ? "高架" : segType === "ground" ? "地面" : segType} 区间 ${a} ↔ ${b}`);
}

/** 空白处点击：wp-add 拾取模式下添加关键点 */
function handleEmptyClick(e: PointerEvent) {
  if (!store.pick || store.pick.kind !== "wp-add") return;
  const target = e.target as HTMLElement;
  if (target.closest("#app") || target.closest("button, input, select")) return;
  const [lon, lat] = screenToLonLat(e.clientX, e.clientY);
  addWaypointPoint(store.pick.lineId, store.pick.dirIdx, store.pick.after, lon, lat);
  showToast("已加一个关键点（可继续点击添加，Esc 结束）");
  rebuild();
}
