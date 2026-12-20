// ============================================================
//  历史线网功能已移除：以下占位变量只为兼容地图渲染里残留的
//  historyMode 分支（恒 false，永不进入），避免删除 history.js 后 ReferenceError。
//  历史行程（用户坐车记录）不在此列，仍然保留。
// ============================================================
let historyBase = null, historyCfg = null, historyMode = false;
let historyCanonCache = null, historyDates = [], historyIndex = -1;
let historyFrameStations = null;
let historyStatusMap = new Map(), historyDisplayMap = new Map();
function historyStationColor() { return null; }
function historyFocusStation() {}
function historyUpdateEntry() {}

// ============================================================
//  关掉浏览器默认的长按行为
// ============================================================
// 长按 <button>（＋ / − / 底图）或底图 <image> 时，Chromium 默认会进入
// 「文字选择 / 元素拖拽」这套原生手势：btn 的文字会被拎起来「拖到浏览器」，
// 瓦片也一样。CSS 的 user-select / -webkit-user-drag 已经关了一遍，
// 这里在事件层再兜一道，防止个别 WebView 版本仍按默认行为处理。
['contextmenu', 'dragstart', 'selectstart'].forEach(type => {
    document.addEventListener(type, e => e.preventDefault(), { passive: false });
});

// ============================================================
//  工具函数（排序 & 亮度）
// ============================================================
function extractPrefix(name) {
    const match = name.match(/^\D*/);
    return match ? match[0] : '';
}

function extractLineNumber(name) {
    const match = name.match(/\d+/);
    return match ? parseInt(match[0], 10) : -1;
}

function compareLineName(nameA, nameB) {
    const prefixA = extractPrefix(nameA);
    const prefixB = extractPrefix(nameB);
    const emptyA = prefixA === '';
    const emptyB = prefixB === '';
    if (emptyA !== emptyB) {
        return emptyA ? -1 : 1;
    }
    if (prefixA !== prefixB) {
        return prefixA.localeCompare(prefixB);
    }
    const numA = extractLineNumber(nameA);
    const numB = extractLineNumber(nameB);
    if (numA !== numB) {
        return numA - numB;
    }
    return nameA.localeCompare(nameB);
}

function getContrastTextColor(hexColor) {
    let r, g, b;
    if (hexColor.startsWith('#')) {
        let c = hexColor.substring(1);
        if (c.length === 3) {
            c = c[0] + c[0] + c[1] + c[1] + c[2] + c[2];
        }
        r = parseInt(c.substring(0, 2), 16);
        g = parseInt(c.substring(2, 4), 16);
        b = parseInt(c.substring(4, 6), 16);
    } else {
        return '#000';
    }
    const luminance = 0.299 * r + 0.587 * g + 0.114 * b;
    return luminance > 160 ? '#000' : '#fff';
}

// ============================================================
//  平滑曲线（Catmull-Rom 样条）
// ============================================================
function generateSmoothPoints(points, closed, segmentsPerSegment) {
    // 对每个原始折点补齐邻接控制点，再按 Catmull-Rom 公式插值生成平滑折线。
    if (!points || points.length < 2) return points.slice();
    const pts = points.map(p => (Array.isArray(p) ? { x: p[0], y: p[1] } : p));
    if (pts.length === 2) {
        return pts.map(p => [p.x, p.y]);
    }
    let workPts = pts.slice();
    if (closed) {
        const first = workPts[0];
        const last = workPts[workPts.length - 1];
        if (first.x !== last.x || first.y !== last.y) {
            workPts.push(first);
        }
    }
    if (workPts.length < 4) {
        return workPts.map(p => [p.x, p.y]);
    }
    let expanded = [];
    if (closed) {
        const n = workPts.length;
        expanded.push(workPts[n - 1]);
        expanded.push(...workPts);
        expanded.push(workPts[0]);
    } else {
        const first = workPts[0];
        const second = workPts[1];
        const last = workPts[workPts.length - 1];
        const prevLast = workPts[workPts.length - 2];
        expanded.push({
            x: first.x - (second.x - first.x),
            y: first.y - (second.y - first.y)
        });
        expanded.push(...workPts);
        expanded.push({
            x: last.x + (last.x - prevLast.x),
            y: last.y + (last.y - prevLast.y)
        });
    }
    const result = [];
    const seg = segmentsPerSegment || 10;
    for (let i = 0; i < expanded.length - 3; i++) {
        const p0 = expanded[i];
        const p1 = expanded[i + 1];
        const p2 = expanded[i + 2];
        const p3 = expanded[i + 3];
        for (let j = 0; j < seg; j++) {
            const t = j / seg;
            const t2 = t * t;
            const t3 = t2 * t;
            const x = 0.5 * ((2 * p1.x) +
                (-p0.x + p2.x) * t +
                (2 * p0.x - 5 * p1.x + 4 * p2.x - p3.x) * t2 +
                (-p0.x + 3 * p1.x - 3 * p2.x + p3.x) * t3);
            const y = 0.5 * ((2 * p1.y) +
                (-p0.y + p2.y) * t +
                (2 * p0.y - 5 * p1.y + 4 * p2.y - p3.y) * t2 +
                (-p0.y + 3 * p1.y - 3 * p2.y + p3.y) * t3);
            result.push([x, y]);
        }
    }
    return result;
}

/**
 * 方向内每个站点的切向量（Catmull-Rom 口径）：
 *   内部站 m = (后站 - 前站) / 2；端点用弦向量（与 generateSmoothPoints 的
 *   镜像虚点展开结果一致）；环线按环形取邻站。
 */
function directionTangents(pts, isLoop) {
    const n = pts.length;
    const m = new Array(n);
    if (n < 2) return m;
    if (n === 2) {
        const vx = pts[1].x - pts[0].x, vy = pts[1].y - pts[0].y;
        m[0] = { x: vx, y: vy };
        m[1] = { x: vx, y: vy };
        return m;
    }
    const at = i => isLoop ? pts[(i + n) % n] : pts[Math.max(0, Math.min(n - 1, i))];
    for (let i = 0; i < n; i++) {
        const prev = at(i - 1), next = at(i + 1);
        m[i] = { x: (next.x - prev.x) / 2, y: (next.y - prev.y) / 2 };
    }
    if (!isLoop) {
        m[0] = { x: pts[1].x - pts[0].x, y: pts[1].y - pts[0].y };
        m[n - 1] = { x: pts[n - 1].x - pts[n - 2].x, y: pts[n - 1].y - pts[n - 2].y };
    }
    // 切向量收一半：短区间 + 大转角时，整弦长的切向量会把曲线甩出一个回头弯
    // （亦庄 T1 屈庄—老观里 那种小环）。收一半后仍平滑，但不会过冲。
    for (let i = 0; i < n; i++) {
        m[i] = { x: m[i].x * 0.55, y: m[i].y * 0.55 };
    }
    return m;
}

/**
 * 三次 Hermite 插值：段曲线由两端点 + 两端切向量完全决定。
 * 这样「同一条站对」只要切向量相同，任何方向画出来都逐点重合。
 */
function hermiteSample(A, B, ma, mb, seg) {
    const out = [];
    for (let j = 0; j <= seg; j++) {
        const t = j / seg, t2 = t * t, t3 = t2 * t;
        const h00 = 2 * t3 - 3 * t2 + 1;
        const h10 = t3 - 2 * t2 + t;
        const h01 = -2 * t3 + 3 * t2;
        const h11 = t3 - t2;
        out.push([
            h00 * A.x + h10 * ma.x + h01 * B.x + h11 * mb.x,
            h00 * A.y + h10 * ma.y + h01 * B.y + h11 * mb.y
        ]);
    }
    return out;
}

/**
 * 绘图模式字符串。线级轨道图（geometry 对象）本身不是绘图模式，只认它的
 * polyline 标志；老口径 geometry: "polyline" 字符串原样返回。
 */
function geometryModeOf(dir, lineInfo) {
    const g = dir.geometry || (lineInfo && lineInfo.geometry);
    if (typeof g === 'string') return g;
    if (g && typeof g === 'object' && g.polyline) return 'polyline';
    return '';
}

/** 两个方向的站序是否互为镜像（同一条线只画一个方向的判据）。 */
function isMirrorStationSeq(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) {
        if (a[i] !== b[b.length - 1 - i]) return false;
    }
    return true;
}

/** 两点间大圆距离（km），与 tools/osm_tracks.py 的 hav_km 同口径。 */
function kmBetweenLonLat(a, b) {
    const R = 6371.0088;
    const p1 = a[1] * Math.PI / 180, p2 = b[1] * Math.PI / 180;
    const dp = p2 - p1;
    const dl = (b[0] - a[0]) * Math.PI / 180;
    const h = Math.sin(dp / 2) * Math.sin(dp / 2) +
        Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
    return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
}

/** 轨道顶点的累计里程（km），缓存在 track 上。 */
function trackCumKm(track) {
    if (track.__cd && track.__cd.length === track.path.length) return track.__cd;
    const cd = [0];
    for (let i = 1; i < track.path.length; i++) {
        cd.push(cd[i - 1] + kmBetweenLonLat(track.path[i - 1], track.path[i]));
    }
    track.__cd = cd;
    return cd;
}

/** 轨道上里程 km 处的经纬度（线性插值）。 */
function trackPointAtKm(track, km) {
    const pts = track.path, cd = trackCumKm(track);
    if (km <= cd[0]) return pts[0];
    if (km >= cd[cd.length - 1]) return pts[pts.length - 1];
    let lo = 0, hi = cd.length - 1;
    while (hi - lo > 1) {
        const mid = (lo + hi) >> 1;
        if (cd[mid] <= km) lo = mid; else hi = mid;
    }
    const seg = cd[hi] - cd[lo];
    const t = seg > 0 ? (km - cd[lo]) / seg : 0;
    return [pts[lo][0] + (pts[hi][0] - pts[lo][0]) * t,
            pts[lo][1] + (pts[hi][1] - pts[lo][1]) * t];
}

/**
 * 按 spans 的里程区间裁剪轨道：[fromKm, toKm]（可反序）。
 * 返回 [[lon,lat], ...]，顺序与 from→to 一致（反序时整体反转）。
 *
 * 环线的轨道是一条首尾相接的链，站对可能正好跨在链的接缝上（10 号线
 * 「首经贸→丰台站」、2 号线「车公庄→西直门」）。这时两点的里程差接近整条
 * 轨道长度，直接切会绕整圈——按「短边」拆成两段接起来。
 *
 * 轨道几何已经在 tools/osm_tracks.py 里做过 Chaikin 平滑，这里**不再套曲线**，
 * 直接沿线取点，避免二次平滑把真实线位甩出凸包。
 */
function trackSlicePoints(track, fromKm, toKm, isLoop) {
    const cd = trackCumKm(track);
    const total = cd[cd.length - 1];
    const d = toKm - fromKm;
    // 只有环线才存在「首尾接缝」；非环线上长区间（大兴新城→大兴机场 25 km >
    // 半条线 19 km）是正常的长段，按短边绕会画出「绕回起点再跳过去」的假线。
    if (isLoop && d > total / 2) {
        // 短边走反方向：from→0，再从末端→to
        const a = sliceLinear(track, fromKm, 0);
        const b = sliceLinear(track, total, toKm);
        return a.concat(b.slice(1));
    }
    if (isLoop && -d > total / 2) {
        // 短边顺着走到末端，再从 0→to
        const a = sliceLinear(track, fromKm, total);
        const b = sliceLinear(track, 0, toKm);
        return a.concat(b.slice(1));
    }
    return sliceLinear(track, fromKm, toKm);
}

function sliceLinear(track, fromKm, toKm) {
    const pts = track.path, cd = trackCumKm(track);
    const rev = toKm < fromKm;
    const lo = Math.min(fromKm, toKm), hi = Math.max(fromKm, toKm);
    const out = [trackPointAtKm(track, lo)];
    for (let i = 0; i < pts.length; i++) {
        if (cd[i] > lo && cd[i] < hi) out.push(pts[i]);
    }
    out.push(trackPointAtKm(track, hi));
    if (rev) out.reverse();
    return out;
}

// ============================================================
//  全局状态
// ============================================================
// ============================================================
//  尺寸体系（DPI + 缩放决定一切屏幕尺寸）
// ============================================================
// 坐标系已经把经纬度投影成「初始视角下的屏幕 CSS px」，所以初始适配
// 的缩放系数 kFit 恒等于 1——它就是缩放基准：relK(k) = k / kFit。
// 组内 attr 会被 d3.zoom 的 transform 再乘一次 k，因此任何「目标屏幕
// CSS px 尺寸」都要除回 k；再按 DPR 对齐物理像素取整，避免文字发虚。
let metroData = null;
const DPR = () => window.devicePixelRatio || 1;
let kFit = 1;   // 初始适配缩放系数（预投影坐标系下恒为 1，显式命名以固定口径）

/** 目标屏幕 CSS px -> 组内 attr（含 DPR 物理像素对齐）。 */
function pxAttr(screenPx, k) {
    const dpr = DPR();
    return Math.round(screenPx * dpr) / dpr / (k || 1);
}

/** 相对初始视角的缩放倍率。 */
function relK(k) {
    return Math.max(1e-6, (k || 1) / kFit);
}

// 站名：总览基准 10 CSS px，随缩放次线性增长（^0.6），限制在 6~16；
// 历史模式稀疏档位再放大（封顶 18，密集档不放大）。
const LABEL_BASE_CSS = 10;
function labelScreenPx(k) {
    const px = Math.min(16, Math.max(6, LABEL_BASE_CSS * Math.pow(relK(k), 0.6)));
    return Math.min(18, px * historyLabelScale());
}

// 只有值真的变了才写 DOM。
// 缩放时每帧都会给 1500 个站圆、1500 个站名、上百条线路重设一遍属性，
// 而 pxAttr 取整后大部分值其实没变——无谓的 setAttribute 会触发样式重算，
// 是低端机上缩放卡顿的主要来源。
const __attrCache = new WeakMap();
function attrIfChanged(selection, name, compute) {
    const fn = (typeof compute === "function") ? compute : () => compute;
    selection.each(function (d, i) {
        const v = fn(d, i);
        let cache = __attrCache.get(this);
        if (!cache) { cache = {}; __attrCache.set(this, cache); }
        if (cache[name] === v) return;
        cache[name] = v;
        this.setAttribute(name, v);
    });
}

// 站点圆：总览 2.8 px，随缩放平方根增长，限制 1.5~4.5。
function stationRadiusScreenPx(k) {
    return Math.min(4.5, Math.max(1.5, 2.8 * Math.sqrt(relK(k))));
}

/**
 * 单个站的实际半径：再压一道「最近邻站距的 40%」。
 * 中心城区站距小，圆会连成色带；郊区站距大，一律走原值。
 */
function stationRadiusOf(d, k) {
    const base = stationRadiusScreenPx(k);
    const r = (!d || !d.nn || !isFinite(d.nn))
        ? base
        : Math.max(1.1, Math.min(base, d.nn * k * 0.4));
    return r;
}

// 线路描边：总览 2.2 px，随缩放平方根增长，限制 1.6~4；历史模式加粗。
function lineStrokeScreenPx(k) {
    const px = Math.min(4, Math.max(1.6, 2.2 * Math.sqrt(relK(k))));
    return historyMode ? px * 2.4 : px;
}

// 叠加层（高架/地面胶囊、独立计费轨道）宽度一律取「主线的倍数」，并随缩放实时重算。
// 以前是写死的用户单位 1.55 / 0.7：主线按屏幕 px 反算 stroke-width，放大到 k≈6 时
// 主线只有 4px、胶囊却变成 10px，整条高架糊成一条半透明色带，端点圆头也放大成一串圆点。
// 倍数与 LineMapView 的 10.5/8、5/8、9/8、4/8 对齐，保证两套渲染一致。
const ELEV_CASING_RATIO = 1.31, ELEV_CORE_RATIO = 0.63;
const FARE_CASING_RATIO = 1.13, FARE_CORE_RATIO = 0.5;

