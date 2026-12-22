// ============================================================
//  尺寸体系与站名避让
//  DPI + 缩放决定屏幕尺寸；站名/路线标签避让。
// ============================================================
/** 目标屏幕 CSS px -> 组内 attr（含 DPR 物理像素对齐）。 */
function pxAttr(screenPx: number, k: number): number {
    const dpr = DPR();
    return Math.round(screenPx * dpr) / dpr / (k || 1);
}

/** 相对初始视角的缩放倍率。 */
function relK(k: number): number {
    return Math.max(1e-6, (k || 1) / kFit);
}

// 站名：总览基准 10 CSS px，随缩放次线性增长（^0.6），限制在 6~16；
// 历史模式稀疏档位再放大（封顶 18，密集档不放大）。
const LABEL_BASE_CSS: number = 10;
function labelScreenPx(k: number): number {
    const px = Math.min(16, Math.max(6, LABEL_BASE_CSS * Math.pow(relK(k), 0.6)));
    return Math.min(18, px * historyLabelScale());
}

// 只有值真的变了才写 DOM。
// 缩放时每帧都会给 1500 个站圆、1500 个站名、上百条线路重设一遍属性，
// 而 pxAttr 取整后大部分值其实没变——无谓的 setAttribute 会触发样式重算，
// 是低端机上缩放卡顿的主要来源。
const __attrCache: WeakMap<Element, Record<string, any>> = new WeakMap();
function attrIfChanged(selection: any, name: string, compute: any): void {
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
function stationRadiusScreenPx(k: number): number {
    return Math.min(4.5, Math.max(1.5, 2.8 * Math.sqrt(relK(k))));
}

/**
 * 单个站的实际半径：再压一道「最近邻站距的 40%」。
 * 中心城区站距小，圆会连成色带；郊区站距大，一律走原值。
 */
function stationRadiusOf(d: StationRender, k: number): number {
    const base = stationRadiusScreenPx(k);
    const r = (!d || !d.nn || !isFinite(d.nn))
        ? base
        : Math.max(1.1, Math.min(base, d.nn * k * 0.4));
    return r;
}

// 线路描边：总览 2.2 px，随缩放平方根增长，限制 1.6~4；历史模式加粗。
function lineStrokeScreenPx(k: number): number {
    const px = Math.min(4, Math.max(1.6, 2.2 * Math.sqrt(relK(k))));
    return historyMode ? px * 2.4 : px;
}

// 叠加层（高架/地面胶囊、独立计费轨道）宽度一律取「主线的倍数」，并随缩放实时重算。
// 以前是写死的用户单位 1.55 / 0.7：主线按屏幕 px 反算 stroke-width，放大到 k≈6 时
// 主线只有 4px、胶囊却变成 10px，整条高架糊成一条半透明色带，端点圆头也放大成一串圆点。
// 倍数与 LineMapView 的 10.5/8、5/8、9/8、4/8 对齐，保证两套渲染一致。
const ELEV_CASING_RATIO: number = 1.31, ELEV_CORE_RATIO: number = 0.63;
const FARE_CASING_RATIO: number = 1.13, FARE_CORE_RATIO: number = 0.5;

/** 按当前缩放刷新叠加层宽度：与主线同源（同缩放系数、同高亮收缩）。 */
// 叠加层选择集缓存：每帧都 selectAll 一次要走 Sizzle 选择器 + 遍历，
// 而叠加层只在 drawMap 里建一次，缓存下来直接用。
let ovSelections: any = null;
function overlaySelections(): any {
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

function refreshOverlayWidths(scaledWidth: number, isHighlight: boolean, dimFactor: number, highlightFactor: number, groupKey: string): void {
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
function declutterLabels(): void {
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
let lastDeclutterK: number = 0;
let declutterTimer: ReturnType<typeof setTimeout> | null = null;
function scheduleDeclutter(): void {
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
function declutterRouteLabels(): void {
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
function resetDash(node: Element): void {
    d3.select(node).attr("stroke-dasharray", null).attr("stroke-dashoffset", null);
}
