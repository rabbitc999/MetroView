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
/** 提取线路名里的非数字前缀，用于按线路名排序。 */
function extractPrefix(name) {
    const match = name.match(/^\D*/);
    return match ? match[0] : '';
}

/** 提取线路名中的数字编号。 */
function extractLineNumber(name) {
    const match = name.match(/\d+/);
    return match ? parseInt(match[0], 10) : -1;
}

/** 按前缀与编号排序线路名，保证 1/2/10 号线顺序自然。 */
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

/** 按背景色明暗返回黑或白，保证文字可读。 */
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
/** 把折线细分为平滑曲线采样点。 */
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
    /** 在线上按里程定位并返回插值后的坐标。 */
    const at = i => isLoop ? pts[(i + n) % n] : pts[Math.max(0, Math.min(n - 1, i))];
    for (let i = 0; i < n; i++) {
        const prev = at(i - 1), next = at(i + 1);
        m[i] = { x: (next.x - prev.x) / 2, y: (next.y - prev.y) / 2 };
    }
    if (!isLoop) {
        m[0] = { x: pts[1].x - pts[0].x, y: pts[1].y - pts[0].y };
        m[n - 1] = { x: pts[n - 1].x - pts[n - 2].x, y: pts[n - 1].y - pts[n - 2].y };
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
/** 当前设备像素比，用于把 CSS 像素换算成画布像素。 */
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
/** 标签的屏幕像素字号。 */
function labelScreenPx(k) {
    const px = Math.min(16, Math.max(6, LABEL_BASE_CSS * Math.pow(relK(k), 0.6)));
    return Math.min(18, px * historyLabelScale());
}

// 站点圆：总览 2.8 px，随缩放平方根增长，限制 1.5~4.5。
/** 站点圆点的屏幕像素半径。 */
function stationRadiusScreenPx(k) {
    return Math.min(4.5, Math.max(1.5, 2.8 * Math.sqrt(relK(k))));
}

// 线路描边：总览 2.2 px，随缩放平方根增长，限制 1.6~4；历史模式加粗。
/** 线路描边的屏幕像素宽度。 */
function lineStrokeScreenPx(k) {
    const px = Math.min(4, Math.max(1.6, 2.2 * Math.sqrt(relK(k))));
    return historyMode ? px * 2.4 : px;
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

// 用于存储渲染上下文
let svg, g, pathGroup, stationGroup, tempLineGroup;
let pathElements, stationCircles, stationLabels;
let platformCircles, expressStopCircles, routingCircles;
let zoomBehavior;
let stationData = [];
let rawDirections = [];
// 站对轨道索引（drawMap 每次重建）：无序站对名 -> {samples: [[x,y]...], colors: [{color, groupKey}]}
// 供路线绘制按相邻站对贴合轨道并取线路色。
let pairTrackIndex = new Map();
let mergedLines = [];
let dirKeyToGroupKey = new Map();

// 经纬度 → 地图坐标的线性投影，底图图层要复用它（这样瓦片和线网天然对齐）
let mapXScale = null;
let mapYScale = null;
let mapInnerSize = 0;
/** 当前地图是否带底图；决定「默认视角」和「看全图」用 cover 还是 contain。 */
let mapHasBasemap = false;

// ============================================================
//  底图图层（离线瓦片，方案见 doc/08）
// ============================================================
// 底图不是重绘出来的，而是一堆 <image> 放在线网下面、跟着同一个 zoom 变换走。
// 缩放停下后再按当前倍率重算瓦片层级，既能保持清晰，也不用每帧重建。
let basemapCfg = null;       // 由 JSON 的 basemap 字段解析而来
let basemapLayer = null;     // <g class="basemap">
let basemapTiles = new Map();// "z/x/y" → <image>，按需复用，避免重复加载
let basemapWanted = true;    // 用户开关
let basemapTimer = 0;
// 当前地图 JSON 的地址（Android 注入时传入）。basemap.dir 是相对它的路径，
// 所以 JSON 提到哪一层、底图目录跟着走就行。
let mapBaseUrl = document.baseURI;

// 瓦片是 GCJ-02 网格，线网坐标是 WGS-84；不换算底图会整体偏移几百米。
/**
 * WGS-84 → GCJ-02。
 *
 * 高德瓦片是 GCJ 坐标，不校正会整体偏 500 m 左右。
 *
 * **多项式入参必须先平移到「中国参考点 (105°E, 35°N)」附近**：`0.1 * x * x` 这一项
 * 如果直接喂 113 这样的绝对经度，会变成 1200 多的巨值，算出来的偏移比真实值大 3 倍
 * （北京 2.0 km / 广州 1.2 km），底图在屏幕上就是整体歪掉的。
 */
function basemapWgs2Gcj(lng, lat) {
    const a = 6378245.0, ee = 0.00669342162296594323;
    const outOfChina = lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271;
    if (outOfChina) return { lng: lng, lat: lat };
    const x = lng - 105.0;
    const y = lat - 35.0;
    const radLat = lat / 180.0 * Math.PI;
    let magic = Math.sin(radLat);
    magic = 1 - ee * magic * magic;
    const sqrtMagic = Math.sqrt(magic);
    let dLat0 = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x)) +
        (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0 +
        (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0 +
        (160.0 * Math.sin(y / 12.0 * Math.PI) + 320 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
    let dLng0 = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x)) +
        (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0 +
        (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0 +
        (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
    const dLat = (dLat0 * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * Math.PI);
    const dLng = (dLng0 * 180.0) / (a / sqrtMagic * Math.cos(radLat) * Math.PI);
    return { lng: lng + dLng, lat: lat + dLat };
}

/**
 * GCJ-02 → WGS-84。
 *
 * 偏移量随经纬度缓慢变化（城市范围内 50 m 量级），所以**按点求**，不要拿包围盒中心
 * 算一个常数顶全城——那是几百米级的误差来源。
 *
 * 反解用一次迭代近似：d(g) 与 d(w) 的差别是 1e-8 度量级，比一个像素小三个数量级。
 */
function basemapGcjToWgs(gLng, gLat) {
    const d = basemapWgs2Gcj(gLng, gLat);
    return { lng: gLng - (d.lng - gLng), lat: gLat - (d.lat - gLat) };
}

/** 瓦片坐标 → 线网坐标系下的经纬度（按配置决定要不要去 GCJ 偏移） */
function basemapTileToWgs(lon, lat) {
    return basemapCfg && basemapCfg.gcj ? basemapGcjToWgs(lon, lat) : { lng: lon, lat: lat };
}

/**
 * 手工纠偏量归一化。JSON 里写 `basemap.offset: [东移经度, 北移纬度]`，
 * 也接受 `{"lon":..,"lat":..}` 写法；单位是度，0.001° ≈ 100 m。
 */
function basemapNormalizeOffset(v) {
    if (!v) return [0, 0];
    if (Array.isArray(v) && v.length >= 2) {
        return [Number(v[0]) || 0, Number(v[1]) || 0];
    }
    if (typeof v === 'object') {
        return [Number(v.lon || v.dLon) || 0, Number(v.lat || v.dLat) || 0];
    }
    return [0, 0];
}

/** 解析 JSON 顶层的 basemap 字段；dir 相对当前页面解析，方便整包放进 assets。 */
function basemapParseCfg(data) {
    const raw = data && (data.basemap || (data.layout && data.layout.basemap));
    if (!raw || !raw.dir) return null;
    let base;
    try {
        base = new URL(String(raw.dir).replace(/\/?$/, '/'), mapBaseUrl || document.baseURI).href;
    } catch (e) {
        console.warn('底图目录解析失败:', raw.dir, e);
        return null;
    }
    return {
        base: base,
        zmin: raw.zmin || 10,
        zmax: raw.zmax || 14,
        ext: raw.ext || 'png',
        gcj: raw.source === 'amap',
        // 手工纠偏：底图整体往东/北挪多少度。瓦片源本身有系统性偏差（或者坐标是
        // 手绘/第三方拼的）时，用它把图对到线网上，不用改代码。
        offset: basemapNormalizeOffset(raw.offset),
        attribution: raw.attribution || ''
    };
}

/** 当前倍率下该用哪一层瓦片：让一块 256px 瓦片在屏幕上大约也是 256px */
function basemapZ() {
    if (!basemapCfg || !mapXScale) return 10;
    const dom = mapXScale.domain();
    const lonRange = dom[1] - dom[0];
    if (!lonRange || !mapInnerSize) return basemapCfg.zmin;
    const k = currentZoomK || 1;
    const z = Math.log2(360 * mapInnerSize * k / (256 * lonRange));
    // 向上取整：宁可让瓦片被缩小显示，也不要放大——放大会把细路网糊成一片灰
    return Math.max(basemapCfg.zmin, Math.min(basemapCfg.zmax, Math.ceil(z)));
}

/** 清掉图层和缓存（换城市 / 重绘时调用） */
function basemapReset() {
    if (basemapLayer) basemapLayer.remove();
    basemapLayer = null;
    basemapTiles.clear();
    basemapCfg = null;
}

/** 建图层：必须插在 g 的第一个孩子，才能压在线网下面 */
function basemapInit(data) {
    basemapReset();
    basemapCfg = basemapParseCfg(data);
    if (!basemapCfg || !g) return;
    basemapLayer = g.insert('g', ':first-child').attr('class', 'basemap');
    basemapUpdateButton();
    basemapRebuild();
}

/** 合并重建：一次缩放里只重建一帧 */
function basemapSchedule() {
    if (basemapTimer) clearTimeout(basemapTimer);
    basemapTimer = setTimeout(() => {
        basemapTimer = 0;
        basemapRebuild();
    }, 120);
}

/** 按当前视口和倍率，铺出需要的瓦片 */
function basemapRebuild() {
    if (!basemapLayer || !basemapCfg || !mapXScale || !svg) return;
    if (!basemapWanted) {
        basemapLayer.style('display', 'none');
        return;
    }
    basemapLayer.style('display', null);

    const z = basemapZ();
    const n = Math.pow(2, z);
    const t = d3.zoomTransform(svg.node());
    const k = t.k || 1;

    // 视口四角 → 地图坐标 → 经纬度
    const xa = (0 - t.x) / k, xb = (window.innerWidth - t.x) / k;
    const ya = (0 - t.y) / k, yb = (window.innerHeight - t.y) / k;
    const lonA = mapXScale.invert(Math.min(xa, xb));
    const lonB = mapXScale.invert(Math.max(xa, xb));
    const latA = mapYScale.invert(Math.min(ya, yb));
    const latB = mapYScale.invert(Math.max(ya, yb));
    const lonMin = Math.min(lonA, lonB), lonMax = Math.max(lonA, lonB);
    const latMin = Math.min(latA, latB), latMax = Math.max(latA, latB);

    /** 把经度换算为 Web Mercator 瓦片列号（浮点）。 */
    const lon2tx = lng => ((lng + 180) / 360) * n;
    /** 把纬度换算为 Web Mercator 瓦片行号（浮点）。 */
    const lat2ty = lat => {
        const s = Math.sin(Math.max(-85.05, Math.min(85.05, lat)) * Math.PI / 180);
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * n;
    };

    let tx0 = Math.floor(lon2tx(lonMin)), tx1 = Math.floor(lon2tx(lonMax));
    let ty0 = Math.floor(lat2ty(latMax)), ty1 = Math.floor(lat2ty(latMin));
    // 瓦片编号是 GCJ 坐标下的，视口边界是线网坐标（WGS），先换算再取整——
    // 直接用 WGS 取整会差 0.005° 左右，z13 下就是几十块瓦片，边缘会缺。
    if (basemapCfg.gcj) {
        const g0 = basemapWgs2Gcj(lonMin, latMax);
        const g1 = basemapWgs2Gcj(lonMax, latMin);
        tx0 = Math.floor(lon2tx(g0.lng));
        tx1 = Math.floor(lon2tx(g1.lng));
        ty0 = Math.floor(lat2ty(g0.lat));
        ty1 = Math.floor(lat2ty(g1.lat));
    }
    // 夹进有效范围，同时避免视口跑到城市外时去请求一堆不存在的瓦片
    tx0 = Math.max(0, tx0); tx1 = Math.min(n - 1, tx1);
    ty0 = Math.max(0, ty0); ty1 = Math.min(n - 1, ty1);
    if (tx1 < tx0 || ty1 < ty0) return;
    if ((tx1 - tx0 + 1) * (ty1 - ty0 + 1) > 64) {   // 兜底：算歪了就别铺
        console.warn('底图瓦片数异常，跳过本次绘制', z, tx0, tx1, ty0, ty1);
        return;
    }

    const offLon = basemapCfg.offset[0];
    const offLat = basemapCfg.offset[1];
    const need = new Set();

    for (let tx = tx0; tx <= tx1; tx++) {
        for (let ty = ty0; ty <= ty1; ty++) {
            const lonL = (tx / n) * 360 - 180;
            const lonR = ((tx + 1) / n) * 360 - 180;
            const latT = Math.atan(Math.sinh(Math.PI * (1 - 2 * ty / n))) * 180 / Math.PI;
            const latB = Math.atan(Math.sinh(Math.PI * (1 - 2 * (ty + 1) / n))) * 180 / Math.PI;

            // 瓦片四角各自换算回线网坐标（GCJ 偏移逐点算），再套手工纠偏，
            // 最后走同一套线性投影，和线网共用坐标系，天然对齐
            const p1 = basemapTileToWgs(lonL, latT);
            const p2 = basemapTileToWgs(lonR, latB);
            const x1 = mapXScale(p1.lng + offLon), x2 = mapXScale(p2.lng + offLon);
            const y1 = mapYScale(p1.lat + offLat), y2 = mapYScale(p2.lat + offLat);

            const key = z + '/' + tx + '/' + ty;
            need.add(key);
            let img = basemapTiles.get(key);
            if (!img) {
                img = basemapLayer.append('image')
                    .attr('class', 'basemap-tile')
                    .attr('preserveAspectRatio', 'none')
                    .attr('href', basemapCfg.base + z + '/' + tx + '/' + ty + '.' + basemapCfg.ext);
                basemapTiles.set(key, img);
            }
            img.attr('x', Math.min(x1, x2))
                .attr('y', Math.min(y1, y2))
                .attr('width', Math.abs(x2 - x1))
                .attr('height', Math.abs(y2 - y1));
        }
    }

    // 回收不再需要的瓦片
    for (const [key, el] of basemapTiles) {
        if (!need.has(key)) {
            el.remove();
            basemapTiles.delete(key);
        }
    }
}

/** 开关按钮状态 */
function basemapUpdateButton() {
    const btn = document.getElementById('basemap-toggle');
    if (!btn) return;
    btn.hidden = !basemapCfg;
    btn.setAttribute('aria-pressed', basemapWanted && basemapCfg ? 'true' : 'false');
    btn.classList.toggle('on', !!(basemapWanted && basemapCfg));
}

/** 切换底图显示。 */
function basemapToggle() {
    basemapWanted = !basemapWanted;
    try { localStorage.setItem('map.basemap', basemapWanted ? '1' : '0'); } catch (e) { /* 忽略 */ }
    mapHasBasemap = !!basemapCfg && basemapWanted;
    basemapUpdateButton();
    basemapRebuild();
    // 底图一开一关，四周留不留白就变了，重新按新语义取景一次
    zoomToPoints(null);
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
    // 在这里短路掉双轴判断，避免现网数据里的未来标记串进历史快照。
    if (historyMode) return true;
    const isFuture = dir.isFuture === true || dir.is_future === true;
    const isRemoved = dir.isFutureRemoved === true || dir.is_future_removed === true;
    if (isFuture) return futureMode === true;      // 未来方向仅未来模式显示
    if (isRemoved) return futureMode !== true;     // 将撤销方向仅现在模式显示
    return true;
}

// 缩放样式更新调度
let updateScheduled = false;
let pendingK = 1;
let styleUpdatePending = false;
let pendingZoomK = 1;

// 已开通站点集合（在 drawMap 中填充）
const activeStationSet = new Set();

// 数据字段保留「共线/贯通」用于识别，界面显示时去掉这些字样。
/** 统一线路显示名，去掉不影响识别的修饰。 */
function cleanLineDisplayName(name) {
    return (name || '').replace(/共线/g, '').replace(/贯通/g, '');
}

/** 把方向上的运营区间整理成可绘制的线段。 */
function serviceSegments(directions) {
    /** 生成无向边键，保证站点对顺序无关。 */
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
/** 主绘图入口：按当前数据渲染线网、站点与标注。 */
function drawMap(data) {
    metroData = data;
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
            const dirKey = lineId + '|' + idx;
            const city = dir.city || lineInfo.city || keyCity;
            const rawName = lineInfo.name || lineId;
            const baseName = cleanLineDisplayName(rawName) || rawName;
            const groupKey = (city !== keyCity) ? city + baseName : baseName;
            const displayName = groupKey;
            const color = lineInfo.color || '#888';
            const isLoop = dir.is_loop || false;
            const stationNames = dir.station.map(s => s.name);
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
                segmentTypes: dir.segment_types || [],
                // 中间轨道形状点（通用机制）：[{after: "站名", points: [[lon,lat],...]}]
                // 用于机场线分岔等真实线位整形；对向方向由 map.js 自动镜像。
                waypoints: dir.waypoints || [],
                // 编辑器扩展：站级切线覆盖 {站名: [dLon, dLat]}（度为单位的小向量）
                tangents: dir.tangents || null,
                expressStops: dir.express_stops || [],
                routings: dir.routings || []
            });

            stationNames.forEach(name => {
                if (!stationToDirKeys[name]) stationToDirKeys[name] = new Set();
                stationToDirKeys[name].add(dirKey);
            });
        });
    }

    // --- 2. 建立 dirKey → groupKey 映射 ---
    dirKeyToGroupKey = new Map();
    for (const dir of rawDirections) {
        dirKeyToGroupKey.set(dir.key, dir.groupKey);
    }

    // --- 3. 收集快车停靠站及其线路颜色 ---
    const expressColorByStation = {};
    const expressLinesByStation = {};
    rawDirections.forEach(dir => {
        if (!dir.expressStops || dir.expressStops.length === 0) return;
        dir.expressStops.forEach(name => {
            if (!expressColorByStation[name]) expressColorByStation[name] = [];
            if (!expressColorByStation[name].includes(dir.color)) expressColorByStation[name].push(dir.color);
            if (!expressLinesByStation[name]) expressLinesByStation[name] = [];
            if (!expressLinesByStation[name].some(e => e.color === dir.color)) {
                expressLinesByStation[name].push({ name: dir.displayName, color: dir.color });
            }
        });
    });

    // --- 4. 收集交路信息：站点 → 交路名称列表（含线路显示名） ---
    const routingByStation = {};
    rawDirections.forEach(dir => {
        if (!dir.routings || dir.routings.length === 0) return;
        dir.routings.forEach(routing => {
            if (!routing || !routing.name || !Array.isArray(routing.stations)) return;
            routing.stations.forEach(name => {
                if (!routingByStation[name]) routingByStation[name] = [];
                const label = dir.displayName + '·' + routing.name;
                if (!routingByStation[name].includes(label)) {
                    routingByStation[name].push({ text: label, color: dir.color });
                }
            });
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

    // 底图瓦片只覆盖城市 bbox，也就是和线网包围盒同样大的一块。
    // 所以「四周留白」其实是 bbox 之外没有瓦片的地方——只要有底图，就该放大到铺满。
    const rawBasemap = data.basemap || (data.layout && data.layout.basemap);
    const hasBasemap = !!(rawBasemap && rawBasemap.dir);
    // 注意这里要连「用户此刻开没开底图」一起看：关掉底图后四周是白纸，
    // 再按 cover 铺满就会把边缘站点裁掉（历史模式里 1969 那根线就是这么被切成半截的）。
    mapHasBasemap = hasBasemap && basemapWanted;

    // 经纬度用**同一个**像素比例（等比），再整体居中：
    //   - 等比才不会把路网/瓦片拉变形（两个轴各自铺满会让纵向比横向多出 10% 左右，瓦片是椭的）；
    //   - 有底图 → 取 max（cover，放大到填满，多出来的部分裁掉）；
    //     没底图 → 取 min（contain，整张线网必须都在视野里，不能切站）。
    const fitContain = Math.min((width - 2 * margin) / lonRange,
                                (height - 2 * margin) / latRange) * 0.94;
    const fitCover = Math.max(width / lonRange, height / latRange);
    const scale = hasBasemap ? fitCover : fitContain;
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

    // 底图图层复用这套投影：瓦片四角走同一对 scale，所以和线网天然对齐
    mapXScale = xScale;
    mapYScale = yScale;
    // basemapZ() 只拿它推瓦片层级，语义是「经度全跨度对应多少像素」，即绘制宽度
    mapInnerSize = drawW;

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
        .scaleExtent([0.001, 100])
        .on("zoom", (event) => {
            const transform = event.transform;
            g.attr("transform", transform);
            const k = transform.k;
            currentZoomK = k;
            pendingK = k;

            // 缩放停下后再换瓦片层级，避免每一帧都重建 <image>
            basemapSchedule();

            // 实时更新位置和大小（这些必须立即变化，否则视觉跳跃）
            const labelPx = pxAttr(labelScreenPx(k), k);
            stationLabels
                .attr("y", d => d.y - labelPx)
                .attr("font-size", labelPx + "px");

            stationCircles
                .attr("r", pxAttr(stationRadiusScreenPx(k), k));

            // 样式更新（透明度、宽度等）延迟合并
            if (!updateScheduled) {
                updateScheduled = true;
                requestAnimationFrame(() => {
                    updateScheduled = false;
                    applyStylesSmoothly(pendingK);
                });
            }
        });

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

    // --- 9.5 底图图层（离线瓦片）：插在 g 的最前面，压在一切线网之下 ---
    basemapInit(data);

    // --- 10. 构建平台坐标查找表（优先平台坐标绘制线路） ---
    const platformCoordLookup = {};
    for (const [stationName, stationInfo] of Object.entries(stations)) {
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
    /** 取某站某线路的展示坐标。 */
    function getCoord(stationName, lineId) {
        if (platformCoordLookup[stationName] && platformCoordLookup[stationName][lineId]) {
            const pc = platformCoordLookup[stationName][lineId];
            return { x: xScale(pc.lon), y: yScale(pc.lat) };
        } else {
            const st = stationData.find(d => d.name === stationName);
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

        return {
            name,
            // 历史模式：站点的非运营状态与当时的叫法（缺省即正常运营 / 用今名）
            status: historyStatusMap.get(name) || null,
            labelName: historyDisplayMap.get(name) || name,
            statusColor: historyStationColor(name),
            lon: info.lon,
            lat: info.lat,
            x: xScale(info.lon),
            y: yScale(info.lat),
            dirKeys: dirKeys,
            isActive: isActive,
            isFutureOnly: isFutureOnly,
            isTransfer: isTransfer,
            expressColors: expressColorByStation[name] || [],
            expressLines: expressLinesByStation[name] || [],
            routingInfos: routingByStation[name] || [],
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

    // --- 12.1 第一遍：可见方向的投影站序（含形状点）与切向量 ---

    // 编辑器扩展：站级切线覆盖。dir.tangents = {站名: [dLon, dLat]}，
    // 向量用经纬度小增量表达，按线性投影换算成绘制坐标向量后直接替换
    // 自动计算的切向量——幅值即曲线在该点的「出线力度」，方向即行进方向。
    /** 把用户设置的切线覆盖应用到曲线采样。 */
    function applyTangentOverrides(entries, dir) {
        const m = directionTangents(entries, isLoopOf(entries, dir));
        const ov = dir && dir.tangents;
        if (!ov || typeof ov !== 'object') return m;
        entries.forEach((e, i) => {
            const t = ov[e.name];
            if (!t || !Array.isArray(t) || t.length < 2) return;
            const st = stations[e.name];
            if (!st || typeof st.lon !== 'number') return;
            const p0 = { x: xScale(st.lon), y: yScale(st.lat) };
            const p1 = { x: xScale(st.lon + t[0]), y: yScale(st.lat + t[1]) };
            const vx = p1.x - p0.x, vy = p1.y - p0.y;
            if (vx || vy) m[i] = { x: vx, y: vy };
        });
        return m;
    }
    /** 判断方向是否为环线。 */
    function isLoopOf(entries, dir) {
        return !!(dir && dir.is_loop);
    }

    pairTrackIndex = new Map();
    const dirGeom = [];
    for (const dir of rawDirections) {
        if (!dir.visible) continue;
        const stationNames = dir.stationNames;
        if (stationNames.length < 2) continue;

        const coordinates = stationNames
            .map(name => {
                const coord = getCoord(name, dir.lineId);
                return coord ? { x: coord.x, y: coord.y } : null;
            });

        // 组装 entries：真实站 + 该站之后的 waypoints 形状点（带合成名，保证两侧镜像同名）
        const wps = dirWaypoints.get(dir.key) || [];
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
            tangents: applyTangentOverrides(entries, dir),
            isLoop,
            coordinates,
            stationNames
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
                e = { count: 0, maS: [0, 0], mbS: [0, 0], A: null, B: null, samples: null };
                segCache.set(key, e);
            }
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
        e.samples = hermiteSample(
            e.A, e.B,
            { x: e.maS[0] / e.count, y: e.maS[1] / e.count },
            { x: e.mbS[0] / e.count, y: e.mbS[1] / e.count },
            SEG_SAMPLES
        );
    });

    // 从缓存取某站对的采样点（按遍历方向摆正）
    /** 为一个区间生成绘制采样点。 */
    function segSamplesFor(A, B) {
        if (A.name === B.name) return null;
        const key = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
        const e = segCache.get(key);
        if (!e || !e.samples || e.samples.length === 0) return null;
        return (A.name < B.name) ? e.samples : e.samples.slice().reverse();
    }

    // --- 12.3 组装每个方向的路径与逐段采样 ---
    dirGeom.forEach(g => {
        const { dir, entries, isLoop } = g;
        const n = entries.length;
        const segSamples = [];        // 每个相邻条目（站/形状点）一段
        const flat = [];
        /** 把一段折线加入采样结果。 */
        const pushSeg = (A, B) => {
            const s = segSamplesFor(A, B);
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
                const s = segSamplesFor(entries[k], entries[k + 1]);
                if (s) arr.push(s);
            }
            stationSegSamples.push(arr);
            const A = entries[s1], B = entries[s2];
            const kk = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
            stationPairMap[kk] = arr;
            // 站对轨道索引：路线绘制按相邻站对直接取轨道与候选线路色
            if (arr.length) {
                let rec = pairTrackIndex.get(kk);
                if (!rec) {
                    rec = { samples: arr, colors: [] };
                    pairTrackIndex.set(kk, rec);
                }
                if (!rec.colors.some(c => c.color === dir.color)) {
                    rec.colors.push({ color: dir.color, groupKey: dir.groupKey });
                }
            }
        }

        let d = "";
        if (flat.length >= 2) {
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
        .attr("data-key", d => d.key);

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
    const ELEVATED_CASING_W = 1.55, ELEVATED_CORE_W = 0.7;
    const OVERLAY_CORE_COLOR = '#FFFFFF';

    // 按站对名取该站的采样点并拼成 path d（缺采样返回空串）。
    // r0/r1（可选，0~1）：沿 from→to 采样序列的比例位置，用来画「区间内某一段」
    // 的叠加层——例如朱辛庄站出站才入地、机场线进 T3 站前是高架。
    // 缺省 r0=0 / r1=1（整段）。
    /** 生成两站之间的 SVG 路径数据。 */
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
        /** 把采样下标限制在有效区间内。 */
        const pos = f => Math.max(0, Math.min(n, f * n));
        /** 在采样数组的两个相邻点之间线性插值。 */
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

    pathData.forEach(pd => {
        if (!pd.segmentTypes || pd.segmentTypes.length === 0) return;
        pd.segmentTypes.forEach(seg => {
            if (!seg || !seg.from || !seg.to) return;
            const segType = (seg.type || '').toLowerCase();
            if (segType !== 'elevated' && segType !== 'ground') return;
            const segD = pairPathD(pd, seg.from, seg.to, seg.r0, seg.r1);
            if (!segD) return;
            segmentOverlayGroup.append("path")
                .datum(pd) // 绑定所属线路数据：updateStyles 高亮/路线模式会读 d.groupKey
                .attr("class", "segment-overlay-path")
                .attr("d", segD)
                .attr("stroke", pd.color)
                .attr("stroke-width", ELEVATED_CASING_W)
                .attr("fill", "none")
                .attr("opacity", pd.isFuture ? 0.45 : 0.85)
                .attr("stroke-linecap", "round")
                .attr("stroke-linejoin", "round")
                .attr("pointer-events", "none");
            segmentOverlayGroup.append("path")
                .datum(pd) // 同上：updateStyles 会读 d.groupKey
                .attr("class", "segment-overlay-path")
                .attr("d", segD)
                .attr("stroke", OVERLAY_CORE_COLOR)
                .attr("stroke-width", ELEVATED_CORE_W)
                .attr("fill", "none")
                .attr("opacity", pd.isFuture ? 0.4 : 0.85)
                .attr("stroke-linecap", "round")
                .attr("stroke-linejoin", "round")
                .attr("pointer-events", "none");
        });
    });

    // --- 16a. 独立计费段白芯（通用：price.specialLines 驱动，所有线路生效） ---
    // 独立计费区段（机场线 / 市郊铁路 / 有轨电车 / 磁浮等）画成「线色底 + 白芯」
    // 的轨道样式，与官方图例里「市郊铁路」的画法一致。
    const fareOverlayGroup = pathGroup.append("g").attr("class", "fare-overlay");
    // 特殊票价覆盖层只展示特殊线路区间，普通阶梯票价不画，避免视觉噪声。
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

        const FARE_CASING_W = 1.4, FARE_CORE_W = 0.55;
        pathData.forEach(pd => {
            const rule = byLine.get(pd.lineId);
            if (!rule) return;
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
            // 相邻 covered 站对合并成连续 run，逐 run 画两条（色底 + 白芯）
            const runs = [];
            let cur = [];
            /** 把当前累积的区间写入结果并清空。 */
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
                    .attr("class", "fare-overlay-path")
                    .attr("d", dd)
                    .attr("stroke", pd.color)
                    .attr("stroke-width", FARE_CASING_W)
                    .attr("fill", "none")
                    .attr("opacity", pd.isFuture ? 0.45 : 0.95)
                    .attr("stroke-linecap", "round")
                    .attr("stroke-linejoin", "round")
                    .attr("pointer-events", "none");
                fareOverlayGroup.append("path")
                    .datum(pd) // 同上：updateStyles 会读 d.groupKey
                    .attr("class", "fare-overlay-path")
                    .attr("d", dd)
                    .attr("stroke", OVERLAY_CORE_COLOR)
                    .attr("stroke-width", FARE_CORE_W)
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

    stationCircles = stationGroup.selectAll(".station")
        .data(stationData)
        .enter()
        .append("circle")
        .attr("class", "station")
        .attr("cx", d => d.x)
        .attr("cy", d => d.y)
        .attr("r", pxAttr(stationRadiusScreenPx(1), 1))
        .attr("fill", d => {
            if (d.isTransfer) return "#FF45BB";
            if (d.dirKeys.length > 1) return "#FF4500";
            else if (d.dirKeys.length === 1) {
                const key = d.dirKeys[0];
                const dir = rawDirections.find(di => di.key === key);
                return dir ? dir.color : '#888';
            }
            return '#888';
        })
        .attr("stroke", "none")
        .attr("stroke-width", 0)
        .attr("opacity", 1.0)
        .style("cursor", "pointer")
        .on("mouseover", (event, d) => {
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
        })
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
    stationLabels = stationGroup.selectAll(".station-label")
        .data(stationData)
        .enter()
        .append("text")
        .attr("class", "station-label")
        .attr("x", d => d.x)
        .attr("y", d => d.y - pxAttr(labelScreenPx(1), 1))
        .attr("text-anchor", "middle")
        .attr("font-size", pxAttr(labelScreenPx(1), 1) + "px")
        .attr("fill", d => d.status ? "#9AA0A6" : "#222")
        .attr("opacity", 1.0)
        .text(d => d.labelName)
        .style("font-family", "Microsoft YaHei, PingFang SC, sans-serif")
        .style("user-select", "none")
        .style("font-weight", "500");

    // 站名避让：换乘站先占位，其余站名压到别人的就整条不画。
    declutterLabels();

    // --- 18. 绘制平台坐标（虚线空心圆） ---
    const platformCoords = [];
    for (const [stationName, lineMap] of Object.entries(platformCoordLookup)) {
        for (const [lineId, coord] of Object.entries(lineMap)) {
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
        .attr("fill", "none")
        .attr("stroke", "#999")
        .attr("stroke-width", 0.06)
        .style("pointer-events", "none");

    // --- 19. 快车停靠站标记（空心环，置于站点圆之上） ---
    expressStopCircles = stationGroup.selectAll(".express-stop")
        .data(stationData.filter(d => d.expressColors.length > 0))
        .enter()
        .append("circle")
        .attr("class", "express-stop")
        .attr("cx", d => d.x)
        .attr("cy", d => d.y)
        .attr("r", 0.25)
        .attr("fill", "#fff")
        .attr("fill-opacity", 0.9)
        .attr("stroke", d => d.expressColors[0])
        .attr("stroke-width", 0.08)
        .attr("data-station", d => d.name)
        .style("pointer-events", "none");

    // --- 20. 交路站点标记（虚线圆环，表示该站属于某交路） ---
    routingCircles = stationGroup.selectAll(".routing-stop")
        .data(stationData.filter(d => d.routingInfos.length > 0))
        .enter()
        .append("circle")
        .attr("class", "routing-stop")
        .attr("cx", d => d.x)
        .attr("cy", d => d.y)
        .attr("r", 0.25)
        .attr("fill", "none")
        .attr("stroke", d => d.routingInfos[0].color)
        .attr("stroke-width", 0.06)
        .attr("stroke-dasharray", "0.45,0.3")
        .attr("data-station", d => d.name)
        .style("pointer-events", "none");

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
    // 编辑器钩子：投影函数 + 规范化站表 + drawMap 完成回调
    window.__proj = { xScale, yScale, stations, width, height };
    if (window.__edHooks && typeof window.__edHooks.afterDraw === 'function') {
        window.__edHooks.afterDraw();
    }
}

// ============================================================
//  交互函数（与 Android 共用）
// ============================================================
/** 判断站点当前是否响应指针事件。 */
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
        return routeStationNames.includes(station.name);
    }
    return true;
}

/** 按当前模式批量更新图元样式。 */
function updateStyles(k) {
    // 所有尺寸走统一体系：目标屏幕 CSS px -> pxAttr() 换算成组内 attr
    //（含 DPR 对齐），字号/圆/线宽随 relK 次线性缩放。
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);
    const scaledRadius = pxAttr(stationRadiusScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.15 : 1);

    // 线路样式
    pathElements
        .attr("stroke-width", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return scaledWidth * highlightFactor;
            } else if (isHighlight) {
                return scaledWidth * dimFactor;
            } else {
                return scaledWidth;
            }
        })
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.15;
            } else if (isRoute) {
                return 0.15;
            } else {
                return 1;
            }
        });

    // 站点圆
    stationCircles.attr("r", scaledRadius);
    stationCircles.attr("opacity", d => {
        if (currentMode === 'all') {
            return d.isTransfer ? 1 : 0.5;
        }
        if (isHighlight) {
            const belongs = d.dirKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationNames.includes(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (currentMode === 'all') {
            return d.isTransfer ? 1 : 0.2;
        }
        if (isRoute) {
            return routeStationNames.includes(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const belongs = d.dirKeys.some(k => {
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

    // 快车停靠站标记（空心环）随缩放调整，保持屏幕尺寸稳定
    if (expressStopCircles) {
        expressStopCircles
            .attr("r", pxAttr(3.5, k))
            .attr("stroke-width", pxAttr(1.2, k))
            .attr("opacity", d => {
                if (currentMode === 'all') return 1;
                if (isHighlight) {
                    const belongs = d.dirKeys.some(k => {
                        const gk = dirKeyToGroupKey.get(k);
                        return gk === currentHighlightGroupKey;
                    });
                    return belongs ? 1 : 0;
                }
                if (isRoute) {
                    return routeStationNames.includes(d.name) ? 1 : 0;
                }
                return 1;
            });
    }

    // 交路站点标记（虚线圆环）随缩放调整，保持屏幕尺寸稳定
    if (routingCircles) {
        routingCircles
            .attr("r", pxAttr(3.5, k))
            .attr("stroke-width", pxAttr(1, k))
            .attr("opacity", d => {
                if (currentMode === 'all') return 1;
                if (isHighlight) {
                    const belongs = d.dirKeys.some(k => {
                        const gk = dirKeyToGroupKey.get(k);
                        return gk === currentHighlightGroupKey;
                    });
                    return belongs ? 1 : 0;
                }
                if (isRoute) {
                    return routeStationNames.includes(d.name) ? 1 : 0;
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

/** 节流调度样式更新。 */
function scheduleStyleUpdate(k) {
    // 缩放事件频率很高，合并到下一帧只执行一次样式更新。
    pendingZoomK = k;
    if (!styleUpdatePending) {
        styleUpdatePending = true;
        requestAnimationFrame(() => {
            styleUpdatePending = false;
            applyStylesSmoothly(pendingZoomK);
        });
    }
}

/** 平滑应用样式变化，避免闪烁。 */
function applyStylesSmoothly(k) {
    // ---- 以下所有计算与 updateStyles 完全一致 ----
    const highlightFactor = 0.5;
    const dimFactor = 0.4;

    const scaledWidth = pxAttr(lineStrokeScreenPx(k), k);
    const scaledRadius = pxAttr(stationRadiusScreenPx(k), k);

    const isHighlight = (currentMode === 'highlight');
    const isRoute = (currentMode === 'route');

    // 线路样式（与原来完全一样）
    pathGroup.selectAll(".service-overlay path, .segment-overlay path, .fare-overlay path")
        .attr("opacity", d => isRoute || (isHighlight && d.groupKey !== currentHighlightGroupKey) ? 0.15 : 1);

    pathElements
        .attr("stroke-width", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return scaledWidth * highlightFactor;
            } else if (isHighlight) {
                return scaledWidth * dimFactor;
            } else {
                return scaledWidth;
            }
        })
        .attr("opacity", d => {
            if (isHighlight && d.groupKey === currentHighlightGroupKey) {
                return 1;
            } else if (isHighlight) {
                return 0.15;
            } else if (isRoute) {
                return 0.15;
            } else {
                return 1;
            }
        });

    // 站点圆
    stationCircles.attr("r", scaledRadius);
    stationCircles.attr("opacity", d => {
        if (currentMode === 'all') {
            return d.isTransfer ? 1 : 0.5;
        }
        if (isHighlight) {
            const belongs = d.dirKeys.some(k => {
                const gk = dirKeyToGroupKey.get(k);
                return gk === currentHighlightGroupKey;
            });
            return belongs ? 1 : 0;
        }
        if (isRoute) {
            return routeStationNames.includes(d.name) ? 1 : 0;
        }
        return 1;
    });

    // 站点标签
    stationLabels.attr("opacity", d => {
        if (currentMode === 'all') {
            return d.isTransfer ? 1 : 0.2;
        }
        if (isRoute) {
            return routeStationNames.includes(d.name) ? 1 : 0;
        }
        if (isHighlight) {
            const belongs = d.dirKeys.some(k => {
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

    // 快车停靠站标记（空心环）随缩放调整，保持屏幕尺寸稳定
    if (expressStopCircles) {
        expressStopCircles
            .attr("r", pxAttr(3.5, k))
            .attr("stroke-width", pxAttr(1.2, k))
            .attr("opacity", d => {
                if (currentMode === 'all') return 1;
                if (isHighlight) {
                    const belongs = d.dirKeys.some(k => {
                        const gk = dirKeyToGroupKey.get(k);
                        return gk === currentHighlightGroupKey;
                    });
                    return belongs ? 1 : 0;
                }
                if (isRoute) {
                    return routeStationNames.includes(d.name) ? 1 : 0;
                }
                return 1;
            });
    }

    // 交路站点标记（虚线圆环）随缩放调整，保持屏幕尺寸稳定
    if (routingCircles) {
        routingCircles
            .attr("r", pxAttr(3.5, k))
            .attr("stroke-width", pxAttr(1, k))
            .attr("opacity", d => {
                if (currentMode === 'all') return 1;
                if (isHighlight) {
                    const belongs = d.dirKeys.some(k => {
                        const gk = dirKeyToGroupKey.get(k);
                        return gk === currentHighlightGroupKey;
                    });
                    return belongs ? 1 : 0;
                }
                if (isRoute) {
                    return routeStationNames.includes(d.name) ? 1 : 0;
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

/** 高亮指定线路并淡化其他线路。 */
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
                const found = stationData.find(d => d.name === name);
                return found ? { x: found.x, y: found.y } : null;
            })
            .filter(p => p !== null);
        if (points.length > 0) {
            zoomToPoints(points);
        }
    }

    updateStyles(currentZoomK);
}

/** 切换到全线路浏览模式。 */
function setAllMode() {
    currentMode = 'all';
    currentHighlightGroupKey = 'all';
    tempLineGroup.selectAll("*").remove();
    updateStyles(currentZoomK);
    zoomToPoints(null);
}

/** 切换到路线查询模式。 */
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

/** 缩放并平移视图以覆盖给定点集。 */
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

    // 「看全图」有两种语义：
    //   - 有底图：回到 drawMap 的铺满视角（cover）。globalBounds 就等于绘制区，
    //     所以 max 算出来的倍率正好是 1，等价于不做缩放——四周不会重新留白；
    //   - 没底图：必须把整张线网装进视野（contain），否则边缘站点会被切掉。
    const cover = (!points || points.length === 0) && mapHasBasemap;
    const scaleX = (cover ? w : w - 2 * margin) / rangeX;
    const scaleY = (cover ? h : h - 2 * margin) / rangeY;
    const fitScale = cover ? Math.max(scaleX, scaleY) : Math.min(scaleX, scaleY, 10);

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

/** 合并多段采样点，跳过相邻段的重复接缝点。 */
function flattenSampleArrays(arrs) {
    const flat = [];
    (arrs || []).forEach(s => {
        if (flat.length === 0) flat.push(...s);
        else flat.push(...s.slice(1));
    });
    return flat;
}

/** 按站点序列贴合轨道绘制路线高亮。 */
function renderRouteTrack(stationNames, isRestore) {
    if (!isRestore) {
        routeStationNames = stationNames.slice();
        currentMode = 'route';
        currentHighlightGroupKey = 'all';
    }
    if (tempLineGroup) tempLineGroup.selectAll("*").remove();

    const found = [];
    (stationNames || []).forEach(name => {
        const st = stationData.find(d => d.name.trim() === String(name).trim());
        if (st) found.push({ name: st.name, x: st.x, y: st.y, dirKeys: st.dirKeys });
    });

    if (found.length < 2) {
        console.warn('路径站点不足');
        if (!isRestore && routeStationNames.length > 0) {
            routeStationNames = [];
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
    /** 结束当前着色段，点数足够时写入结果。 */
    const flushRun = () => {
        if (cur && cur.pts.length >= 2) runs.push(cur);
        cur = null;
    };
    let prevColor = null;
    for (let i = 0; i + 1 < found.length; i++) {
        const A = found[i], B = found[i + 1];
        const kk = A.name < B.name ? A.name + "|" + B.name : B.name + "|" + A.name;
        const rec = pairTrackIndex ? pairTrackIndex.get(kk) : null;
        let color = ROUTE_FALLBACK_COLOR;
        let pts = null;
        if (rec && rec.samples && rec.samples.length) {
            // 延续上一段的线路色（路线沿同一条线时不变色），否则取第一条候选
            const cand = rec.colors.find(c => c.color === prevColor) || rec.colors[0];
            color = cand.color;
            pts = flattenSampleArrays(rec.samples);
        }
        if (!pts || pts.length < 2) {
            // 兜底：无站对采样（异名站虚拟换乘 / 缺坐标）——直线段
            pts = [[A.x, A.y], [B.x, B.y]];
            flushRun();
            cur = { color, pts };
        } else if (cur && cur.color === color) {
            cur.pts.push(...pts.slice(1));
        } else {
            flushRun();
            cur = { color, pts: pts.slice() };
        }
        prevColor = color;
    }
    flushRun();

    runs.forEach(run => {
        tempLineGroup.append("path")
            .attr("d", "M" + run.pts.map(p => p.join(",")).join("L"))
            .attr("class", "route-seg")
            .attr("stroke", run.color)
            .attr("fill", "none")
            .attr("stroke-linecap", "round")
            .attr("stroke-linejoin", "round")
            .attr("pointer-events", "none");
    });

    // 节点：起终点醒目（白底深边大圆点），中途换乘站白芯小圆点
    found.forEach((p, idx) => {
        const isEnd = idx === 0 || idx === found.length - 1;
        const isTransfer = p.dirKeys && p.dirKeys.length > 1;
        if (isEnd) {
            tempLineGroup.append("circle")
                .attr("cx", p.x).attr("cy", p.y)
                .attr("class", "route-endpoint")
                .style("fill", "#FFFFFF")
                .style("stroke", ROUTE_FALLBACK_COLOR)
                .style("pointer-events", "none");
        } else if (isTransfer) {
            tempLineGroup.append("circle")
                .attr("cx", p.x).attr("cy", p.y)
                .attr("class", "route-node")
                .style("fill", "#FFFFFF")
                .style("stroke", ROUTE_FALLBACK_COLOR)
                .style("pointer-events", "none");
        }
    });

    updateStyles(currentZoomK);
}

/** 绘制临时路线；独立于原线路图层，便于整层清除。 */
function drawTempLine(stationNames, isRestore = false) {
    // 临时路线独立于原始线路图层，清除时只需移除 tempLineGroup。
    renderRouteTrack(stationNames, isRestore);
}

// 路线高亮图层的随缩放样式（updateStyles / applyStylesSmoothly 共用）
/** 按当前缩放级别调整路线图层的描边与端点尺寸。 */
function styleRouteLayer(k) {
    if (!tempLineGroup) return;
    const routeW = Math.min(Math.max(ROUTE_WIDTH / k, 0.4), ROUTE_WIDTH);
    tempLineGroup.selectAll(".route-seg").attr("stroke-width", routeW);
    const endR = Math.min(Math.max(ROUTE_ENDPOINT_R / k, 0.3), ROUTE_ENDPOINT_R);
    tempLineGroup.selectAll(".route-endpoint")
        .attr("r", endR)
        .style("stroke-width", Math.max(endR * 0.3, 0.06));
    const nodeR = Math.min(Math.max(0.26 / k, 0.12), 0.26);
    tempLineGroup.selectAll(".route-node")
        .attr("r", nodeR)
        .style("stroke-width", Math.max(nodeR * 0.4, 0.04));
}

/** 清除临时路线并回到全线路浏览模式。 */
function clearTempMode() {
    setAllMode();
}

// ---------- Android 注入接口 ----------
/** 接收 Android 注入的地图 JSON、显示模式与资源基址并渲染。 */
function loadDataFromAndroid(jsonData, mode, baseUrl) {
    // AndroidBridge 传入的值可能是对象，也可能是转义后的 JSON 字符串。
    // 第二个参数为显示模式：'future' = 未来模式，'now'（默认）= 现在模式。
    // 第三个参数为该 JSON 的地址，用来解析 basemap.dir（可选）。
    const controls = document.getElementById('map-controls');
    controls.hidden = true;
    if (baseUrl) mapBaseUrl = baseUrl;
    if (jsonData) {
        try {
            futureMode = (mode === 'future');
            let data = jsonData;
            if (typeof jsonData === 'string') {
                data = JSON.parse(jsonData);
            }
            console.log('数据解析成功，站点数:', Object.keys(data.stations).length, '模式:', futureMode ? '未来' : '现在');
            // 历史模式需要「现网全量」当底：坐标 stations[]、basemap、规范站序都从这里取。
            // 每次重绘只换 lines，不换这份底，所以退出历史模式能原样还原。
            historyBase = data;
            historyCfg = data.history || null;
            historyCanonCache = null;
            historyDates = [];
            historyIndex = -1;
            historyUpdateEntry();
            drawMap(data);
            controls.hidden = false;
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

/** 地图加载失败时显示可读的错误提示。 */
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

// 底图开关：记住上次选择，默认开
(function initBasemapToggle() {
    try {
        const saved = localStorage.getItem('map.basemap');
        if (saved === '0') basemapWanted = false;
    } catch (e) { /* WebView 关了 storage 就用默认值 */ }
    const btn = document.getElementById('basemap-toggle');
    if (btn) btn.addEventListener('click', basemapToggle);
})();


// ---------- 重绘后需要回放的视图状态 ----------
// 转屏 / 进出全屏都会触发 resize，drawMap() 会重建 svg、g 和所有图层，
// 已经画好的红色路线和线路高亮会一起消失（用户看到的就是「转一下屏路线就没了」）。
// 这里记下 Android 最近一次下达的绘制指令，重绘完成后原样再执行一遍。
let lastViewCommand = null;

// ---------- Android 调用的其他接口 ----------
/** 按 Android 已算好的站点序列绘制路线。 */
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

/** 把 Android 传入的线路 ID 转成前端 groupKey 后高亮。 */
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

/** 清除 Android 注入的路线高亮。 */
function clearRouteFromAndroid() {
    lastViewCommand = null;
    window.__clearTempMode();
}

/** 把视图缩放到给定站点集合。 */
function zoomToStationsFromAndroid(stationNames) {
    const points = stationNames
        .map(name => stationData.find(d => d.name === name))
        .filter(p => p !== undefined)
        .map(p => ({ x: p.x, y: p.y }));
    if (points.length > 0) {
        window.__zoomToPoints(points);
    }
}

/** 把视图缩放到给定线路覆盖的全部站点。 */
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

/** 把 Android 传来的错误文本显示给用户。 */
function showErrorFromAndroid(msg) {
    alert('错误: ' + msg);
}

// ============================================================
//  信息面板（站点详情）
// ============================================================
/** 在信息面板展示某站所属线路与方向。 */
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