/** 按当前缩放刷新叠加层宽度：与主线同源（同缩放系数、同高亮收缩）。 */
// 叠加层选择集缓存：每帧都 selectAll 一次要走 Sizzle 选择器 + 遍历，
// 而叠加层只在 drawMap 里建一次，缓存下来直接用。
let ovSelections = null;
function overlaySelections() {
    if (ovSelections && ovSelections.pathGroup === pathGroup) return ovSelections;
    const pick = cls => pathGroup.selectAll("." + cls);
    ovSelections = {
        pathGroup: pathGroup,
        elevCasing: pick("ov-elev-casing"),
        elevCore: pick("ov-elev-core"),
        fareCasing: pick("ov-fare-casing"),
        fareCore: pick("ov-fare-core")
    };
    return ovSelections;
}

function refreshOverlayWidths(scaledWidth, isHighlight, dimFactor, highlightFactor, groupKey) {
    const base = d => {
        if (!isHighlight) return scaledWidth;
        return (d && d.groupKey === groupKey) ? scaledWidth * highlightFactor
                                              : scaledWidth * dimFactor;
    };
    const sel = overlaySelections();
    attrIfChanged(sel.elevCasing, "stroke-width", d => base(d) * ELEV_CASING_RATIO);
    attrIfChanged(sel.elevCore, "stroke-width", d => base(d) * ELEV_CORE_RATIO);
    attrIfChanged(sel.fareCasing, "stroke-width", d => base(d) * FARE_CASING_RATIO);
    attrIfChanged(sel.fareCore, "stroke-width", d => base(d) * FARE_CORE_RATIO);
}

/**
 * 站名避让：把互相压字的站名整条藏掉（换乘站优先保留）。
 *
 * 普通/历史模式都跑：字号改为 DPI+缩放体系后总览可读，密集线网必然叠字。
 * 用 getBBox 的局部坐标——所有标签同一字号、同一缩放，局部坐标的重叠
 * 关系等价于屏幕上的重叠关系，不用再乘一次 k。字号随缩放变化后避让
 * 结果有滞后，但 attr 字号随 k 缩小时只会更松，不会更挤。
 */
function declutterLabels() {
    if (!stationLabels) return;
    // 先把上一轮藏掉的标签放出来再测量，否则 display:none 的元素 getBBox 为 0，
    // 会误判成「不重叠」全部重新显示。
    stationLabels.style("display", null);
    const items = [];
    stationLabels.each(function (d) {
        const box = this.getBBox();
        items.push({ el: this, box, pri: d && d.isTransfer ? 0 : 1 });
    });
    // 换乘站优先占位；同优先级按横坐标排，保证每次渲染结果一致
    items.sort((a, b) => (a.pri - b.pri) || (a.box.x - b.box.x));
    const kept = [];
    const pad = Math.max(1, labelScreenPx(currentZoomK) * 0.3 / currentZoomK);
    for (const it of items) {
        const b = it.box;
        let clash = false;
        for (const k of kept) {
            if (b.x < k.x + k.width + pad && b.x + b.width + pad > k.x &&
                b.y < k.y + k.height + pad && b.y + b.height + pad > k.y) {
                clash = true;
                break;
            }
        }
        it.el.style.display = clash ? 'none' : null;
        if (!clash) kept.push(b);
    }
}

/** 缩放停下后重算站名避让：放大后标签有空间，应该多显示一些。 */
let lastDeclutterK = 0;
let declutterTimer = null;
function scheduleDeclutter() {
    if (declutterTimer) clearTimeout(declutterTimer);
    declutterTimer = setTimeout(() => {
        declutterTimer = null;
        const k = currentZoomK || 1;
        // 缩放变化太少不重算，避免小幅拖动也跑 1500 次 getBBox
        if (lastDeclutterK && Math.abs(k - lastDeclutterK) / lastDeclutterK < 0.12) return;
        lastDeclutterK = k;
        declutterLabels();
        declutterRouteLabels();
    }, 140);
}

/** 路线站名避让：起终点优先、换乘站其次，重叠的藏掉。 */
function declutterRouteLabels() {
    if (!tempLineGroup) return;
    const labels = tempLineGroup.selectAll("text.route-label");
    if (labels.empty()) return;
    labels.style("display", null);
    const n = labels.size();
    const items = [];
    labels.each(function (d, i) {
        const box = this.getBBox();
        const pri = (i === 0 || i === n - 1) ? 0
            : (d && d.isRouteTransfer ? 1 : 2);
        items.push({ el: this, box, pri });
    });
    items.sort((a, b) => (a.pri - b.pri) || (a.box.x - b.box.x));
    const kept = [];
    const k = currentZoomK || 1;
    const pad = Math.max(0.4, labelScreenPx(k) * 0.25 / k);
    for (const it of items) {
        const b = it.box;
        let clash = false;
        for (const kp of kept) {
            if (b.x < kp.x + kp.width + pad && b.x + b.width + pad > kp.x &&
                b.y < kp.y + kp.height + pad && b.y + b.height + pad > kp.y) {
                clash = true;
                break;
            }
        }
        it.el.style.display = clash ? 'none' : null;
        if (!clash) kept.push(b);
    }
}

/** 生长动画结束后把 dash 清干净，否则以后改线型（虚线）会被这段 dash 吃掉。 */
function resetDash(node) {
    d3.select(node).attr("stroke-dasharray", null).attr("stroke-dashoffset", null);
}

/** 历史模式下站名字号的放大倍数：稀疏档位 2 倍，密集档位维持原样。 */
function historyLabelScale() {
    if (!historyMode) return 1;
    const n = stationData ? stationData.length : 0;
    if (n <= 30) return 2;
    if (n <= 90) return 1.5;
    return 1;
}
let globalBounds = null;
let currentZoomK = 1;
let currentMode = 'all'; // 'all' | 'highlight' | 'route'
let currentHighlightGroupKey = 'all';
let routeStationNames = [];
/** 与 routeStationNames 同步的 Set：路线模式下每帧都要判「这个站在不在路线上」，
 *  数组 includes 是线性扫描 × 1500 个站，换成 Set 才不拖帧。 */
let routeStationSet = new Set();

// 用于存储渲染上下文
let svg, g, pathGroup, stationGroup, tempLineGroup;
let pathElements, stationCircles, stationLabels;
let platformCircles;
let transferShapeGroup = null;
let zoomBehavior;
let stationData = [];
let rawDirections = [];
// 站对轨道索引（drawMap 每次重建）：无序站对名 -> {samples: [[x,y]...], colors: [{color, groupKey}]}
// 供路线绘制按相邻站对贴合轨道并取线路色。
let pairTrackIndex = new Map();
let lineIdToGroupKey = new Map();
let mergedLines = [];
let dirKeyToGroupKey = new Map();
let dirKeyVisible = new Set();

// 经纬度 → 地图坐标的线性投影，底图图层要复用它（这样瓦片和线网天然对齐）
let mapXScale = null;
let mapYScale = null;

// ============================================================
//  线网背景图层（水系 / 绿地 / 建筑 / 道路，非离线瓦片）
// ============================================================
let backgroundLayer = null;  // <g class="background">

/** 建图层：必须插在 g 的第一个孩子，才能压在线网下面 */
/** 线网底图：水域 / 河道 / 绿地 / 普通公路 / 高速公路。数据来自 JSON 的 background 字段（WGS-84）。
 *  视觉层级（append 顺序即由底到顶）：绿地(最底) → 建筑 → 水 → 河 → 普通公路 → 高速公路(最前)。
 *  即：道路在最前面，其次是水，最后是绿地。 */
function backgroundInit(data) {
    if (backgroundLayer) { backgroundLayer.remove(); backgroundLayer = null; }
    const bg = data && data.background;
    if (!bg || !g || !mapXScale || !mapYScale) return;
    const hasAny = (Array.isArray(bg.water) && bg.water.length)
        || (Array.isArray(bg.green) && bg.green.length)
        || (Array.isArray(bg.river) && bg.river.length)
        || (Array.isArray(bg.building) && bg.building.length)
        || (Array.isArray(bg.road) && bg.road.length)
        || (Array.isArray(bg.highway) && bg.highway.length);
    if (!hasAny) return;
    backgroundLayer = g.insert('g', ':first-child').attr('class', 'background');
    const X = lon => mapXScale(lon);
    const Y = lat => mapYScale(lat);
    const areaD = pts => 'M' + pts.map(([lon, lat]) =>
        X(lon).toFixed(1) + ',' + Y(lat).toFixed(1)).join('L') + 'Z';
    const lineD = pts => 'M' + pts.map(([lon, lat]) =>
        X(lon).toFixed(1) + ',' + Y(lat).toFixed(1)).join('L');
    if (Array.isArray(bg.green) && bg.green.length) {
        backgroundLayer.append('g').attr('class', 'bg-green')
            .selectAll('path').data(bg.green).join('path')
            .attr('d', d => areaD(d))
            .attr('fill', '#DCEAD2').attr('stroke', 'none');
    }
    if (Array.isArray(bg.building) && bg.building.length) {
        backgroundLayer.append('g').attr('class', 'bg-building')
            .selectAll('path').data(bg.building).join('path')
            .attr('d', d => areaD(d))
            .attr('fill', '#EDE9E4').attr('stroke', '#DBD5CD')
            .attr('stroke-width', 0.4);
    }
    if (Array.isArray(bg.water) && bg.water.length) {
        backgroundLayer.append('g').attr('class', 'bg-water')
            .selectAll('path').data(bg.water).join('path')
            .attr('d', d => areaD(d))
            .attr('fill', '#C2DDF0').attr('stroke', 'none');
    }
    if (Array.isArray(bg.river) && bg.river.length) {
        backgroundLayer.append('g').attr('class', 'bg-river')
            .selectAll('path').data(bg.river).join('path')
            .attr('d', d => lineD(d))
            .attr('fill', 'none').attr('stroke', '#C2DDF0') // 与水体 bg-water 同色
            .attr('stroke-width', 1.4).attr('stroke-linecap', 'round')
            .attr('vector-effect', 'non-scaling-stroke');
    }
    // 道路压在面状底图之上、线网之下。普通公路细而淡，高速公路略粗、暖色，
    // 都用 non-scaling-stroke：缩放时线宽保持恒定，不喧宾夺主。
    if (Array.isArray(bg.road) && bg.road.length) {
        backgroundLayer.append('g').attr('class', 'bg-road')
            .selectAll('path').data(bg.road).join('path')
            .attr('d', d => lineD(d))
            .attr('fill', 'none').attr('stroke', '#E3DDD4')
            .attr('stroke-width', 0.9).attr('stroke-linecap', 'round')
            .attr('stroke-linejoin', 'round')
            .attr('vector-effect', 'non-scaling-stroke');
    }
    if (Array.isArray(bg.highway) && bg.highway.length) {
        backgroundLayer.append('g').attr('class', 'bg-highway')
            .selectAll('path').data(bg.highway).join('path')
            .attr('d', d => lineD(d))
            .attr('fill', 'none').attr('stroke', '#EFC98A')
            .attr('stroke-width', 1.6).attr('stroke-linecap', 'round')
            .attr('stroke-linejoin', 'round')
            .attr('vector-effect', 'non-scaling-stroke');
    }
}

// 历史模式的取景框下限：不小于「今天这张网」包围盒的这个比例。
// 太小（比如直接按 1969 年那 17 个站取景）会让早期档位糊满整屏，和后面几档的
// 尺度感完全断掉；太大又会把一根线压成一条头发丝，站名全糊。0.35 是实测下来
// 1969 那根线既看得出形状、站名又还能认的折中值。
const HISTORY_MIN_FRAME = 0.15;

// 显示模式：false = 现在模式（默认），true = 未来模式。
// 由 Android 通过 loadDataFromAndroid(json, futureMode) 注入。
//   - 现在模式：显示当前运营线路，隐藏仅未来规划方向（is_future），但显示将撤销方向（is_future_removed）。
//   - 未来模式：显示未来规划方向（is_future），隐藏将撤销方向（is_future_removed）。
let futureMode = false;

/**
 * 该方向在当前显示模式下是否应参与绘制。
 * is_future 与 is_future_removed 完全对称，取决于 futureMode。
 */
function isDirectionVisible(dir) {
    // 历史模式：快照里没有 is_future / is_future_removed，全部方向都要画。
    // 但显式标了 history_exclude 的（如步行接驳这种现网临时线）不画。
    if (historyMode) return dir.history_exclude !== true;
    const isFuture = dir.isFuture === true || dir.is_future === true;
    const isRemoved = dir.isFutureRemoved === true || dir.is_future_removed === true;
    if (isFuture) return futureMode === true;      // 未来方向仅未来模式显示
    if (isRemoved) return futureMode !== true;     // 将撤销方向仅现在模式显示
    return true;
}

// 缩放样式更新调度
let updateScheduled = false;
let pendingK = 1;

// 已开通站点集合（在 drawMap 中填充）
const activeStationSet = new Set();

// 数据字段保留「共线/贯通」用于识别，界面显示时去掉这些字样。
function cleanLineDisplayName(name) {
    return (name || '').replace(/共线/g, '').replace(/贯通/g, '');
}

function serviceSegments(directions) {
    const edgeKey = (a, b) => JSON.stringify(a < b ? [a, b] : [b, a]);
    const active = directions.filter(dir => isDirectionVisible(dir) && dir.stationNames.length > 1);
    const byId = new Map(active.filter(dir => dir.dirObj.id != null).map(dir => [dir.dirObj.id, dir]));
    const edges = new Map(active.map(dir => {
        const names = dir.stationNames;
        const ends = dir.isLoop ? [...names.slice(1), names[0]] : names.slice(1);
        return [dir.key, ends.map((end, index) => edgeKey(names[index], end))];
    }));
    const shared = new Map(active.map(dir => [dir.key, new Set()]));
    const through = new Map(active.map(dir => [dir.key, new Set()]));
    for (const dir of active) {
        const ownEdges = edges.get(dir.key);
        for (const id of dir.dirObj.via_directions || []) {
            const other = byId.get(id);
            if (!other || other.lineId === dir.lineId) continue;
            const otherEdges = new Set(edges.get(other.key));
            const overlap = ownEdges.filter(edge => otherEdges.has(edge));
            for (const edge of overlap) {
                shared.get(dir.key).add(edge);
                shared.get(other.key).add(edge);
            }
            // VIA 方向驶入其他线路时，用虚线标出它借用的区段。
            if (overlap.length > 0 && overlap.length < ownEdges.length) {
                for (const edge of overlap) through.get(dir.key).add(edge);
            } else if (overlap.length === 0 && !dir.isLoop && !other.isLoop) {
                // 贯通方向也可能只在端点衔接，没有重叠的站间区段。
                if (dir.stationNames.at(-1) === other.stationNames[0]) {
                    through.get(dir.key).add(ownEdges.at(-1));
                    through.get(other.key).add(edges.get(other.key)[0]);
                } else if (other.stationNames.at(-1) === dir.stationNames[0]) {
                    through.get(other.key).add(edges.get(other.key).at(-1));
                    through.get(dir.key).add(ownEdges[0]);
                }
            }
        }
    }
    // 说明：线路名里带「/」「共线」「贯通」的（1号线/八通线、4号线/大兴线、深圳2号线/8号线…）
    // 不再整条标成共线——那样会在整条线上盖一层黄色虚线，看起来像"线路被染黄 + 变粗"。
    // 只有真的声明了 via_directions（一条线借另一条线的轨道）才用橙色标出借道区段。
    return new Map(active.map(dir => [dir.key, edges.get(dir.key).map(edge =>
        through.get(dir.key).has(edge) ? 'through' : null
    )]));
}

