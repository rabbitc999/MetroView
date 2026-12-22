// ============================================================
//  基础工具与轨道几何
//  排序/亮度工具、Catmull-Rom 平滑曲线、Hermite 采样、轨道里程切片。
// ============================================================
// ============================================================
//  工具函数（排序 & 亮度）
// ============================================================
function extractPrefix(name: string): string {
    const match = name.match(/^\D*/);
    return match ? match[0] : '';
}

function extractLineNumber(name: string): number {
    const match = name.match(/\d+/);
    return match ? parseInt(match[0], 10) : -1;
}

function compareLineName(nameA: string, nameB: string): number {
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

function getContrastTextColor(hexColor: string): string {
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
function generateSmoothPoints(points: any, closed: boolean, segmentsPerSegment?: number): number[][] {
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
function directionTangents(pts: Point[], isLoop: boolean): Point[] {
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
function hermiteSample(A: Point, B: Point, ma: Point, mb: Point, seg: number): number[][] {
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
function geometryModeOf(dir: any, lineInfo?: any): string {
    const g = dir.geometry || (lineInfo && lineInfo.geometry);
    if (typeof g === 'string') return g;
    if (g && typeof g === 'object' && g.polyline) return 'polyline';
    return '';
}

/** 两个方向的站序是否互为镜像（同一条线只画一个方向的判据）。 */
function isMirrorStationSeq(a: string[] | null | undefined, b: string[] | null | undefined): boolean {
    if (!a || !b || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) {
        if (a[i] !== b[b.length - 1 - i]) return false;
    }
    return true;
}

/** 两点间大圆距离（km），与 tools/osm_tracks.py 的 hav_km 同口径。 */
function kmBetweenLonLat(a: LonLat, b: LonLat): number {
    const R = 6371.0088;
    const p1 = a[1] * Math.PI / 180, p2 = b[1] * Math.PI / 180;
    const dp = p2 - p1;
    const dl = (b[0] - a[0]) * Math.PI / 180;
    const h = Math.sin(dp / 2) * Math.sin(dp / 2) +
        Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
    return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
}

/** 轨道顶点的累计里程（km），缓存在 track 上。 */
function trackCumKm(track: any): number[] {
    if (track.__cd && track.__cd.length === track.path.length) return track.__cd;
    const cd = [0];
    for (let i = 1; i < track.path.length; i++) {
        cd.push(cd[i - 1] + kmBetweenLonLat(track.path[i - 1], track.path[i]));
    }
    track.__cd = cd;
    return cd;
}

/** 轨道上里程 km 处的经纬度（线性插值）。 */
function trackPointAtKm(track: any, km: number): number[] {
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
function trackSlicePoints(track: any, fromKm: number, toKm: number, isLoop: boolean): number[][] {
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

function sliceLinear(track: any, fromKm: number, toKm: number): number[][] {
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