// ============================================================
//  主绘图函数
// ============================================================
function drawMap(data) {
    metroData = data;
    // 虚拟换乘站对（异名站之间步行），路线里要画成虚线
    window.__virtualPairs = new Set(
        (data.virtual_transfers || []).map(v => {
            const a = v.station_a, b = v.station_b;
            return a < b ? a + "|" + b : b + "|" + a;
        }).filter(k => k && !k.startsWith("|")));
    // drawMap 是渲染入口：先建立可复用索引，再创建 SVG 图层和交互处理器。
    const stations = Array.isArray(data.stations)
        ? Object.fromEntries(data.stations.map(station => [station.name, station]))
        : data.stations;
    const lines = data.lines;
    const keyCity = data.key_city;
    d3.select("#loading").style("display", "none");

    // --- 填充 activeStationSet（当前显示模式下在营站点） ---
    // direction.station[].status === "pending" 的单站在建站不算在营：
    // 线路过站不停（首都机场线望京南站），站本身不能换乘 / 作起终点。
    activeStationSet.clear();
    for (const lineInfo of Object.values(lines)) {
        for (const dir of lineInfo.direction) {
            if (isDirectionVisible(dir)) {
                for (const st of dir.station) {
                    if (st.status === 'pending') continue;
                    activeStationSet.add(st.name);
                }
            }
        }
    }

    // --- 1. 解析方向：把 JSON 方向转换为绘图和筛选都能复用的轻量对象。 ---
    rawDirections = [];
    const stationToDirKeys = {};
    for (const [lineId, lineInfo] of Object.entries(lines)) {
        lineInfo.direction.forEach((dir, idx) => {
            // 数据标志位：lines[].hide / direction[].hide = true 时整条（或该方向）不绘制
            if (lineInfo.hide === true || dir.hide === true) return;
            const dirKey = lineId + '|' + idx;
            const city = dir.city || lineInfo.city || keyCity;
            const rawName = lineInfo.name || lineId;
            const baseName = cleanLineDisplayName(rawName) || rawName;
            const groupKey = (city !== keyCity) ? city + baseName : baseName;
            const displayName = groupKey;
            const color = lineInfo.color || '#888';
            const isLoop = dir.is_loop || false;
            const stationNames = (dir.draw_count > 1
                ? dir.station.slice(0, dir.draw_count)
                : dir.station).map(s => s.name);
            const isFuture = dir.is_future === true;
            const isFutureRemoved = dir.is_future_removed === true;

            rawDirections.push({
                key: dirKey,
                groupKey: groupKey,
                displayName: displayName,
                lineName: rawName,
                color: color,
                stationNames: stationNames,
                isLoop: isLoop,
                lineId: lineId,
                isFuture: isFuture,
                isFutureRemoved: isFutureRemoved,
                visible: isDirectionVisible(dir),
                dirIndex: idx,
                dirObj: dir,
                // 计价系统：metro 之外的（城际/市郊/有轨/国铁）都是独立结算，
                // 画成轨道样式；不带上这个字段，1.1.0 把「独立计费」从
                // specialLines 迁到 fare_system 之后，这些线路就丢了轨道标记。
                fareSystem: lineInfo.fare_system || 'metro',
                // 绘图模式：'' 默认 Hermite 平滑曲线；'polyline' 走折线。
                // 折线给形状点稀疏、跨度大的线路（城际/市郊）用：Hermite 的切向量
                // 取前后站连线的半向量，跨几十公里时曲线会被甩出去，画出离谱的绕行。
                // 线级轨道图是对象（§13），不能直接塞进这里，所以只取 polyline 标志。
                geometry: geometryModeOf(dir, lineInfo),
                // 未来段/无实测线位的方向用虚线（在建延伸段这类）
                // 线级 dashed 用于整条都没有可参考轨道信息的线（S7 东北环线）
                dashed: dir.dashed === true || lineInfo.dashed === true,
                // 线级标志：false 表示不画高架/独立计费胶囊（大兴机场线整条线都是）
                capsule: lineInfo.capsule !== false,
                segmentTypes: dir.segment_types || [],
                // 中间轨道形状点（通用机制）：[{after: "站名", points: [[lon,lat],...]}]
                // 用于机场线分岔等真实线位整形；对向方向由 map.js 自动镜像。
                waypoints: dir.waypoints || [],
                expressStops: dir.express_stops || []
            });

            stationNames.forEach(name => {
                if (!stationToDirKeys[name]) stationToDirKeys[name] = new Set();
                stationToDirKeys[name].add(dirKey);
            });
        });
    }

    // --- 2. 建立 dirKey → groupKey 映射 ---
    dirKeyToGroupKey = new Map();
    dirKeyVisible = new Set();
    for (const dir of rawDirections) {
        dirKeyToGroupKey.set(dir.key, dir.groupKey);
        // 只有当前时间轴可见的方向才算「本站属于这条线」
        if (dir.visible) dirKeyVisible.add(dir.key);
    }

    // --- 3. 收集快车停靠站及其线路颜色 ---
    const expressLinesByStation = {};
    rawDirections.forEach(dir => {
        if (!dir.expressStops || dir.expressStops.length === 0) return;
        dir.expressStops.forEach(name => {
            if (!expressLinesByStation[name]) expressLinesByStation[name] = [];
            if (!expressLinesByStation[name].some(e => e.color === dir.color)) {
                expressLinesByStation[name].push({ name: dir.displayName, color: dir.color });
            }
        });
    });

    // --- 5. 合并同组线路（同名线路的多个方向），用于图例和高亮状态。 ---
    // 只合并当前模式可见的方向，避免图例出现地图上并不存在的线路。
    const groupMap = new Map();
    for (const dir of rawDirections) {
        if (!dir.visible) continue;
        const key = dir.groupKey;
        if (!groupMap.has(key)) {
            groupMap.set(key, {
                keys: [],
                color: dir.color,
                stationNamesSet: new Set(),
                isLoop: dir.isLoop
            });
        }
        const group = groupMap.get(key);
        group.keys.push(dir.key);
        dir.stationNames.forEach(s => group.stationNamesSet.add(s));
        if (dir.isLoop) group.isLoop = true;
    }

    mergedLines = [];
    for (const [groupKey, group] of groupMap) {
        mergedLines.push({
            groupKey: groupKey,
            displayName: groupKey,
            keys: group.keys,
            color: group.color,
            stationNames: Array.from(group.stationNamesSet),
            isLoop: group.isLoop
        });
    }
    mergedLines.sort((a, b) => compareLineName(a.displayName, b.displayName));

    // --- 6. 坐标转换 ---
    const coords = Object.values(stations).map(s => [s.lon, s.lat]);
    const allLons = coords.map(c => c[0]);
    const allLats = coords.map(c => c[1]);
    const minLon = Math.min(...allLons);
    const maxLon = Math.max(...allLons);
    const minLat = Math.min(...allLats);
    const maxLat = Math.max(...allLats);

    const width = window.innerWidth;
    const height = window.innerHeight;
    const margin = 20;

    const lonRange = maxLon - minLon || 0.01;
    const latRange = maxLat - minLat || 0.01;

    // 没有离线瓦片底图，整张线网必须都在视野里（contain），不能切站。
    // 经纬度用**同一个**像素比例（等比），再整体居中，避免把路网拉变形。
    const scale = Math.min((width - 2 * margin) / lonRange,
                           (height - 2 * margin) / latRange) * 0.94;
    const drawW = lonRange * scale;
    const drawH = latRange * scale;
    const left = (width - drawW) / 2;
    const top = (height - drawH) / 2;

    const xScale = d3.scaleLinear()
        .domain([minLon, maxLon])
        .range([left, left + drawW]);

    const yScale = d3.scaleLinear()
        .domain([minLat, maxLat])
        .range([top + drawH, top]);

    mapXScale = xScale;
    mapYScale = yScale;

    // --- 7. 清空容器 ---
    d3.select("#container").selectAll("*").remove();
    const loading = d3.select("#container").append("div").attr("id", "loading").style("display", "none");

    // --- 8. SVG ---
    svg = d3.select("#container")
        .append("svg")
        .attr("width", width)
        .attr("height", height)
        .style("background", "transparent");

    // 压住 drawMap 过程中可能出现的样式更新（此时图层还没建全）。
    // 必须配套一次 rAF 复位：zoom handler 靠 updateScheduled 决定是否调度
    // applyStylesSmoothly，如果这里只置 true 不复位，缩放时线宽/透明度
    // 就永远停在初始渲染值——放大后线路会跟着变粗（2026-12 修复）。
    updateScheduled = true;
    requestAnimationFrame(() => { updateScheduled = false; });

    // --- 9. Zoom ---
    zoomBehavior = d3.zoom()
        .scaleExtent([1, 15])
        .on("zoom", (event) => {
            const transform = event.transform;
            g.attr("transform", transform);
            const k = transform.k;
            currentZoomK = k;
            pendingK = k;

            // 实时更新位置和大小（这些必须立即变化，否则视觉跳跃）。
            // 这里是拖拽/缩放时每帧都跑的路径：1500 个站名 × 2 个属性 + 1500 个站圆，
            // 无条件写 DOM 的话一帧四千多次 setAttribute，低端机直接掉帧。
            // 换成「值变了才写」，同一档缩放里绝大多数属性其实没变。
            const labelPx = pxAttr(labelScreenPx(k), k);
            attrIfChanged(stationLabels, "y", d => d.y - labelPx);
            attrIfChanged(stationLabels, "font-size", () => labelPx + "px");
            attrIfChanged(stationCircles, "r", d => pxAttr(stationRadiusOf(d, k), k));

            // 缩放停下 140ms 后按当前尺度重算一次标签避让（放大后能多显示站名）
            scheduleDeclutter();

            // 样式更新（透明度、宽度等）延迟合并
            if (!updateScheduled) {
                updateScheduled = true;
                requestAnimationFrame(() => {
                    updateScheduled = false;
                    applyStylesSmoothly(pendingK);
                });
            }
        })
        .on("end", () => scheduleDeclutter());

    svg.call(zoomBehavior);
    g = svg.append("g");

    // 历史模式换档时整层淡入一下，压掉「整帧替换」的硬切感；
    // 正常视图不动，免得每次进页面都闪。
    // 生长动画的时长和下面对齐（380ms / 220ms），两者叠加才是「线在长」的观感。
    if (historyMode) {
        // 从 0.72 起淡入，不要从 0：局部生长时老段本来就该一直看得见，
        // 整层从透明浮上来会让它闪一下。
        g.style("opacity", 0.72)
            .transition().duration(220).ease(d3.easeCubicOut)
            .style("opacity", 1);
    }

    // --- 9.5 线网背景图层（水系 / 绿地 / 道路）：插在 g 的最前面 ---
    backgroundInit(data);

    // --- 10. 构建平台坐标查找表（优先平台坐标绘制线路） ---
    const platformCoordLookup = {};
    for (const [stationName, stationInfo] of Object.entries(stations)) {
        // 本线站台坐标：stations[].platform_coords = { "B13": [lon, lat] }
        // （不写进 lines[]，避免 MetroGraph 因 lines 非空而丢掉反向方向）
        if (stationInfo.platform_coords) {
            for (const [lineId, c] of Object.entries(stationInfo.platform_coords)) {
                if (!Array.isArray(c) || c.length < 2) continue;
                if (!platformCoordLookup[stationName]) platformCoordLookup[stationName] = {};
                platformCoordLookup[stationName][lineId] = { lon: c[0], lat: c[1] };
            }
        }
        // 兼容 metro-lang 的旧写法 stations[].lines[].platform_coord
        if (stationInfo.lines) {
            for (const lineInfo of stationInfo.lines) {
                if (lineInfo.platform_coord) {
                    if (!platformCoordLookup[stationName]) platformCoordLookup[stationName] = {};
                    platformCoordLookup[stationName][lineInfo.id] = {
                        lon: lineInfo.platform_coord.lon,
                        lat: lineInfo.platform_coord.lat
                    };
                }
            }
        }
    }

    // --- 定义坐标获取函数（优先平台坐标） ---
    function getCoord(stationName, lineId) {
        if (platformCoordLookup[stationName] && platformCoordLookup[stationName][lineId]) {
            const pc = platformCoordLookup[stationName][lineId];
            return { x: xScale(pc.lon), y: yScale(pc.lat) };
        } else {
            const st = stationByName.get(stationName);
            return st ? { x: st.x, y: st.y } : null;
        }
    }

    // --- 11. 站点数据（包含换乘/快车/交路/暂缓等判断） ---
    stationData = Object.entries(stations).map(([name, info]) => {
        const dirKeys = Array.from(stationToDirKeys[name] || []);

        // 判断是否属于已开通方向
        const isActive = activeStationSet.has(name);

        // 是否只属于当前模式下不可见的方向（未来方向在现在模式隐藏；将撤销方向在未来模式隐藏）
        const isFutureOnly = !isActive && dirKeys.length > 0 &&
            dirKeys.every(k => {
                const dir = rawDirections.find(d => d.key === k);
                return dir && !dir.visible;
            });

        // 换乘站判断（基于不同 groupKey）：只统计当前时间轴可见的方向，
        // 否则未开通线路途经的站会被误高亮成换乘站（例：广州 10 号线开通前，
        // 岗顶/石牌桥只属于 3 号线，不该亮粉色）
        const uniqueGroupKeys = new Set();
        dirKeys.forEach(k => {
            const dir = rawDirections.find(di => di.key === k);
            if (dir && dir.visible) {
                // 在建站（过站不停）不计入该线的换乘关系
                const raw = dir.dirObj && dir.dirObj.station &&
                    dir.dirObj.station.find(s => s.name === name);
                if (raw && raw.status === 'pending') return;
                const gk = dirKeyToGroupKey.get(k);
                if (gk) uniqueGroupKeys.add(gk);
            }
        });
        const isTransfer = uniqueGroupKeys.size > 1;

        // 未开通站（现在模式）：优先看 stations[].lines[].status，
        // 全部 pending/closed 才算未开通；换乘站只要有一条线开通就不置灰。
        // 没有 lines 状态时退回方向里的 station[].status。未来模式下不置灰。
        const lineStates = (info.lines || []).map(l => l.status).filter(Boolean);
        const visibleKeys = dirKeys.filter(k => {
            const di = rawDirections.find(x => x.key === k);
            return di && di.visible;
        });
        const allDirsPending = visibleKeys.length > 0 && visibleKeys.every(k => {
            const di = rawDirections.find(x => x.key === k);
            const raw = di.dirObj && di.dirObj.station &&
                di.dirObj.station.find(s => s.name === name);
            return raw && raw.status === 'pending';
        });
        const unopenedNow = lineStates.length
            ? lineStates.every(s => s === 'pending' || s === 'closed')
            : allDirsPending;
        const labelGray = historyMode
            ? !!historyStatusMap.get(name)
            : (!futureMode && unopenedNow);

        // 站点圆和站名要落在「自己线路」上：换乘站各线平台坐标不同时，
        // 优先取当前模式下可见线路的平台点，否则取待开通线路的平台点，
        // 再退回站点合并坐标（否则点会飘在两条线中间）。
        let posLon = info.lon, posLat = info.lat;
        const pcs = platformCoordLookup[name] || {};
        let bestPc = null, bestScore = Infinity;
        for (const k of dirKeys) {
            const di = rawDirections.find(x => x.key === k);
            if (!di) continue;
            const pc = pcs[di.lineId];
            if (!pc) continue;
            const score = di.visible ? 0 : 1;
            if (score < bestScore) {
                bestScore = score;
                bestPc = pc;
            }
        }
        if (bestPc) {
            posLon = bestPc.lon;
            posLat = bestPc.lat;
        }

        return {
            name,
            // 历史模式：站点的非运营状态与当时的叫法（缺省即正常运营 / 用今名）
            status: historyStatusMap.get(name) || null,
            labelGray: labelGray,
            labelName: historyDisplayMap.get(name) || name,
            statusColor: historyStationColor(name),
            lon: posLon,
            lat: posLat,
            x: xScale(posLon),
            y: yScale(posLat),
            dirKeys: dirKeys,
            isActive: isActive,
            isFutureOnly: isFutureOnly,
            isTransfer: isTransfer,
            expressLines: expressLinesByStation[name] || [],
            otherNames: info.other_names || [],
            pendingLines: (() => {
                const seen = new Set();
                const result = [];
                for (const l of (info.lines || [])) {
                    if (l.status !== 'pending') continue;
                    const dir = rawDirections.find(d => d.lineId === l.id);
                    const lname = dir ? dir.displayName : l.id;
                    if (seen.has(lname)) continue;
                    seen.add(lname);
                    result.push({ name: lname, color: dir ? dir.color : '#888' });
                }
                return result;
            })()
        };
    }).filter(d => !d.isFutureOnly && d.dirKeys.length > 0);
    // 只画「真的落在某条可见线路上」的站：
    // - isFutureOnly：只属于当前模式不可见的方向；
    // - dirKeys 为空：站点表里有坐标、但没有任何方向引用它（西郊线、京雄城际等不在本图里的线路），
    //   这类站会渲染成一个孤零零的灰点 + 灰字，看着像"空站点"，直接不画。

    // 站名 -> 站对象（getCoord 每建一条线都要查一次，原来用 find 是 O(n²)）
    const stationByName = new Map();
    stationData.forEach(d => stationByName.set(d.name, d));
    // 暴露给顶层接口（drawPathFromAndroid 等）用，否则会报 stationByName is not defined
    window.stationByName = stationByName;

    // 每个站到「最近的另一个站」的基准距离（初始视角屏幕 px）。
    // 放大后站圆半径封顶 4.5 px，而中心城区的站距可能只有 8~10 px，
    // 半径不收就会连成一条半透明色带（北京 2 号线环内最明显）——「中心区域」不用手画，
    // 用最近邻站距自动识别：密的地方自然被压小，郊区稀疏处不受影响。
    (function computeNearestNeighbor() {
        const n = stationData.length;
        for (let i = 0; i < n; i++) {
            const a = stationData[i];
            let best = Infinity;
            for (let j = 0; j < n; j++) {
                if (i === j) continue;
                const b = stationData[j];
                const dx = a.x - b.x, dy = a.y - b.y;
                const dd = dx * dx + dy * dy;
                if (dd < best) best = dd;
            }
            a.nn = Math.sqrt(best);
        }
    })();

    // --- 12. 路径数据（按当前显示模式过滤方向） ---
    // 两遍构建，让「同一段轨道」永远重合：
    //   第一遍收集每个可见方向的投影站序（含 waypoints 中间形状点）与切向量；
    //   第二遍按「无序站对」缓存 Hermite 采样曲线——共线 / 贯通 / 同线对向段
    //   取同一份采样点（切向量取平均），画出来逐点贴合，不再各弯各的。
    const pathData = [];
    const services = serviceSegments(rawDirections);
    const SEG_SAMPLES = 10;

    // --- 12.0 waypoints 通用机制：机场线分岔等真实线位整形 ---
    // 数据里只需在一条方向上声明 [{after: "站名", points: [[lon,lat],...]}]，
    // 站序完全互逆的对向方向自动镜像（点序反转、插入位镜像、命名一致），
    // 使两侧方向的轨道仍共用同一份站对采样。
    const dirWaypoints = new Map(); // dir.key -> [{afterIdx, pts, names}]
    const dirsByLine = new Map();
    rawDirections.forEach(dir => {
        if (!dirsByLine.has(dir.lineId)) dirsByLine.set(dir.lineId, []);
        dirsByLine.get(dir.lineId).push(dir);
    });
    dirsByLine.forEach(dirs => {
        const withWp = dirs.filter(d => d.waypoints && d.waypoints.length);
        withWp.forEach(src => {
            const names = src.stationNames;
            const plans = [];
            (src.waypoints || []).forEach(wp => {
                if (!wp || !wp.after || !Array.isArray(wp.points)) return;
                const i = names.indexOf(wp.after);
                if (i < 0 || i + 1 >= names.length) return;
                const pts = wp.points.filter(p => Array.isArray(p) && p.length >= 2);
                if (pts.length === 0) return;
                plans.push({
                    // 源方向与镜像方向统一用 afterIdx 字段（12.1 按 afterIdx 查找插入位）
                    afterIdx: i,
                    pts: pts.map(p => ({ x: xScale(p[0]), y: yScale(p[1]) })),
                    // 合成名按投影坐标生成：多个 waypoint 共享同一个物理点
                    // （如机场线 T2/T3 分岔点 J）时得到同一个名字，站对缓存才能
                    // 把两股轨道归并到同一份采样上，避免各自插值围出小环。
                    names: pts.map(p => "__wp_" + src.lineId + "_" + Math.round(p.x * 100) + "_" + Math.round(p.y * 100))
                });
            });
            if (!plans.length) return;
            dirWaypoints.set(src.key, plans);
            // 镜像到站序互逆的对向方向
            dirs.forEach(other => {
                if (other === src || (other.waypoints && other.waypoints.length)) return;
                const rn = other.stationNames;
                if (rn.length !== names.length) return;
                let isRev = true;
                for (let k = 0; k < rn.length; k++) {
                    if (rn[k] !== names[names.length - 1 - k]) { isRev = false; break; }
                }
                if (!isRev) return;
                dirWaypoints.set(other.key, plans.map(pl => ({
                    afterIdx: rn.length - 2 - pl.afterIdx,
                    pts: pl.pts.slice().reverse(),
                    names: pl.names.slice().reverse()
                })));
            });
        });
    });

    // --- 12.05 线级轨道图索引（lines[id].geometry = {tracks, spans}） ---
    // 有几何的线：方向路径直接按 spans 的里程区间沿轨道切片，不再按站坐标插值。
    // 老城市（没有 geometry 对象）全部走原来的 Hermite 逻辑，不受影响。
    const trackGeom = new Map();   // lineId -> { tracks: Map, spanByPair: Map }
    Object.entries(lines).forEach(([lineId, lineInfo]) => {
        const g = lineInfo && lineInfo.geometry;
        if (!g || typeof g !== 'object' || !Array.isArray(g.tracks) || !g.tracks.length) return;
        const tracks = new Map();
        g.tracks.forEach(t => {
            if (t && t.id && Array.isArray(t.path) && t.path.length > 1) tracks.set(t.id, t);
        });
        const spanByPair = new Map();
        (g.spans || []).forEach(sp => {
            if (!sp || !sp.track || !sp.from || !sp.to) return;
            // 方向敏感：同一个站对在正向/反向各有一条，里程顺序不同
            spanByPair.set(sp.from + "|" + sp.to, sp);
        });
        if (tracks.size && spanByPair.size) trackGeom.set(lineId, { tracks, spanByPair });
    });

    // --- 12.1 第一遍：可见方向的投影站序（含形状点）与切向量 ---
    pairTrackIndex = new Map();
    const dirGeom = [];
    const geomDrawn = new Map();   // lineId -> 已画方向的站序数组（每条支线各留一个代表）
    for (const dir of rawDirections) {
        if (!dir.visible) continue;
        const stationNames = dir.stationNames;
        if (stationNames.length < 2) continue;

        const geom = trackGeom.get(dir.lineId);
        // 同一轨道的正反方向只画一个：几何线是同一份轨道；无几何线两条
        // Hermite 曲线完全重合，但虚线是两段相位相反的 dash 叠在一起会填成实线。
        // 注意一条线可能有多条支线/交路（北京 19 未来段有 2 组正反方向），
        // 只记一个 prev 会让后一组支线的反向漏掉去重、被重复画出来。
        // 这里按线保存所有已画方向的站序，每组镜像只留一条代表。
        const drawnSeqs = geomDrawn.get(dir.lineId);
        if (drawnSeqs && drawnSeqs.some(seq => isMirrorStationSeq(seq, stationNames))) continue;
        if (drawnSeqs) drawnSeqs.push(stationNames.slice());
        else geomDrawn.set(dir.lineId, [stationNames.slice()]);

        const coordinates = stationNames
            .map(name => {
                const coord = getCoord(name, dir.lineId);
                return coord ? { x: coord.x, y: coord.y } : null;
            });

        // 组装 entries：真实站 + 该站之后的 waypoints 形状点（带合成名，保证两侧镜像同名）。
        // 有实测轨道的线不再用 waypoints —— 手绘形状点会盖掉真实线位。
        const wps = geom ? [] : (dirWaypoints.get(dir.key) || []);
        const entries = [];
        for (let i = 0; i < stationNames.length; i++) {
            const coord = getCoord(stationNames[i], dir.lineId);
            if (!coord) continue;
            entries.push({ name: stationNames[i], x: coord.x, y: coord.y, station: true });
            const wp = wps.find(w => w.afterIdx === i);
            if (wp) {
                wp.pts.forEach((p, j) => entries.push({
                    name: wp.names[j], x: p.x, y: p.y, station: false
                }));
            }
        }
        if (entries.length < 2) continue;

        let isLoop = dir.isLoop;
        // 环线站表若首尾同站，去掉重复尾站后按环形处理
        if (isLoop && entries.length > 2 &&
            entries[0].name === entries[entries.length - 1].name) {
            entries = entries.slice(0, -1);
        }

        dirGeom.push({
            dir,
            entries,
            tangents: directionTangents(entries, isLoop),
            isLoop,
            coordinates,
            stationNames,
            // 折线模式要带到采样缓存里，否则 segCache 拿不到这个标记，又画回平滑曲线
            geometry: dir.geometry || ''
        });
    }

    // --- 12.2 第二遍：站对规范化 Hermite 采样（切向量跨方向取平均） ---
    const segCache = new Map(); // "站A|站B"(字典序) -> {count, maS, mbS, A, B, samples}
    dirGeom.forEach(g => {
        const { entries, tangents, isLoop } = g;
        const n = entries.length;
        const pairs = [];
        for (let i = 0; i < n - 1; i++) {
            pairs.push([entries[i], entries[i + 1], tangents[i], tangents[i + 1]]);
        }
        if (isLoop && n > 2) {
            pairs.push([entries[n - 1], entries[0], tangents[n - 1], tangents[0]]);
        }
        pairs.forEach(p => {
            const A = p[0], B = p[1], ma = p[2], mb = p[3];
            if (A.name === B.name) return; // 环线首尾重复等退化情况
            const key = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
            let e = segCache.get(key);
            if (!e) {
                e = { count: 0, maS: [0, 0], mbS: [0, 0], A: null, B: null, samples: null,
                      polyline: false };
                segCache.set(key, e);
            }
            if (g.geometry === 'polyline') e.polyline = true;
            // 统一成「字典序较小站为 A」的朝向再累加切向量。
            // 注意切向量是「行进方向」向量：反转遍历方向时切向量要取负，
            // 否则同一线路的对向方向在同一点切向量正好相反，平均后归零，
            // 曲线会退化成直连线（弧度消失）。
            let PA, PB, maC, mbC;
            if (A.name < B.name) { PA = A; PB = B; maC = ma; mbC = mb; }
            else {
                PA = B; PB = A;
                maC = { x: -mb.x, y: -mb.y };
                mbC = { x: -ma.x, y: -ma.y };
            }
            if (!e.A) { e.A = PA; e.B = PB; }
            e.count++;
            e.maS[0] += maC.x; e.maS[1] += maC.y;
            e.mbS[0] += mbC.x; e.mbS[1] += mbC.y;
        });
    });
    segCache.forEach(e => {
        if (e.polyline) {
            // 折线：两点之间线性插值。点数与平滑曲线保持一致，
            // 这样所有「按第几段第几个采样取点」的逻辑都不用改。
            e.samples = [];
            for (let j = 0; j <= SEG_SAMPLES; j++) {
                const t = j / SEG_SAMPLES;
                e.samples.push([
                    e.A.x + (e.B.x - e.A.x) * t,
                    e.A.y + (e.B.y - e.A.y) * t
                ]);
            }
            return;
        }
        e.samples = hermiteSample(
            e.A, e.B,
            { x: e.maS[0] / e.count, y: e.maS[1] / e.count },
            { x: e.mbS[0] / e.count, y: e.mbS[1] / e.count },
            SEG_SAMPLES
        );
    });

    // 从缓存取某站对的采样点（按遍历方向摆正）
    function segSamplesFor(A, B) {
        if (A.name === B.name) return null;
        const key = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
        const e = segCache.get(key);
        if (!e || !e.samples || e.samples.length === 0) return null;
        return (A.name < B.name) ? e.samples : e.samples.slice().reverse();
    }

    // 有实测轨道的线：站对采样直接从轨道按 spans 的里程区间切片取（真实线位）；
    // 没有轨道的线：沿用 Hermite 站对缓存。两者都按 A→B 摆正。
    function trackSamplesFor(geom, A, B, isLoop) {
        if (!geom) return null;
        const sp = geom.spanByPair.get(A.name + "|" + B.name);
        if (!sp) return null;
        const tk = geom.tracks.get(sp.track);
        if (!tk) return null;
        const pts = trackSlicePoints(tk, sp.from_km, sp.to_km, isLoop);
        if (pts.length < 2) return null;
        return pts.map(p => [xScale(p[0]), yScale(p[1])]);
    }

    // --- 12.3 组装每个方向的路径与逐段采样 ---
    dirGeom.forEach(g => {
        const { dir, entries, isLoop } = g;
        const geom = trackGeom.get(dir.lineId);
        const pairSamplesFor = (A, B) => {
            if (A.name === B.name) return null;
            const s = trackSamplesFor(geom, A, B, isLoop);
            if (s) return s;
            if (geom) {
                // 有轨道但这一段没有 span（OSM 缺段 / 末端延伸站）：
                // 环线闭合段继续用直线（避免首尾插值甩出小套环）；
                // 普通线用「上一段方向」作切线的 Hermite，平滑地接到延伸站。
                if (!isLoop) {
                    const idx = entries.indexOf(A);
                    const prev = idx > 0 ? entries[idx - 1] : null;
                    const ma = prev
                        ? { x: (B.x - prev.x) / 2, y: (B.y - prev.y) / 2 }
                        : { x: B.x - A.x, y: B.y - A.y };
                    const mb = { x: B.x - A.x, y: B.y - A.y };
                    return hermiteSample(A, B, ma, mb, 12);
                }
                const out = [];
                const n = 8;
                for (let j = 0; j <= n; j++) {
                    const t = j / n;
                    out.push([A.x + (B.x - A.x) * t, A.y + (B.y - A.y) * t]);
                }
                return out;
            }
            return segSamplesFor(A, B);
        };
        const n = entries.length;
        const segSamples = [];        // 每个相邻条目（站/形状点）一段
        const flat = [];
        const pushSeg = (A, B) => {
            const s = pairSamplesFor(A, B);
            if (!s) return;
            if (flat.length === 0) flat.push(...s); else flat.push(...s.slice(1));
            segSamples.push(s);
        };
        for (let i = 0; i < n - 1; i++) pushSeg(entries[i], entries[i + 1]);
        if (isLoop && n > 2) pushSeg(entries[n - 1], entries[0]);

        // 站点对齐的逐段采样（跳过形状点），供叠加层 / 路线绘制按站对取用
        const stationIdx = [];
        entries.forEach((en, k) => { if (en.station) stationIdx.push(k); });
        const stationSegSamples = [];
        const stationPairMap = {};
        for (let a = 0; a + 1 < stationIdx.length; a++) {
            const s1 = stationIdx[a], s2 = stationIdx[a + 1];
            const arr = [];
            for (let k = s1; k < s2; k++) {
                const s = pairSamplesFor(entries[k], entries[k + 1]);
                if (s) arr.push(s);
            }
            stationSegSamples.push(arr);
            const A = entries[s1], B = entries[s2];
            const kk = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
            stationPairMap[kk] = arr;
            // 站对轨道索引：路线绘制按相邻站对直接取轨道与候选线路色
            if (arr.length) {
                // 统一按「站名字典序小→大」存储，否则反向注册的站对会存成
                // 逆序采样，路线按另一方向走时就会画出锯齿/回头线。
                const ordered = (A.name <= B.name)
                    ? arr
                    : arr.slice().reverse().map(seg => seg.slice().reverse());
                let rec = pairTrackIndex.get(kk);
                if (!rec) {
                    rec = { samples: ordered, colors: [] };
                    pairTrackIndex.set(kk, rec);
                }
                if (!rec.colors.some(c => c.color === dir.color)) {
                    rec.colors.push({ color: dir.color, groupKey: dir.groupKey });
                }
            }
        }

        // 区间虚线：segment_types(type=dashed) 的站对拆出来单独画虚线，其余仍按
        // 同一条平滑采样画实线——两段用同一份坐标，接缝处不会出现折角。
        const dashPairKeys = new Set();
        (dir.segmentTypes || []).forEach(t => {
            if (t && t.type === 'dashed' && t.from && t.to) {
                dashPairKeys.add(t.from + "|" + t.to);
                dashPairKeys.add(t.to + "|" + t.from);
            }
        });
        const solidRuns = [], dashRuns = [];
        let curSolid = [], curDash = null;
        const flushDash = () => { if (curDash && curDash.length >= 2) dashRuns.push(curDash); curDash = null; };
        for (let a = 0; a + 1 < stationIdx.length; a++) {
            const A = entries[stationIdx[a]], B = entries[stationIdx[a + 1]];
            const kk = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
            const arr = stationPairMap[kk] || [];
            const isDash = dashPairKeys.has(A.name + "|" + B.name);
            const runPts = [];
            arr.forEach(s => runPts.push(...s));
            if (isDash) {
                if (curSolid.length) { solidRuns.push(curSolid); curSolid = []; }
                if (!curDash) curDash = [];
                runPts.forEach(p => {
                    if (!curDash.length || curDash[curDash.length - 1] !== p) curDash.push(p);
                });
            } else {
                flushDash();
                runPts.forEach(p => curSolid.push(p));
            }
        }
        if (curSolid.length) solidRuns.push(curSolid);
        flushDash();
        let d = solidRuns.map(r => "M" + r.map(p => p.join(",")).join("L")).join("");
        if (dashRuns.length === 0 && flat.length >= 2) {
            d = "M" + flat.map(p => p.join(",")).join("L");
            if (isLoop) d += "Z";
        }

        pathData.push({
            key: dir.key,
            groupKey: dir.groupKey,
            displayName: dir.displayName,
            color: dir.color,
            lineId: dir.lineId,
            d: d,
            isFuture: false,
            strokeDasharray: 'none',
            strokeWidth: 1.2,
            opacity: 1.0,
            segmentTypes: dir.segmentTypes || [],
            dashed: dir.dashed === true,
            capsule: dir.capsule !== false,
            fareSystem: dir.fareSystem || 'metro',
            geometry: dir.geometry || '',
            effectiveStationNames: g.stationNames,
            smoothPoints: flat,
            pts: entries,
            entries: entries,
            segSamples: segSamples,
            stationSegSamples: stationSegSamples,
            stationPairMap: stationPairMap,
            coordinates: g.coordinates,
            services: services.get(dir.key) || []
        });

        // 虚线区间：单独成 path，共用同一份采样坐标
        dashRuns.forEach((run, i) => {
            pathData.push({
                key: dir.key + "#d" + i,
                groupKey: dir.groupKey,
                displayName: dir.displayName,
                color: dir.color,
                lineId: dir.lineId,
                d: "M" + run.map(p => p.join(",")).join("L"),
                isFuture: false,
                strokeDasharray: 'none',
                strokeWidth: 1.2,
                opacity: 1.0,
                segmentTypes: [],
                dashed: true,
                capsule: false,
                fareSystem: dir.fareSystem || 'metro',
                geometry: dir.geometry || '',
                effectiveStationNames: [],
                smoothPoints: run,
                pts: [], entries: [], segSamples: [], stationSegSamples: [],
                stationPairMap: {}, coordinates: [], services: []
            });
        });
    });

    // --- 13. 区域图层（已移除，不绘制区域信息） ---

    // --- 14. 背景图片图层（置于最底层，在区域图层之下） ---
    const backgrounds = data.backgrounds || [];
    if (backgrounds.length > 0) {
        const bgGroup = g.insert("g", ":first-child").attr("class", "backgrounds");
        backgrounds.forEach(bg => {
            if (!bg.Src || !bg.Bounds || bg.Bounds.length !== 4) return;
            const bx = xScale(bg.Bounds[0]);
            const by = yScale(bg.Bounds[3]);
            const bw = xScale(bg.Bounds[2]) - xScale(bg.Bounds[0]);
            const bh = yScale(bg.Bounds[1]) - yScale(bg.Bounds[3]);
            const mimeType = bg.Type === 'svg' ? 'image/svg+xml' : 'image/png';
            const href = `data:${mimeType};base64,${bg.Src}`;
            bgGroup.append("image")
                .attr("x", bx)
                .attr("y", by)
                .attr("width", Math.max(bw, 1))
                .attr("height", Math.max(bh, 1))
                .attr("href", href)
                .attr("preserveAspectRatio", "none")
                .attr("opacity", bg.Opacity != null ? bg.Opacity : 1)
                .attr("pointer-events", "none");
        });
    }

    // --- 15. 绘制线路 ---
    pathGroup = g.append("g").attr("class", "paths");
    pathElements = pathGroup.selectAll(".line-path")
        .data(pathData)
        .enter()
        .append("path")
        .attr("class", "line-path")
        .attr("d", d => d.d)
        .attr("stroke", d => d.color)
        .attr("stroke-width", 1.0)
        .attr("opacity", 1)
        .attr("data-group", d => d.groupKey)
        .attr("data-key", d => d.key)
        .attr("stroke-dasharray", d => d.dashed ? "3.5,2.2" : null);

    // --- 15.1 历史模式：这一档新通车的运营区段「长出来」 ---
    // 段级 diff 只能按站名集合判：direction 的 _h{i} 下标会随段数变化，比 id 会把
    // 没动过的段也当成新段。history.js 已经把生长计划放进 window.__historyGrow：
    //   all  = 整条从零长起
    //   tail = 老段是前缀（线路延长），只长接缝右边那截
    //   head = 老段是后缀（并线后补了西边一段），从接缝往左长
    // 两种局部生长的做法都是「用 dash 把老段那一截撑住，只让新的一截显形」，
    // 老段全程保持可见，不会闪。
    if (historyMode && window.__historyGrow && window.__historyGrow.length) {
        const plan = new Map(window.__historyGrow.map(p => [p.key, p]));
        pathElements.each(function () {
            const info = plan.get(this.getAttribute("data-key"));
            if (!info) return;
            let L = 0;
            try { L = this.getTotalLength(); } catch (e) { return; }
            if (!L) return;
            const el = d3.select(this);
            const f = Math.max(0, Math.min(1, info.f || 0));
            const junction = L * f;

            if (info.mode === 'tail') {
                // 可见区间 [0, junction] 是老段，一直亮着；dash 长度从 junction 涨到 L，
                // 看起来就是「从接缝往右长出去」。注意别用负 offset 去只显尾巴——
                // 那样会把老段一起藏掉（试过，整条线消失只剩一个红点）。
                el.attr("stroke-dasharray", junction + " " + L)
                    .attr("stroke-dashoffset", 0)
                    .transition().duration(380).ease(d3.easeCubicOut)
                    .attrTween("stroke-dasharray", () => t => (junction + (L - junction) * t) + " " + L)
                    .on("end interrupt", function () { resetDash(this); });
            } else if (info.mode === 'head') {
                // 可见区间从 [junction, L] 扩到 [0, L]
                el.attr("stroke-dasharray", (L - junction) + " " + L)
                    .attr("stroke-dashoffset", -junction)
                    .transition().duration(380).ease(d3.easeCubicOut)
                    .attrTween("stroke-dasharray", () => t => (L - junction * (1 - t)) + " " + L)
                    .attrTween("stroke-dashoffset", () => t => -(junction * (1 - t)))
                    .on("end interrupt", function () { resetDash(this); });
            } else {
                el.attr("stroke-dasharray", L + " " + L)
                    .attr("stroke-dashoffset", L)
                    .transition().duration(420).ease(d3.easeCubicOut)
                    .attr("stroke-dashoffset", 0)
                    .on("end interrupt", function () { resetDash(this); });
            }
        });
        window.__historyGrow = null;
    }

    // --- 16. 路段类型叠加层（高架/地面：参考官方图例「地上区间」的空心胶囊样式） ---
    // elevated / ground 画成「宽色底 + 浅色芯」胶囊，宽度明显大于地下实心线；
    // underground 不叠加（地下本来就是默认实心画法，无数据时也没有叠加层）。
    const segmentOverlayGroup = pathGroup.append("g").attr("class", "segment-overlay");

    /** 首帧宽度（updateStyles 之前）：按初始视角的主线宽换算。 */
    const ovInitial = r => pxAttr(lineStrokeScreenPx(1), 1) * r;

    // 叠加层内芯一律用「本线颜色的浅色调」，不用纯白：
    // 内芯若用线路本色，就跟下面的线色底完全同色、等于看不见；
    // 纯白则会把线路从中间劈断，看不出这段属于哪条线、还像断头。
    const OVERLAY_CORE_COLOR = '#FFFFFF';   // 取色失败时的兜底
    const OVERLAY_CORE_TINT = 0.5;          // 混入白色的比例：0=原色、1=纯白
    function tintOf(hex, t) {
        const c = d3.color(hex);
        if (!c) return OVERLAY_CORE_COLOR;
        const k = Math.max(0, Math.min(1, Number(t) || 0));
        const r = Math.round(c.r + (255 - c.r) * k);
        const g = Math.round(c.g + (255 - c.g) * k);
        const b = Math.round(c.b + (255 - c.b) * k);
        return 'rgb(' + r + ',' + g + ',' + b + ')';
    }

    // 按站对名取该站的采样点并拼成 path d（缺采样返回空串）。
    // r0/r1（可选，0~1）：沿 from→to 采样序列的比例位置，用来画「区间内某一段」
    // 的叠加层——例如朱辛庄站出站才入地、机场线进 T3 站前是高架。
    // 缺省 r0=0 / r1=1（整段）。
    function pairPathD(pd, fromName, toName, r0, r1) {
        if (!pd.stationPairMap) return "";
        const kk = fromName < toName ? fromName + "|" + toName : toName + "|" + fromName;
        const arrs = pd.stationPairMap[kk];
        if (!arrs || arrs.length === 0) return "";
        const flat = [];
        arrs.forEach(s => {
            if (flat.length === 0) flat.push(...s);
            else flat.push(...s.slice(1));
        });
        if (flat.length < 2) return "";
        const a = Math.max(0, Math.min(1, Number(r0) || 0));
        const b = Math.max(0, Math.min(1, (r1 == null || r1 === '') ? 1 : Number(r1)));
        if (a <= 0 && b >= 1) {
            return "M" + flat.map(p => p.join(",")).join("L");
        }
        // 切到 [a, b]：整数下标直接取，分数位置沿线段插值，避免断头错位
        const n = flat.length - 1;
        const pos = f => Math.max(0, Math.min(n, f * n));
        const lerp = idx => {
            const i0 = Math.floor(idx), i1 = Math.min(n, i0 + 1), t = idx - i0;
            const p0 = flat[i0], p1 = flat[i1];
            return [p0[0] + (p1[0] - p0[0]) * t, p0[1] + (p1[1] - p0[1]) * t];
        };
        const i0 = Math.ceil(pos(a)), i1 = Math.floor(pos(b));
        const out = [lerp(pos(a))];
        for (let i = i0; i <= i1; i++) out.push(flat[i]);
        out.push(lerp(pos(b)));
        return "M" + out.map(p => p.join(",")).join("L");
    }

    // 高架/地面区间按「连续 run」整条画，不要一站一段。
    // 以前每个相邻站对单独成一条 path，round 端点会在每个站鼓出一个圆，
    // 长高架（北京西郊线尤其明显）就被画成一串链条；两段圆头叠在一起还会挤出白斑。
    const ELEVATED_TYPES = { elevated: 1, ground: 1 };
    const pairKeyOf = (a, b) => (a < b ? a + "|" + b : b + "|" + a);

    pathData.forEach(pd => {
        const names = pd.effectiveStationNames || [];
        // 线级 capsule=false 或该方向要画虚线时，不叠高架/计费胶囊
        if (pd.capsule === false || pd.dashed) return;
        if (!pd.segmentTypes || pd.segmentTypes.length === 0 || names.length < 2) return;

        // 站对下标 -> 区间比例 [r0,r1]，null 表示整段
        const perPair = new Map();
        pd.segmentTypes.forEach(seg => {
            if (!seg || !seg.from || !seg.to) return;
            if (!ELEVATED_TYPES[(seg.type || '').toLowerCase()]) return;
            const i = names.indexOf(seg.from), j = names.indexOf(seg.to);
            if (i < 0 || j < 0 || Math.abs(i - j) !== 1) return;
            const hasR = seg.r0 != null || seg.r1 != null;
            const r0 = seg.r0 == null ? 0 : Number(seg.r0);
            const r1 = seg.r1 == null ? 1 : Number(seg.r1);
            const whole = (!hasR) || (r0 <= 0 && r1 >= 1);
            perPair.set(Math.min(i, j), whole ? null : [r0, r1]);
        });
        if (perPair.size === 0) return;
        // 整条线都是高架/地面时不再画「胶囊」：色底 + 浅色芯在细线宽下看起来
        // 就是两条平行线（大兴机场线整条高架，被误认成画了两遍）。
        if (perPair.size >= Math.max(1, names.length - 1)) return;

        // 记下来给「独立计费白芯」排除：高架胶囊已经画过的地方别再叠一层
        pd.__elevatedPairs = new Set();
        perPair.forEach((_, idx) => pd.__elevatedPairs.add(pairKeyOf(names[idx], names[idx + 1])));

        // 连续整段合并成一条 run；带 r0/r1 的半段天然断开，单独成 run
        const runs = [];
        let cur = null;
        for (let i = 0; i + 1 < names.length; i++) {
            if (!perPair.has(i)) {
                if (cur) { runs.push(cur); cur = null; }
                continue;
            }
            const r = perPair.get(i);
            if (r) {
                if (cur) { runs.push(cur); cur = null; }
                runs.push([{ i: i, r0: r[0], r1: r[1] }]);
                continue;
            }
            if (!cur) cur = [];
            cur.push({ i: i, r0: 0, r1: 1 });
        }
        if (cur) runs.push(cur);

        runs.forEach(run => {
            // 逐段取采样再首尾相接拼成一条 d，避免每段各自收一个圆头
            let d = "";
            run.forEach(p => {
                const segD = pairPathD(pd, names[p.i], names[p.i + 1], p.r0, p.r1);
                if (!segD) return;
                d += d ? segD.replace(/^M/, "L") : segD;
            });
            if (!d) return;
            segmentOverlayGroup.append("path")
                .datum(pd) // 绑定所属线路数据：updateStyles 高亮/路线模式会读 d.groupKey
                .attr("class", "segment-overlay-path ov-elev-casing")
                .attr("d", d)
                .attr("stroke", pd.color)
                .attr("stroke-width", ovInitial(ELEV_CASING_RATIO))
                .attr("fill", "none")
                .attr("opacity", pd.isFuture ? 0.45 : 0.85)
                .attr("stroke-linecap", "round")
                .attr("stroke-linejoin", "round")
                .attr("pointer-events", "none");
            segmentOverlayGroup.append("path")
                .datum(pd) // 同上：updateStyles 会读 d.groupKey
                .attr("class", "segment-overlay-path ov-elev-core")
                .attr("d", d)
                .attr("stroke", tintOf(pd.color, OVERLAY_CORE_TINT))
                .attr("stroke-width", ovInitial(ELEV_CORE_RATIO))
                .attr("fill", "none")
                .attr("opacity", pd.isFuture ? 0.4 : 0.85)
                .attr("stroke-linecap", "round")
                .attr("stroke-linejoin", "round")
                .attr("pointer-events", "none");
        });
    });

    // --- 16a. 独立计费段色芯（通用：price.specialLines 驱动，所有线路生效） ---
    // 独立计费区段（机场线 / 市郊铁路 / 有轨电车 / 磁浮等）画成「线色底 + 浅色芯」
    // 的轨道样式，与官方图例里「市郊铁路」的画法一致；内芯用本线颜色的浅色调，
    // 不用纯白——纯白会把线路打断成两截，看不出这段属于哪条线。
    const fareOverlayGroup = pathGroup.append("g").attr("class", "fare-overlay");
    (function buildFareOverlay() {
        const rules = (data.price && Array.isArray(data.price.specialLines)) ? data.price.specialLines : [];
        if (!rules.length) return;
        // lineId -> {all, segRanges:[[from,to]...]}
        const byLine = new Map();
        rules.forEach(rule => {
            if (!rule || !rule.line) return;
            let e = byLine.get(rule.line);
            if (!e) { e = { all: false, segRanges: [] }; byLine.set(rule.line, e); }
            if (rule.all) { e.all = true; }
            else if (rule.segment && rule.segment.from && rule.segment.to) {
                e.segRanges.push([rule.segment.from, rule.segment.to]);
            }
        });

        pathData.forEach(pd => {
            // 规则来源两处：price.specialLines 的区间/整线规则，以及整条线挂在
            // 非地铁计价系统上（fare_system != metro）——后者是 1.1.0 之后
            // 「独立计费」的主要表达方式，城际/市郊/有轨全靠它。
            let rule = byLine.get(pd.lineId);
            if (!rule && pd.fareSystem && pd.fareSystem !== 'metro') {
                rule = { all: true, segRanges: [] };
            }
            if (!rule) return;
            // 虚线方向 / 线级 capsule=false 不叠计费胶囊，否则实线会盖掉虚线
            if (pd.capsule === false || pd.dashed) return;
            const names = pd.effectiveStationNames;
            // 展开覆盖站对集合（all:true 整线；分段规则按 from..to 区间展开）
            const covered = new Set();
            if (rule.all) {
                for (let i = 0; i + 1 < names.length; i++) {
                    const A = names[i], B = names[i + 1];
                    covered.add(A < B ? A + "|" + B : B + "|" + A);
                }
            } else {
                rule.segRanges.forEach(([X, Y]) => {
                    const ix = names.indexOf(X), iy = names.indexOf(Y);
                    if (ix < 0 || iy < 0) return;
                    const lo = Math.min(ix, iy), hi = Math.max(ix, iy);
                    for (let i = lo; i < hi; i++) {
                        const A = names[i], B = names[i + 1];
                        covered.add(A < B ? A + "|" + B : B + "|" + A);
                    }
                });
            }
            if (covered.size === 0) return;
            // 整条线都独立计费时同理：不画胶囊，避免看起来像两条平行线
            if (covered.size >= Math.max(1, names.length - 1)) return;
            // 高架/地面胶囊已经画过的站对不再叠色芯——两套宽窄不同的胶囊叠在
            // 同一段上，端点错位会挤出一串白斑（西郊线既高架又独立计费，最容易撞上）
            if (pd.__elevatedPairs) {
                pd.__elevatedPairs.forEach(k => covered.delete(k));
                if (covered.size === 0) return;
            }
            // 相邻 covered 站对合并成连续 run，逐 run 画两条（色底 + 浅色芯）
            const coreColor = tintOf(pd.color, OVERLAY_CORE_TINT);
            const runs = [];
            let cur = [];
            const flush = () => { if (cur.length >= 2) runs.push(cur); cur = []; };
            for (let i = 0; i + 1 < names.length; i++) {
                const A = names[i], B = names[i + 1];
                const kk = A < B ? A + "|" + B : B + "|" + A;
                if (!covered.has(kk)) { flush(); continue; }
                const arrs = pd.stationPairMap ? pd.stationPairMap[kk] : null;
                if (arrs && arrs.length) {
                    arrs.forEach(s => {
                        if (cur.length === 0) cur.push(...s);
                        else cur.push(...s.slice(1));
                    });
                } else {
                    flush(); // 该站对缺采样（如缺站坐标），断开
                }
            }
            flush();
            runs.forEach(run => {
                const dd = "M" + run.map(p => p.join(",")).join("L");
                fareOverlayGroup.append("path")
                    .datum(pd) // 绑定所属线路数据：updateStyles 高亮/路线模式会读 d.groupKey
                    .attr("class", "fare-overlay-path ov-fare-casing")
                    .attr("d", dd)
                    .attr("stroke", pd.color)
                    .attr("stroke-width", ovInitial(FARE_CASING_RATIO))
                    .attr("fill", "none")
                    .attr("opacity", pd.isFuture ? 0.45 : 0.95)
                    .attr("stroke-linecap", "round")
                    .attr("stroke-linejoin", "round")
                    .attr("pointer-events", "none");
                fareOverlayGroup.append("path")
                    .datum(pd) // 同上：updateStyles 会读 d.groupKey
                    .attr("class", "fare-overlay-path ov-fare-core")
                    .attr("d", dd)
                    .attr("stroke", coreColor)
                    .attr("stroke-width", ovInitial(FARE_CORE_RATIO))
                    .attr("fill", "none")
                    .attr("opacity", pd.isFuture ? 0.4 : 0.9)
                    .attr("stroke-linecap", "round")
                    .attr("stroke-linejoin", "round")
                    .attr("pointer-events", "none");
            });
        });
    })();

    // --- 16b. 借道 / 贯通叠加层 ---
    // 只给「声明了 via_directions 的借道区段」画一条橙色细虚线，宽度明显小于主线（0.8~1.0），
    // 不改变线路本身的颜色和粗细。共线（黄色）叠加层已取消。
    const serviceOverlayGroup = pathGroup.append("g").attr("class", "service-overlay");
    pathData.forEach(pd => {
        const services = pd.services || [];
        if (services.length === 0) return;
        const names = pd.effectiveStationNames;
        if (!names || names.length < 2) return;

        services.forEach((kind, i) => {
            if (kind !== 'through') return;
            if (i + 1 >= names.length) return; // 环线闭合段不画叠加层

            const segD = pairPathD(pd, names[i], names[i + 1]);
            if (!segD) return;

            serviceOverlayGroup.append("path")
                .datum(pd) // 绑定所属线路数据：updateStyles 高亮/路线模式会读 d.groupKey
                .attr("class", "service-overlay-path")
                .attr("d", segD)
                .attr("stroke", "#FF7043")
                .attr("stroke-width", 0.22)
                .attr("stroke-dasharray", "0.4,0.3")
                .attr("fill", "none")
                .attr("opacity", 0.95)
                .attr("stroke-linecap", "round")
                .attr("stroke-linejoin", "round")
                .attr("pointer-events", "none");
        });
    });

    // --- 17. 站点（圆 + 标签） ---
    stationGroup = g.append("g").attr("class", "stations");

    // 换乘站形状：由各线在本站的坐标决定。
    // 2 点 → 中间一条短线；≥3 点 → 凸包。用「粗白描边 + 圆角」把线段/多边形
    // 膨胀成带圆角的白底图形，圆角半径 = 普通站点半径，放大时随坐标等比缩放。
    const shapePts = new Map();
    lineIdToGroupKey = new Map(rawDirections.map(d => [d.lineId, d.groupKey]));
    for (const dir of rawDirections) {
        if (!dir.visible) continue;
        const nms = dir.stationNames;
        for (let i = 0; i < nms.length; i++) {
            const nm = nms[i];
            // 过站不停（direction.station[].status=pending）不计入换乘形状：
            // 否则首都机场线望京南这类站会被画出白底换乘圈，看着像能换乘。
            const rawSt = dir.dirObj && dir.dirObj.station &&
                dir.dirObj.station.find(s => s.name === nm);
            if (rawSt && rawSt.status === 'pending') continue;
            const c = stationByName.get(nm);
            if (!c) continue;
            const p = i > 0 ? stationByName.get(nms[i - 1]) : null;
            const q = i + 1 < nms.length ? stationByName.get(nms[i + 1]) : null;
            let vx = 0, vy = 0;
            if (p) { vx += c.x - p.x; vy += c.y - p.y; }
            if (q) { vx += q.x - c.x; vy += q.y - c.y; }
            const n = Math.hypot(vx, vy);
            if (!n) continue;
            if (!shapePts.has(nm)) shapePts.set(nm, new Map());
            // 只取每条线在本站的站点坐标（有平台坐标就用平台坐标），
            // 凸包 = 这些站点点的闭包，不再额外加方向偏移点。
            const pc = getCoord(nm, dir.lineId);
            const pt = (pc && Math.hypot(pc.x - c.x, pc.y - c.y) > 0.1)
                ? [pc.x, pc.y]
                : [c.x, c.y];
            shapePts.get(nm).set(dir.lineId, [pt]);
        }
    }
    const shapePaths = [];
    for (const [nm, m] of shapePts) {
        if (m.size < 2) continue;
        const uniq = [];
        for (const arr of m.values()) {
            for (const pt of arr) {
                if (!uniq.some(q => Math.hypot(q[0] - pt[0], q[1] - pt[1]) < 0.2)) uniq.push(pt);
            }
        }
        // 所有线方向重合时退化成一个零长度骨架，仍然画一个小圆标记
        if (uniq.length < 2) {
            const st = stationByName.get(nm);
            if (!st) continue;
            shapePaths.push({ d: "M" + st.x + "," + st.y + "L" + st.x + "," + st.y, lines: Array.from(m.keys()) });
            continue;
        }
        // 各线平台点拉得太开（>3 屏幕 px，约几百米）时不画凸包，
        // 否则换乘标记会被拉成一根长胶囊（浦东机场 T1/T2 那种）。
        let spread = 0;
        for (let a = 0; a < uniq.length; a++) {
            for (let b = a + 1; b < uniq.length; b++) {
                spread = Math.max(spread, Math.hypot(uniq[a][0] - uniq[b][0], uniq[a][1] - uniq[b][1]));
            }
        }
        let dPath = "";
        if (uniq.length === 2) {
            dPath = "M" + uniq[0][0] + "," + uniq[0][1] + "L" + uniq[1][0] + "," + uniq[1][1];
        } else {
            const hull = d3.polygonHull(uniq);
            if (hull) dPath = "M" + hull.map(p => p.join(",")).join("L") + "Z";
        }
        if (dPath) shapePaths.push({ d: dPath, lines: Array.from(m.keys()) });
    }
    transferShapeGroup = stationGroup.append("g").attr("class", "transfer-shapes");
    const shapeGroup = transferShapeGroup;
    shapeGroup.selectAll("path.ts-outline")
        .data(shapePaths)
        .enter()
        .append("path")
        .attr("class", "ts-outline")
        .attr("d", s => s.d)
        .attr("fill", "#FFFFFF")
        .attr("stroke", "#666")
        .attr("stroke-width", stationRadiusScreenPx(1) * 3 + 3.6)
        .attr("vector-effect", "non-scaling-stroke")
        .attr("stroke-linecap", "round")
        .attr("stroke-linejoin", "round")
        .style("pointer-events", "none");
    shapeGroup.selectAll("path.ts-white")
        .data(shapePaths)
        .enter()
        .append("path")
        .attr("class", "ts-white")
        .attr("d", s => s.d)
        .attr("fill", "#FFFFFF")
        .attr("stroke", "#FFFFFF")
        .attr("stroke-width", stationRadiusScreenPx(1) * 3)
        .attr("vector-effect", "non-scaling-stroke")
        .attr("stroke-linecap", "round")
        .attr("stroke-linejoin", "round")
        .style("pointer-events", "none");

    function showStationHover(event, d) {
        if (!shouldRespondToEvent(d)) return;
        // 换乘标签只显示当前时间轴可见的线路：dir.visible 已按现在/未来模式算好
        // （未来方向在现在模式隐藏、将撤销方向在未来模式隐藏）。
        // 例：广州 10 号线（未来）开通前，岗顶的提示只显示 3 号线；未来模式下
        // 3 号线支线撤销后，岗顶只显示 10 号线。
        const nameSet = new Map();
        d.dirKeys.forEach(k => {
            const dir = rawDirections.find(di => di.key === k);
            if (dir && dir.visible && !nameSet.has(dir.displayName)) {
                nameSet.set(dir.displayName, dir.color);
            }
        });
        const sortedEntries = Array.from(nameSet.entries()).sort((a, b) => compareLineName(a[0], b[0]));

        let cardsHtml = '';
        sortedEntries.forEach(([displayName, color]) => {
            const textColor = getContrastTextColor(color);
            cardsHtml += `<span class="line-tag" style="background-color:${color}; color:${textColor};">${displayName}</span>`;
        });

        // 光标到浮窗的偏移放在 CSS 的 transform 里（scale 之后 translate），
        // 这样浮窗整体缩小时偏移量跟着一起缩，不会出现「小浮窗离光标很远」。
        const tooltip = d3.select("#tooltip");
        tooltip.select(".station-name").text(d.name);
        tooltip.select(".line-tag-container").html(cardsHtml);

        tooltip
            .style("opacity", 1)
            .style("left", event.pageX + "px")
            .style("top", event.pageY + "px");
    }

    stationCircles = stationGroup.selectAll(".station")
        .data(stationData)
        .enter()
        .append("circle")
        .attr("class", "station")
        .attr("cx", d => d.x)
        .attr("cy", d => d.y)
        .attr("r", d => pxAttr(stationRadiusOf(d, 1), 1))
        .attr("fill", d => {
            if (d.isTransfer) return "rgba(0,0,0,0)";
            // 非换乘站：取经过该站的第一条可见方向，用这条线的颜色绘制
            const key = d.dirKeys.find(k => {
                const di = rawDirections.find(x => x.key === k);
                return di && di.visible;
            }) || d.dirKeys[0];
            const dir = key ? rawDirections.find(di => di.key === key) : null;
            return dir ? dir.color : '#888';
        })
        .attr("stroke", "none")
        .attr("stroke-width", 0)
        .attr("opacity", 1.0)
        .style("cursor", "pointer")
        .on("mouseover", showStationHover)
        .on("mouseout", () => {
            d3.select("#tooltip").style("opacity", 0);
        })
        .on("click", (event, d) => {
            if (d.isFutureOnly) return;
            if (!shouldRespondToEvent(d)) return;
            if (historyMode) { historyFocusStation(d.name); return; }
            showStationInfo(d.name, d.dirKeys);
        });

    // 历史模式：三种 status 的画法（§09-2.6）
    // deferred = 暂缓开通：空心虚线圆 + 灰标签；closed = 临时停运：降饱和 + 空心加斜杠
    stationCircles
        .attr("class", d => "station" + (d.status ? " station-" + d.status : ""))
        .filter(d => d.status === "deferred")
        .attr("fill", "#ffffff")
        .attr("stroke", d => d.statusColor || "#888")
        .attr("stroke-width", 0.22)
        .attr("stroke-dasharray", "0.5,0.35");
    stationCircles
        .filter(d => d.status === "closed")
        .attr("fill", "#ffffff")
        .attr("stroke", d => d.statusColor || "#888")
        .attr("stroke-width", 0.22)
        .attr("opacity", 0.6);
    if (historyMode) {
        stationGroup.selectAll(".history-slash")
            .data(stationData.filter(d => d.status === "closed"))
            .enter()
            .append("line")
            .attr("class", "history-slash")
            .attr("x1", d => d.x - 0.18).attr("y1", d => d.y - 0.18)
            .attr("x2", d => d.x + 0.18).attr("y2", d => d.y + 0.18)
            .attr("stroke", "#666").attr("stroke-width", 0.1)
            .style("pointer-events", "none");
    }

    // 长按（触屏）
    let longPressTimer = null;
    stationCircles.on("touchstart", function(event) {
        const d = d3.select(this).datum();
        if (!shouldRespondToEvent(d)) {
            clearTimeout(longPressTimer);
            return;
        }
        longPressTimer = setTimeout(() => {
            // 历史模式不进规划：长按只弹站点信息，不再回调 Android 的「设为起点/终点」
            if (historyMode) {
                historyFocusStation(d.name);
            } else {
                showStationInfo(d.name, d.dirKeys);
                if (window.Android && window.Android.onStationLongClick) {
                    window.Android.onStationLongClick(d.name);
                }
            }
            event.preventDefault();
        }, 500);
    }).on("touchend", function() {
        clearTimeout(longPressTimer);
    }).on("touchmove", function() {
        clearTimeout(longPressTimer);
    });

    // 站点标签
    // 换乘站最后画：盖在普通站圆之上（不至于被邻近站/线压住）
    stationCircles.filter(d => d.isTransfer).raise();

    stationLabels = stationGroup.selectAll(".station-label")
        .data(stationData)
        .enter()
        .append("text")
        .attr("class", "station-label")
        .attr("x", d => d.x)
        .attr("y", d => d.y - pxAttr(labelScreenPx(1), 1))
        .attr("text-anchor", "middle")
        .attr("font-size", pxAttr(labelScreenPx(1), 1) + "px")
        .attr("fill", d => d.labelGray ? "#9AA0A6" : "#222")
        .attr("opacity", 1.0)
        .text(d => d.labelName)
        .style("font-family", "Microsoft YaHei, PingFang SC, sans-serif")
        .style("user-select", "none")
        .style("font-weight", "500");

    // 站名避让：换乘站先占位，其余站名压到别人的就整条不画。
    declutterLabels();

    // --- 18. 绘制平台坐标（虚线空心圆） ---
    // 只画「当前时间轴可见方向」经过的线路：丽泽商务区这类站，大兴机场线北延
    // 未开通时 platform_coords 里仍有 DXJ，但现在是没车的，不能画它的站台圆。
    const visibleLineIdsByStation = {};
    for (const dir of rawDirections) {
        if (!dir.visible) continue;
        for (const nm of dir.stationNames) {
            if (!visibleLineIdsByStation[nm]) visibleLineIdsByStation[nm] = new Set();
            visibleLineIdsByStation[nm].add(dir.lineId);
        }
    }
    const platformCoords = [];
    for (const [stationName, lineMap] of Object.entries(platformCoordLookup)) {
        const visibleIds = visibleLineIdsByStation[stationName];
        // 单线站：站点坐标已经落在线上，再画平台圆只会多一个圈
        if (visibleIds && visibleIds.size <= 1) continue;
        // 只有一条线有平台坐标时，这个圈孤立在站外 100~200 m，看着像多余的圆
        if (Object.keys(lineMap).length < 2) continue;
        for (const [lineId, coord] of Object.entries(lineMap)) {
            if (visibleIds && !visibleIds.has(lineId)) continue;
            const px = xScale(coord.lon);
            const py = yScale(coord.lat);
            platformCoords.push({ x: px, y: py, stationName, lineId });
        }
    }
    platformCircles = stationGroup.selectAll(".platform-coord")
        .data(platformCoords)
        .enter()
        .append("circle")
        .attr("class", "platform-coord")
        .attr("cx", d => d.x)
        .attr("cy", d => d.y)
        .attr("r", 0.2)
        .attr("fill", "transparent")
        .attr("stroke", "transparent")
        .attr("stroke-width", 0.06)
        // 完全不可见，只作为命中区域：悬停弹出该站的线路浮窗
        .style("pointer-events", "all")
        .on("mouseover", function (event, d) {
            const st = stationByName.get(d.stationName);
            if (st) showStationHover(event, st);
        })
        .on("mouseout", function () {
            d3.select("#tooltip").style("opacity", 0);
        });

    // --- 21. 临时图层（路径/高亮） ---
    tempLineGroup = g.insert('g', '.stations').attr("class", "temp-layer");

    // --- 22. 全局边界 ---
    // 历史模式下用**全部站点**的包围盒，而不是当前这一档的：
    // 1969 年只有一条横线，按它自己的包围盒去 cover 会瞬间放大到看不清；
    // 更要紧的是每换一档视野都跟着跳动，就看不出「线在长」了。
    if (stationData.length > 0) {
        const xs = stationData.map(d => d.x);
        const ys = stationData.map(d => d.y);
        globalBounds = {
            minX: Math.min(...xs), maxX: Math.max(...xs),
            minY: Math.min(...ys), maxY: Math.max(...ys)
        };
        // 历史模式：取景框跟着这一档走。
        //   - 宽度取「这一档自己的包围盒 +12% 边」，再用今天这张网的 15% 兜底，
        //     免得早期只有一条线时放大过猛；
        //   - 高度不跟着放大，只留一点点余量。给高度也设下限会出大问题：
        //     一条横线的包围盒高度接近 0，一旦把高度撑起来，contain 就会改成
        //     「按高度装下」，那条线为了迁就这个空旷的高框，会缩成屏幕中间的一小截。
        if (historyMode && historyFrameStations) {
            const frame = Object.entries(stations)
                .filter(([n]) => historyFrameStations.has(n))
                .map(([, st]) => ({ x: xScale(st.lon), y: yScale(st.lat) }));
            if (frame.length) {
                const fxs = frame.map(pt => pt.x), fys = frame.map(pt => pt.y);
                const todayW = (Math.max(...fxs) - Math.min(...fxs)) || 1;
                const tierW = globalBounds.maxX - globalBounds.minX;
                const tierH = globalBounds.maxY - globalBounds.minY;
                const fw = Math.max(tierW * 1.12, todayW * HISTORY_MIN_FRAME);
                const fh = Math.max(tierH * 1.12, fw / 3.5);
                const cx = (globalBounds.minX + globalBounds.maxX) / 2;
                const cy = (globalBounds.minY + globalBounds.maxY) / 2;
                globalBounds = {
                    minX: cx - fw / 2, maxX: cx + fw / 2,
                    minY: cy - fh / 2, maxY: cy + fh / 2
                };
            }
        }
    } else {
        globalBounds = { minX: 0, maxX: 1, minY: 0, maxY: 1 };
    }

    // --- 23. 初始状态（默认只显示换乘站） ---
    setAllMode();

    // --- 暴露全局对象供 Android 调用 ---
    window.__stationData = stationData;
    window.__mergedLines = mergedLines;
    window.__rawDirections = rawDirections;
    window.__highlightLine = highlightLine;
    window.__zoomToPoints = zoomToPoints;
    window.__drawTempLine = drawTempLine;
    window.__clearTempMode = clearTempMode;
    window.__setAllMode = setAllMode;
    window.__setRouteMode = setRouteMode;
    window.__tempLineGroup = tempLineGroup;
    window.__svg = svg;
    window.__zoom = zoomBehavior;
    window.__globalBounds = globalBounds;
    window.__metroData = data;
}

// ============================================================
//  交互函数（与 Android 共用）
// ============================================================
function shouldRespondToEvent(station) {
    // 交互命中测试与当前显示模式保持一致，避免隐藏线路仍响应点击。
    if (currentMode === 'all') {
        return true;
    }
    if (currentMode === 'highlight') {
        return station.dirKeys.some(k => {
            const gk = dirKeyToGroupKey.get(k);
            return gk === currentHighlightGroupKey;
        });
    }
    if (currentMode === 'route') {
        return routeStationSet.has(station.name);
    }
    return true;
}

function updateStyles(k) {
    // 所有尺寸走统一体系：目标屏幕 CSS px -> pxAttr() 换算成组内 attr
    //（含 DPR 对齐），字号/圆/线宽随 relK 次线性缩放。
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.1 : 1);
    // 叠加层宽度跟着主线走：放大/缩小、高亮收缩都同步，否则胶囊会脱离线宽
    refreshOverlayWidths(scaledWidth, isHighlight, dimFactor, highlightFactor, currentHighlightGroupKey);

    // 虚线方向：dash 长度跟线宽走，否则短于线宽会被糊成实线
    attrIfChanged(pathElements, "stroke-dasharray", d => {
        if (!d.dashed) return null;
        const w = (isHighlight && d.groupKey === currentHighlightGroupKey)
            ? scaledWidth * highlightFactor
            : (isHighlight ? scaledWidth * dimFactor : scaledWidth);
        return (w * 1) + "," + (w * 1);
    });

    // 线路样式
    attrIfChanged(pathElements, "stroke-width", d => {
        if (isHighlight && d.groupKey === currentHighlightGroupKey) {
            return scaledWidth * highlightFactor;
        } else if (isHighlight) {
            return scaledWidth * dimFactor;
        } else {
            return scaledWidth;
        }
    });
    pathElements
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.1;
            } else if (isRoute) {
                return 0.1;
            } else {
                return 1;
            }
        });

    // 站点圆
    attrIfChanged(stationCircles, "r", d => pxAttr(stationRadiusOf(d, k), k));
    stationCircles.attr("opacity", d => {
        // 现在/未来模式下，只被隐藏方向服务的站不画（例如未来线的规划站）
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        return 1;
    });

    // 平台坐标圆圈随缩放调整大小
    if (platformCircles) {
        platformCircles
            .attr("r", pxAttr(3, k))
            .attr("stroke-width", pxAttr(1, k));
    }

    // 换乘标记在只看某条线/路线模式时一并压到 10%
    if (transferShapeGroup) {
        // 只看某条线时：只保留这条线的换乘标记，其余压到 10%
        transferShapeGroup.selectAll("path").attr("opacity", s => {
            if (isRoute) return 0.1;
            if (isHighlight) {
                const has = ((s && s.lines) || []).some(lid =>
                    lineIdToGroupKey.get(lid) === currentHighlightGroupKey);
                return has ? 1 : 0.1;
            }
            return 1;
        });
    }

    // 临时图层
    tempLineGroup.selectAll(".temp-line")
        .attr("stroke-width", pxAttr(3, k));
    tempLineGroup.selectAll(".temp-marker")
        .attr("r", pxAttr(4, k));
    styleRouteLayer(k);
}

function applyStylesSmoothly(k) {
    // ---- 以下所有计算与 updateStyles 完全一致 ----
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    // 线路样式（与原来完全一样）
    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.1 : 1);
    // 叠加层宽度跟着主线走：放大/缩小、高亮收缩都同步，否则胶囊会脱离线宽
    refreshOverlayWidths(scaledWidth, isHighlight, dimFactor, highlightFactor, currentHighlightGroupKey);

    attrIfChanged(pathElements, "stroke-width", d => {
        if (isHighlight && d.groupKey === currentHighlightGroupKey) {
            return scaledWidth * highlightFactor;
        } else if (isHighlight) {
            return scaledWidth * dimFactor;
        } else {
            return scaledWidth;
        }
    });
    pathElements
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.1;
            } else if (isRoute) {
                return 0.1;
            } else {
                return 1;
            }
        });

    // 站点圆
    attrIfChanged(stationCircles, "r", d => pxAttr(stationRadiusOf(d, k), k));
    stationCircles.attr("opacity", d => {
        // 现在/未来模式下，只被隐藏方向服务的站不画（例如未来线的规划站）
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (!historyMode && !d.dirKeys.some(k => dirKeyVisible.has(k))) return 0;
        if (currentMode === 'all') {
            return 1;
        }
        if (isRoute) {
            return routeStationSet.has(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const visibleKeys = d.dirKeys.filter(k => dirKeyVisible.has(k));
            if (visibleKeys.length === 0) return 0;
            const belongs = visibleKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        return 1;
    });

    // 平台坐标圆圈随缩放调整大小
    if (platformCircles) {
        platformCircles
            .attr("r", pxAttr(3, k))
            .attr("stroke-width", pxAttr(1, k));
    }

    // 换乘标记在只看某条线/路线模式时一并压到 10%
    if (transferShapeGroup) {
        // 只看某条线时：只保留这条线的换乘标记，其余压到 10%
        transferShapeGroup.selectAll("path").attr("opacity", s => {
            if (isRoute) return 0.1;
            if (isHighlight) {
                const has = ((s && s.lines) || []).some(lid =>
                    lineIdToGroupKey.get(lid) === currentHighlightGroupKey);
                return has ? 1 : 0.1;
            }
            return 1;
        });
    }

    // 临时图层
    tempLineGroup.selectAll(".temp-line")
        .attr("stroke-width", pxAttr(3, k));
    tempLineGroup.selectAll(".temp-marker")
        .attr("r", pxAttr(4, k));
    styleRouteLayer(k);
}

function highlightLine(groupKey) {
    if (currentMode === 'highlight' && currentHighlightGroupKey === groupKey) {
        if (routeStationNames.length > 0) {
            setRouteMode();
        } else {
            setAllMode();
        }
        return;
    }

    currentMode = 'highlight';
    currentHighlightGroupKey = groupKey;
    tempLineGroup.selectAll("*").remove();

    const merged = mergedLines.find(m => m.displayName === groupKey);
    if (merged) {
        const points = merged.stationNames
            .map(name => {
                const found = stationByName.get(name);
                return found ? { x: found.x, y: found.y } : null;
            })
            .filter(p => p !== null);
        if (points.length > 0) {
            zoomToPoints(points);
        }
    }

    updateStyles(currentZoomK);
}

function setAllMode() {
    currentMode = 'all';
    currentHighlightGroupKey = 'all';
    tempLineGroup.selectAll("*").remove();
    // 退出路线模式必须把遮罩一起清掉，否则整张图会一直灰着
    if (window.__routeMaskG) {
        window.__routeMaskG.remove();
        window.__routeMaskG = null;
    }
    updateStyles(currentZoomK);
    zoomToPoints(null);
}

function setRouteMode() {
    if (routeStationNames.length > 0) {
        currentMode = 'route';
        currentHighlightGroupKey = 'all';
        drawTempLine(routeStationNames, true);
        updateStyles(currentZoomK);
    } else {
        setAllMode();
    }
}

function zoomToPoints(points) {
    let targetBounds;
    if (!points || points.length === 0) {
        targetBounds = globalBounds;
    } else {
        const xs = points.map(p => p.x);
        const ys = points.map(p => p.y);
        targetBounds = {
            minX: Math.min(...xs),
            maxX: Math.max(...xs),
            minY: Math.min(...ys),
            maxY: Math.max(...ys)
        };
    }
    if (!targetBounds) return;

    const { minX, maxX, minY, maxY } = targetBounds;
    const rangeX = maxX - minX || 1;
    const rangeY = maxY - minY || 1;
    const centerX = (minX + maxX) / 2;
    const centerY = (minY + maxY) / 2;

    const margin = 10;
    const w = window.innerWidth;
    const h = window.innerHeight;

    // 「看全图」把整张线网装进视野（contain），否则边缘站点会被切掉。
    const scaleX = (w - 2 * margin) / rangeX;
    const scaleY = (h - 2 * margin) / rangeY;
    const fitScale = Math.min(scaleX, scaleY, 10);

    const transform = d3.zoomIdentity
        .translate(w / 2 - centerX * fitScale, h / 2 - centerY * fitScale)
        .scale(fitScale);

    svg.transition().duration(500).call(zoomBehavior.transform, transform);
}

// ---------- 路径绘制（Android 调用） ----------
// 通用路线渲染：相邻站对查站对轨道索引取「规范化采样 + 线路色」，
// 逐段贴合真实轨道平滑绘制；同色相邻段合并；换乘站画白芯节点，
// 起终点画醒目白底节点。未匹配到线路的站对（异名虚拟换乘等）直线兜底。
const ROUTE_WIDTH = 1.4;
const ROUTE_ENDPOINT_R = 0.5;
const ROUTE_FALLBACK_COLOR = '#1A1A1A';

function flattenSampleArrays(arrs) {
    const flat = [];
    (arrs || []).forEach(s => {
        if (flat.length === 0) flat.push(...s);
        else flat.push(...s.slice(1));
    });
    return flat;
}

function renderRouteTrack(stationNames, isRestore) {
    if (!isRestore) {
        routeStationNames = stationNames.slice();
        routeStationSet = new Set(routeStationNames);
        currentMode = 'route';
        currentHighlightGroupKey = 'all';
    }
    if (tempLineGroup) tempLineGroup.selectAll("*").remove();

    // 路线模式：先给整张图盖一层半透明遮罩，再把路线画在遮罩之上。
    // 不依赖逐元素改 opacity，遮罩一盖，底图/线路/站点/站名都变淡。
    if (tempLineGroup) {
        const gRoot = tempLineGroup.node().parentNode;
        if (!window.__routeMaskG) {
            window.__routeMaskG = d3.select(gRoot).append("g").attr("class", "route-mask");
        }
        const mg = window.__routeMaskG;
        mg.selectAll("*").remove();
        const b = window.__globalBounds || { minX: 0, maxX: 1, minY: 0, maxY: 1 };
        // 遮罩比线网范围放大 3 倍，拖动时不会露出没盖住的空白
        const bw = Math.max(1, b.maxX - b.minX);
        const bh = Math.max(1, b.maxY - b.minY);
        mg.append("rect")
            .attr("x", b.minX - bw).attr("y", b.minY - bh)
            .attr("width", bw * 3)
            .attr("height", bh * 3)
            .attr("fill", "#F5F6F8")
            .attr("opacity", 0.9)
            .attr("pointer-events", "none");
        mg.raise();
        tempLineGroup.raise();
    }

    const found = [];
    (stationNames || []).forEach(name => {
        const st = stationByName.get(String(name).trim());
        if (st) found.push({ name: st.name, x: st.x, y: st.y, dirKeys: st.dirKeys });
    });

    if (found.length < 2) {
        console.warn('路径站点不足');
        if (!isRestore && routeStationNames.length > 0) {
            routeStationNames = [];
            routeStationSet = new Set();
            setAllMode();
        }
        return;
    }

    if (!isRestore) {
        zoomToPoints(found.map(p => ({ x: p.x, y: p.y })));
    }

    // 逐站对取轨道采样与线路色，相邻同色合并成 run
    const runs = [];
    let cur = null;
    const flushRun = () => {
        if (cur && cur.pts.length >= 2) runs.push(cur);
        cur = null;
    };
    let prevColor = null;
    // 记录每一站对实际走的线路（groupKey），用来判定「路线换乘点」
    const pairLines = [];
    for (let i = 0; i + 1 < found.length; i++) {
        const A = found[i], B = found[i + 1];
        const kk = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
        const rec = pairTrackIndex ? pairTrackIndex.get(kk) : null;
        let color = ROUTE_FALLBACK_COLOR;
        let lineKey = null;
        let pts = null;
        if (rec && rec.samples && rec.samples.length) {
            // 延续上一段的线路色（路线沿同一条线时不变色），否则取第一条候选
            const cand = rec.colors.find(c => c.color === prevColor) || rec.colors[0];
            color = cand.color;
            lineKey = cand.groupKey || null;
            pts = flattenSampleArrays(rec.samples);
            // 索引按字典序小→大存；路线反向走时要把采样倒过来，否则画成锯齿
            if (A.name > B.name) pts = pts.slice().reverse();
        }
        if (!pts || pts.length < 2) {
            // 没有任何线路直接连接这两个站 → 按虚拟换乘处理，画成灰色虚线（步行）
            flushRun();
            runs.push({ color: "#7A7A7A", pts: [[A.x, A.y], [B.x, B.y]], dashed: true });
            prevColor = null;
            pairLines.push(null);
            continue;
        } else if (window.__virtualPairs && window.__virtualPairs.has(kk)) {
            // 数据里声明的异名虚拟换乘：同样画成灰色虚线（步行）
            flushRun();
            runs.push({ color: "#7A7A7A", pts: pts.slice(), dashed: true });
            prevColor = null;
            pairLines.push(null);
            continue;
        } else if (cur && cur.color === color) {
            cur.pts.push(...pts.slice(1));
        } else {
            flushRun();
            cur = { color, pts: pts.slice() };
        }
        pairLines.push(lineKey);
        prevColor = color;
    }
    flushRun();

    // 路线换乘点：前后两段走的不是同一条线（且都不是步行段）
    found.forEach((p, i) => {
        p.isRouteTransfer = i > 0 && i < found.length - 1 &&
            !!pairLines[i - 1] && !!pairLines[i] && pairLines[i - 1] !== pairLines[i];
    });

    runs.forEach(run => {
        tempLineGroup.append("path")
            .attr("d", "M" + run.pts.map(p => p.join(",")).join("L"))
            .attr("class", "route-seg" + (run.dashed ? " route-walk" : ""))
            .attr("stroke", run.color)
            .attr("fill", "none")
            .attr("stroke-linecap", "round")
            .attr("stroke-linejoin", "round")
            .attr("pointer-events", "none");
        // 虚拟换乘（步行虚线）两端各画一个圈，表示从这里走出去/走进来
        if (run.dashed && run.pts.length >= 2) {
            [run.pts[0], run.pts[run.pts.length - 1]].forEach(pt => {
                tempLineGroup.append("circle")
                    .attr("cx", pt[0]).attr("cy", pt[1])
                    .attr("class", "route-walk-node")
                    .style("fill", "#FFFFFF")
                    .style("stroke", "#7A7A7A")
                    .style("pointer-events", "none");
            });
        }
    });

    // 节点：起终点醒目（白底深边大圆点），中途「路线换乘站」白芯小圆点
    found.forEach((p, idx) => {
        const isStart = idx === 0;
        const isFinish = idx === found.length - 1;
        if (isStart || isFinish) {
            tempLineGroup.append("circle")
                .attr("cx", p.x).attr("cy", p.y)
                .attr("class", "route-endpoint " + (isStart ? "route-start" : "route-end"))
                .style("fill", "#FFFFFF")
                .style("stroke", isStart ? "#2E7D32" : "#C62828")
                .style("pointer-events", "none");
            // 起点/终点在标记下方补一个带圆角矩形底色的文字标签
            const flagColor = isStart ? "#2E7D32" : "#C62828";
            const fk = currentZoomK || 1;
            tempLineGroup.append("rect")
                .datum(p)
                .attr("class", "route-flag-bg")
                .attr("x", p.x - pxAttr(15, fk))
                .attr("y", p.y + pxAttr(7, fk))
                .attr("width", pxAttr(30, fk))
                .attr("height", pxAttr(15, fk))
                .attr("rx", pxAttr(4, fk))
                .style("fill", "#FFFFFF")
                .style("stroke", flagColor)
                .style("stroke-width", pxAttr(1, fk))
                .style("pointer-events", "none");
            tempLineGroup.append("text")
                .datum(p)
                .attr("class", "route-flag")
                .attr("x", p.x)
                .attr("y", p.y + pxAttr(18, fk))
                .attr("text-anchor", "middle")
                .attr("font-size", pxAttr(10, fk) + "px")
                .attr("fill", flagColor)
                .style("pointer-events", "none")
                .text(isStart ? "起点" : "终点");
        } else if (p.isRouteTransfer) {
            tempLineGroup.append("circle")
                .attr("cx", p.x).attr("cy", p.y)
                .attr("class", "route-node")
                .style("fill", "#FFFFFF")
                .style("stroke", ROUTE_FALLBACK_COLOR)
                .style("pointer-events", "none");
        }
    });

    // 底图站名被遮罩压掉，这里在遮罩上方重新显示路线经过的站名
    const labelPx = pxAttr(labelScreenPx(currentZoomK), currentZoomK);
    tempLineGroup.selectAll("text.route-label")
        .data(found)
        .enter()
        .append("text")
        .attr("class", "route-label")
        .attr("x", d => d.x)
        .attr("y", d => d.y - pxAttr(labelScreenPx(currentZoomK), currentZoomK))
        .attr("text-anchor", "middle")
        .attr("font-size", labelPx + "px")
        .attr("fill", "#333")
        .style("pointer-events", "none")
        .text(d => d.name);

    // 和底图一样做站名避让：起终点优先、换乘站其次
    declutterRouteLabels();

    updateStyles(currentZoomK);
}

function drawTempLine(stationNames, isRestore = false) {
    // 临时路线独立于原始线路图层，清除时只需移除 tempLineGroup。
    renderRouteTrack(stationNames, isRestore);
}

// 路线高亮图层的随缩放样式（updateStyles / applyStylesSmoothly 共用）
function styleRouteLayer(k) {
    if (!tempLineGroup) return;
    const routeW = Math.min(Math.max(ROUTE_WIDTH / k, 0.4), ROUTE_WIDTH);
    tempLineGroup.selectAll(".route-seg").attr("stroke-width", routeW);
    tempLineGroup.selectAll(".route-walk")
        .attr("stroke-dasharray", pxAttr(4, k) + "," + pxAttr(3, k));
    tempLineGroup.selectAll(".route-walk-node")
        .attr("r", pxAttr(3.4, k))
        .style("stroke-width", pxAttr(1.5, k));
    // 起终点 / 换乘站标记按屏幕像素定尺寸，不再随缩放缩成一两个像素
    const endR = pxAttr(5.0, k);
    tempLineGroup.selectAll(".route-endpoint")
        .attr("r", endR)
        .style("stroke-width", pxAttr(2.2, k));
    const nodeR = pxAttr(3.6, k);
    tempLineGroup.selectAll(".route-node")
        .attr("r", nodeR)
        .style("stroke-width", pxAttr(1.5, k));
    // 起点/终点文字标签跟着缩放
    tempLineGroup.selectAll("rect.route-flag-bg")
        .attr("x", d => d.x - pxAttr(15, k))
        .attr("y", d => d.y + pxAttr(7, k))
        .attr("width", pxAttr(30, k))
        .attr("height", pxAttr(15, k))
        .attr("rx", pxAttr(4, k))
        .style("stroke-width", pxAttr(1, k));
    tempLineGroup.selectAll("text.route-flag")
        .attr("y", d => d.y + pxAttr(18, k))
        .attr("font-size", pxAttr(10, k) + "px");
    // 路线站名跟着缩放：字号/位置与底图站名同源
    const routeLabelPx = pxAttr(labelScreenPx(k), k);
    tempLineGroup.selectAll("text.route-label")
        .attr("font-size", routeLabelPx + "px")
        .attr("y", d => d.y - routeLabelPx);
}

function clearTempMode() {
    setAllMode();
}

// ---------- Android 注入接口 ----------
function loadDataFromAndroid(jsonData, mode, baseUrl) {
    // AndroidBridge 传入的值可能是对象，也可能是转义后的 JSON 字符串。
    // 第二个参数为显示模式：'future' = 未来模式，'now'（默认）= 现在模式。
    // 第三个参数为该 JSON 的地址（保留参数，兼容既有调用）。
    if (jsonData) {
        try {
            futureMode = (mode === 'future');
            let data = jsonData;
            if (typeof jsonData === 'string') {
                data = JSON.parse(jsonData);
            }
            console.log('数据解析成功，站点数:', Object.keys(data.stations).length, '模式:', futureMode ? '未来' : '现在');
            // 历史模式的兼容占位：历史线网功能已移除，这里只保留变量赋值避免 ReferenceError。
            historyBase = data;
            historyCfg = data.history || null;
            historyCanonCache = null;
            historyDates = [];
            historyIndex = -1;
            historyUpdateEntry();
            drawMap(data);
            if (window.Android && window.Android.onMapReady) {
                window.Android.onMapReady();
            }
        } catch (e) {
            console.error('加载失败:', e);
            showMapLoadError();
        }
    } else {
        showMapLoadError();
    }
}

function showMapLoadError() {
    const container = document.getElementById('container');
    let status = document.getElementById('loading');
    if (!status) {
        status = document.createElement('div');
        status.id = 'loading';
        status.setAttribute('role', 'status');
        container.appendChild(status);
    }
    status.style.display = 'block';
    status.textContent = '无法加载地图，请返回并选择有效的地图文件。';
}


// ---------- 重绘后需要回放的视图状态 ----------
// 转屏 / 进出全屏都会触发 resize，drawMap() 会重建 svg、g 和所有图层，
// 已经画好的红色路线和线路高亮会一起消失（用户看到的就是「转一下屏路线就没了」）。
// 这里记下 Android 最近一次下达的绘制指令，重绘完成后原样再执行一遍。
let lastViewCommand = null;

// ---------- Android 调用的其他接口 ----------
function drawPathFromAndroid(stationNames) {
    // Android 已完成路径搜索，这里按线路着色贴合轨道绘制路线高亮。
    console.log("drawPathFromAndroid 接收到:", stationNames);
    if (!stationNames || stationNames.length < 2) {
        console.warn('路径站点不足');
        return;
    }

    currentMode = 'route';
    currentHighlightGroupKey = 'all';
    routeStationNames = stationNames.slice();
    // 记下这次绘制，供 resize 后回放
    lastViewCommand = { kind: 'path', stations: stationNames.slice() };

    renderRouteTrack(stationNames, false);
}

function highlightLinesFromAndroid(lineIds) {
    // Java 侧传入线路 ID，前端转换成当前城市使用的 groupKey 后复用既有高亮逻辑。
    console.log("highlightLinesFromAndroid 接收到:", lineIds);
    if (!lineIds || lineIds.length === 0) {
        console.log("清除高亮");
        lastViewCommand = null;
        if (window.__setAllMode) {
            window.__setAllMode();
        }
        return;
    }
    if (!metroData) {
        console.warn("metroData 未初始化");
        return;
    }
    const lines = metroData.lines;
    const keyCity = metroData.key_city;
    const groupKeys = [];
    for (const id of lineIds) {
        const lineInfo = lines[id];
        if (!lineInfo) continue;
        const city = lineInfo.city || keyCity;
        const baseName = lineInfo.name || id;
        const groupKey = (city !== keyCity) ? city + baseName : baseName;
        groupKeys.push(groupKey);
        console.log("生成 groupKey:", groupKey);
    }
    if (groupKeys.length === 0) return;
    const firstGroupKey = groupKeys[0];
    console.log("调用 __highlightLine，参数:", firstGroupKey);
    // 记下这次高亮，供 resize 后回放
    lastViewCommand = { kind: 'lines', ids: lineIds.slice() };
    if (window.__highlightLine) {
        window.__highlightLine(firstGroupKey);
    }
}

function clearRouteFromAndroid() {
    lastViewCommand = null;
    window.__clearTempMode();
}

function zoomToStationsFromAndroid(stationNames) {
    const points = stationNames
        .map(name => stationData.find(d => d.name === name))
        .filter(p => p !== undefined)
        .map(p => ({ x: p.x, y: p.y }));
    if (points.length > 0) {
        window.__zoomToPoints(points);
    }
}

function zoomToLinesFromAndroid(lineIds) {
    // 线路缩放先收集该线路所有方向的站点，再交给统一的站点缩放函数计算边界。
    if (!metroData) return;
    const lines = metroData.lines;
    const allStations = new Set();
    for (const id of lineIds) {
        const lineInfo = lines[id];
        if (!lineInfo) continue;
        for (const dir of lineInfo.direction) {
            for (const st of dir.station) {
                allStations.add(st.name);
            }
        }
    }
    if (allStations.size > 0) {
        zoomToStationsFromAndroid(Array.from(allStations));
    }
}

function showErrorFromAndroid(msg) {
    alert('错误: ' + msg);
}

// ============================================================
//  信息面板（站点详情）
// ============================================================
function showStationInfo(name, dirKeys) {
    const panel = d3.select("#info-panel");
    const content = d3.select("#info-content");

    const lineMap = new Map();
    dirKeys.forEach(k => {
        const dir = rawDirections.find(d => d.key === k);
        if (dir) {
            if (!lineMap.has(dir.displayName)) {
                lineMap.set(dir.displayName, dir.color);
            }
        }
    });

    const sortedEntries = Array.from(lineMap.entries()).sort((a, b) => compareLineName(a[0], b[0]));

    let cardsHtml = '';
    sortedEntries.forEach(([displayName, color]) => {
        const textColor = getContrastTextColor(color);
        cardsHtml += `<span class="line-tag" style="background-color:${color}; color:${textColor};">${displayName}</span>`;
    });

    const count = sortedEntries.length;
    content.html(`
        <div><strong>${name}</strong></div>
        <div style="color:#666;font-size:12px;">途经线路 ${count} 条</div>
        <div class="line-tag-container">${cardsHtml}</div>
    `);
    panel.style("display", "block");
}

d3.select("#info-close").on("click", function() {
    d3.select("#info-panel").style("display", "none");
});

// ============================================================
//  窗口自适应
// ============================================================
let resizeTimer;
window.addEventListener('resize', () => {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => {
        if (!metroData) return;
        // drawMap 会把 svg / 图层全部重建，路线和高亮随之消失，重绘后补一次
        drawMap(metroData);
        replayViewCommand();
    }, 250);
});

/**
 * 重绘后把 Android 最近一次下达的绘制指令补上。
 *
 * <p>触发场景：转屏、进出全屏、WebView 尺寸变化——这些都会让 drawMap() 重建图层。
 * 指令本身由 drawPathFromAndroid / highlightLinesFromAndroid 记录，
 * 这里只负责按类型再执行一遍，所以不会出现「状态越滚越多」。</p>
 */
function replayViewCommand() {
    const cmd = lastViewCommand;
    if (!cmd) return;
    if (cmd.kind === 'path' && cmd.stations && cmd.stations.length >= 2) {
        drawPathFromAndroid(cmd.stations);
    } else if (cmd.kind === 'lines' && cmd.ids && cmd.ids.length > 0) {
        highlightLinesFromAndroid(cmd.ids);
    }
}

// ============================================================
//  暴露全局函数供 Android 调用
// ============================================================
window.loadDataFromAndroid = loadDataFromAndroid;
window.drawPathFromAndroid = drawPathFromAndroid;
window.highlightLinesFromAndroid = highlightLinesFromAndroid;
window.clearRouteFromAndroid = clearRouteFromAndroid;
window.zoomToStationsFromAndroid = zoomToStationsFromAndroid;
window.zoomToLinesFromAndroid = zoomToLinesFromAndroid;
window.showErrorFromAndroid = showErrorFromAndroid;

console.log('地图 HTML 已加载，等待 Android 注入数据');
