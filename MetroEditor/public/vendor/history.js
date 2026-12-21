// ============================================================
//  历史时间轴
//  只存 CRUD 差量，快照在运行时推导，磁盘上没有「每档一份全量」。
//  设计：doc/09-历史时间轴方案.md  §2.3 / §4 / §5 / §6
//
//  由 HistoryActivity（独立页面）驱动：SeekBar 选档 -> historySetDate(iso)
//  -> 推导快照 -> 复用 drawMap 渲染 -> onHistoryStats 回传统计与站点清单。
// ============================================================
let historyBase = null;          // 现网全量 JSON（坐标 / basemap / 规范站序都从这里取）
let historyCfg = null;           // data.history
let historyMode = false;
let historyCanonCache = null;
let historyDates = [];           // 有事件的日期，升序去重
let historyIndex = -1;
let historySnapshot = null;
let historyDebounceTimer = 0;
let historyPrevBasemap = null;   // 进历史前用户的底图偏好，退出时还原
let historyFrameStations = null;   // 「今天这张网」的站点集合，用来定取景框
// 上一档的线网（用于算「这一档哪一截是新长出来的」）。
// null = 还没渲染过：此时不播生长动画，免得一进页面 26 条线一起长。
let historyPrevLines = null;
// 每一档的线网总里程（km），进历史模式时一次算齐；给时间轴上的里程曲线和统计行用
let historyKmSeries = null;

// 这三个是「当前这一档」的渲染辅助表，drawMap 建站点时会读
let historyStatusMap = new Map();    // 站名 -> deferred / closed
let historyDisplayMap = new Map();   // 站名 -> 当时的叫法
let historyColorMap = new Map();     // 站名 -> 线色（画空心圆时用）

/** 唯一一个日期格式化出口。绝不 new Date(iso)：本地时区会把 1969-10-01 显示成 9 月 30 日。 */
function formatCnDate(iso) {
    const [y, m, d] = iso.split('-').map(Number);
    return `${y}年${m}月${d}日`;
}

/** 判断历史版本数据是否可用。 */
function historyAvailable() {
    return !!(historyBase && historyCfg && Array.isArray(historyCfg.ops) && historyCfg.ops.length);
}

/** 规范站序：今天还在的线用 canon 指定的 direction；已消失的线用 history.lines[key].stations */
function historyCanonNames(key) {
    if (!historyCanonCache) historyCanonCache = new Map();
    if (historyCanonCache.has(key)) return historyCanonCache.get(key);
    const def = historyCfg.lines && historyCfg.lines[key];
    let names = [];
    if (def) {
        names = (def.stations || []).slice();
    } else {
        const line = historyBase.lines[key];
        if (line && line.direction && line.direction.length) {
            const want = (historyCfg.canon || {})[key];
            const dir = line.direction.find(d => d.id === want)
                || line.direction.reduce((a, b) => b.station.length > a.station.length ? b : a, line.direction[0]);
            names = dir ? dir.station.map(s => s.name) : [];
        }
    }
    historyCanonCache.set(key, names);
    return names;
}

/** 判断历史配置中的线路是否为环线。 */
function historyIsLoop(key) {
    const line = historyBase.lines[key];
    if (!line) return false;
    const want = (historyCfg.canon || {})[key];
    const dir = line.direction.find(d => d.id === want);
    return !!(dir && dir.is_loop);
}

/** 取历史线路颜色。 */
function historyLineColor(key) {
    const live = historyBase.lines[key];
    const def = historyCfg.lines && historyCfg.lines[key];
    return (live && live.color) || (def && def.color) || '#888888';
}

/** 取历史线路显示名。 */
function historyLineName(key) {
    const live = historyBase.lines[key];
    const def = historyCfg.lines && historyCfg.lines[key];
    return (live && live.name) || (def && def.name) || key;
}

/** 暂缓 / 停运站画空心圆时要用的线色 */
function historyStationColor(name) {
    return historyColorMap.get(name) || '#888888';
}

/** 截取历史站序中的一段。 */
function historyRange(st, names, from, to) {
    const i0 = names.indexOf(from), i1 = names.indexOf(to);
    if (i0 < 0 || i1 < 0) return;
    for (let i = Math.min(i0, i1); i <= Math.max(i0, i1); i++) {
        st.open.add(names[i]);
        // 这一段正式开通了，之前打上的「暂缓 / 停运」要一起清掉（虚线圆转实心）
        st.status.delete(names[i]);
        if (st.noThrough) st.noThrough.delete(names[i]);
    }
}

/** 把 openSet 按规范站序切开：
 *  - 隔 1 个未开通站：只有它「将来会开通」（车过不停，如 13号线清河站）才连着；
 *  - 数据里标了 through:false 的暂缓站（两侧都通但服务区间物理断开，
 *    佛山3号线首通段就是两段独立运营）：在这里断口，它自己领衔后一段；
 *  - 隔 2 站以上断口。 */
function historySplitSegments(names, idxOf, loop, canon, futureOpen, noThrough) {
    const segs = [];
    let cur = [names[0]];
    for (let i = 1; i < names.length; i++) {
        const a = idxOf.get(names[i - 1]), b = idxOf.get(names[i]);
        const gap = b - a;
        if (noThrough.has(names[i]) && !noThrough.has(names[i - 1])) {
            segs.push(cur);                 // 服务区间在这里物理断开
            cur = [names[i]];               // 暂缓块领衔后一段（潭州会展—顺德学院站）
            continue;
        }
        // 中间未开通站全部「将来会通」才算车过不停：相邻多个暂缓站也成立
        //（8 号线 2020-2022 的西村/彩虹桥就是连续两站车过不停）
        const mids = canon.slice(a + 1, b);
        if (gap > 0 && (gap === 1 || (mids.length > 0 && mids.every(m => futureOpen.has(m))))) {
            cur.push(names[i]);
        } else {
            segs.push(cur); cur = [names[i]];
        }
    }
    segs.push(cur);
    // 环线首尾相接算一段（1984 的北半环就是跨数组下标的）
    if (loop && segs.length > 1 && idxOf.get(names[0]) === 0
        && idxOf.get(names[names.length - 1]) === idxOf.size - 1) {
        const tail = segs.pop();
        segs[0] = tail.concat(segs[0]);
    }
    return segs;
}

/** 重放 ops 到指定日期。纯函数，不碰全局表 —— 统计时可以反复调用。 */
function historyDerive(iso) {
    const state = new Map();
    /** 带重试地下载网页内容并解码。 */
    const get = k => {
        if (!state.has(k)) state.set(k, { name: historyLineName(k), open: new Set(), status: new Map(), noThrough: new Set() });
        return state.get(k);
    };
    for (const op of historyCfg.ops) {
        if (op.date > iso) break;       // 定长 ISO 字符串，字典序 == 时间序
        const k = op.line, st = get(k), names = historyCanonNames(k);
        switch (op.op) {
            case 'create':
                if (op.name) st.name = op.name;
                historyRange(st, names, op.from, op.to);
                break;
            case 'open':
                historyRange(st, names, op.from, op.to);
                break;
            case 'close': {
                const i0 = names.indexOf(op.from), i1 = names.indexOf(op.to);
                if (i0 >= 0 && i1 >= 0) {
                    for (let i = Math.min(i0, i1); i <= Math.max(i0, i1); i++) st.open.delete(names[i]);
                }
                break;
            }
            case 'station_status':
                st.open.add(op.station);     // 暂缓 / 停运的站仍在数组里，线要画过去
                if (op.status === 'operating') st.status.delete(op.station);
                else st.status.set(op.station, op.status);
                if (op.through === false) st.noThrough.add(op.station);   // 服务区间在此物理断开
                else st.noThrough.delete(op.station);
                break;
            case 'rename':
                st.name = op.name;
                break;
            case 'merge': {
                const src = state.get(k), into = op.into;
                if (into) {
                    const dst = get(into);
                src.open.forEach(n => dst.open.add(n));
                src.status.forEach((v, n) => dst.status.set(n, v));
                if (src.noThrough) src.noThrough.forEach(n => dst.noThrough.add(n));
                    if (op.name) dst.name = op.name;
                }
                state.delete(k);
                break;
            }
            case 'service':
                break;                     // 只改文案，不动几何
        }
    }
    const lines = {}, statusMap = new Map(), displayMap = new Map(), colorMap = new Map();
    // 将来（本档之后）会开通的站 —— gap==2 的中间站只有将来会开才算「车过不停」
    const futureOpen = new Set();
    for (const op of historyCfg.ops) {
        if (op.date <= iso) continue;
        if (op.op === 'create' || op.op === 'open') {
            const nm = historyCanonNames(op.line);
            const j0 = nm.indexOf(op.from), j1 = nm.indexOf(op.to);
            if (j0 >= 0 && j1 >= 0)
                for (let j = Math.min(j0, j1); j <= Math.max(j0, j1); j++) futureOpen.add(nm[j]);
        } else if (op.op === 'station_status' && op.through !== false) {
            // 暂缓/停运站（没标 through:false 的）车过不停：允许跨站桥接
            futureOpen.add(op.station);
        }
    }
    for (const [k, st] of state) {
        const canon = historyCanonNames(k);
        if (!canon.length) continue;
        const idxOf = new Map(canon.map((n, i) => [n, i]));
        const picked = canon.filter(n => st.open.has(n));
        if (!picked.length) continue;
        const def = historyCfg.lines && historyCfg.lines[k];
        const display = (def && def.display) || {};
        const color = historyLineColor(k);
        const isLoop = historyIsLoop(k);
        const segs = historySplitSegments(picked, idxOf, isLoop, canon, futureOpen, st.noThrough);
        // 环线只有真的闭合才算成环：canon 每一站都已开通/暂缓 ——
        // 北京 10 号线 2008-2013 是半环、上海 4 号线 2005-2007 是 C 形，都不能画成圈
        const isRing = isLoop && picked.length === idxOf.size;
        lines[k] = {
            name: st.name,
            color: color,
            direction: segs.map((seg, i) => ({
                id: k + '_h' + i,
                start: seg[0], end: seg[seg.length - 1],
                is_loop: isRing,
                station: seg.map(n => {
                    const o = { name: n };
                    const s = st.status.get(n);
                    if (s) { o.status = s; statusMap.set(n, s); colorMap.set(n, color); }
                    if (display[n]) { o.display = display[n]; displayMap.set(n, display[n]); }
                    return o;
                })
            }))
        };
    }
    return { lines, statusMap, displayMap, colorMap };
}

/** 交给 drawMap 的只有 lines；stations / basemap / key_city 全部沿用现网。 */
/**
 * 某一档线网的总里程，km。
 *
 * <p>按站间大圆距离累加——和 doc/03 的运营里程口径不完全一致（缺折角系数、
 * 不含联络线），但历史曲线看的是「网在长大」的趋势，不是报销里程，够用。
 * 缺坐标的站（福寿岭这类）直接跳过。</p>
 */
function historyTotalKm(lines) {
    let total = 0;
    for (const l of Object.values(lines)) {
        for (const dir of l.direction) {
            const st = dir.station;
            for (let i = 1; i < st.length; i++) {
                const a = historyStationByName(st[i - 1].name);
                const b = historyStationByName(st[i].name);
                if (!a || !b) continue;
                total += historyDistKm(a.lon, a.lat, b.lon, b.lat);
            }
        }
    }
    return total;
}

/** 站名 -> 站点（带经纬度）。data.stations 是数组，进历史模式时建一次索引。 */
function historyStationByName(name) {
    if (!historyStationIndex) {
        historyStationIndex = new Map();
        const arr = Array.isArray(historyBase.stations) ? historyBase.stations : [];
        for (const st of arr) historyStationIndex.set(st.name, st);
    }
    return historyStationIndex.get(name);
}

let historyStationIndex = null;

/** 两点大圆距离，km。 */
function historyDistKm(lon1, lat1, lon2, lat2) {
    const rad = Math.PI / 180;
    const dLat = (lat2 - lat1) * rad;
    const dLon = (lon2 - lon1) * rad;
    const m = Math.sin(dLat / 2) ** 2 +
        Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(dLon / 2) ** 2;
    return 6371 * 2 * Math.asin(Math.sqrt(m));
}

/**
 * 算出这一档要「长」哪些段、从哪里开始长。
 *
 * <p>为什么要比站名而不是比 id：`direction` 的 id 是 `线路_h段序号`，一段拆成两段、
 * 两段并成一段之后序号全变，拿 id 比会把没动过的段也当成新段，结果每换一档整张网
 * 重画一遍。</p>
 *
 * <p>三种模式：</p>
 * <ul>
 *   <li>{@code all} —— 全新的一段，从零长到整条；</li>
 *   <li>{@code tail} —— 老段是新段的前缀（最常见：线路延长），只长后面那一截；</li>
 *   <li>{@code head} —— 老段是新段的后缀（比如复八线并入一线，补的是西边那一段），
 *       从接缝向左长。</li>
 * </ul>
 *
 * <p>{@code f} 是接缝在整条路径上的位置比例（0~1），map.js 用它算 dash 偏移。</p>
 */
function historyGrowPlan(prevLines, lines) {
    const plan = [];
    const prevByLine = new Map();
    if (prevLines) {
        for (const [k, l] of Object.entries(prevLines)) {
            prevByLine.set(k, l.direction.map(d => d.station.map(s => s.name)));
        }
    }
    /** 在站序中查找子串匹配的下标。 */
    const idxOfSub = (hay, needle) => {
        if (!needle.length || needle.length > hay.length) return -1;
        for (let i = 0; i + needle.length <= hay.length; i++) {
            let ok = true;
            for (let j = 0; j < needle.length; j++) {
                if (hay[i + j] !== needle[j]) { ok = false; break; }
            }
            if (ok) return i;
        }
        return -1;
    };
    for (const [k, line] of Object.entries(lines)) {
        line.direction.forEach((dir, i) => {
            const names = dir.station.map(s => s.name);
            const n = names.length;
            const key = k + '|' + i;
            if (n < 2) return;
            const olds = prevByLine.get(k) || [];
            let start = -1, len = 0;
            for (const o of olds) {
                if (o.length === n && o.every((x, j) => x === names[j])) return;  // 这段没变
                const at = idxOfSub(names, o);
                if (at >= 0 && o.length > len) { start = at; len = o.length; }
            }
            if (start < 0) { plan.push({ key, mode: 'all', f: 0 }); return; }
            const end = start + len;
            if (start === 0) {
                plan.push({ key, mode: 'tail', f: (end - 1) / (n - 1) });
            } else if (end === n) {
                plan.push({ key, mode: 'head', f: start / (n - 1) });
            } else {
                plan.push({ key, mode: 'all', f: 0 });
            }
        });
    }
    return plan;
}

/** 按选中日期渲染历史线网。 */
function historyRender(iso) {
    const result = historyDerive(iso);
    historySnapshot = result.lines;
    historyStatusMap = result.statusMap;
    historyDisplayMap = result.displayMap;
    historyColorMap = result.colorMap;

    const grow = historyPrevLines ? historyGrowPlan(historyPrevLines, historySnapshot) : null;
    window.__historyGrow = grow && grow.length ? grow : null;
    historyPrevLines = historySnapshot;

    drawMap(Object.assign({}, historyBase, { lines: historySnapshot }));
    historyNotify(iso);
}

/**
 * 一条 op 的说人话版本。
 *
 * <p>170 多条 op 不可能每条都手写 note，所以缺 note 时按 op 类型现拼一句：
 * 数据里已经写清了线、区间、状态，拼出来的句子和手写的没有信息差。</p>
 */
function historyOpNote(op) {
    if (op.note) return op.note;
    const live = historySnapshot && historySnapshot[op.line];
    const name = (live && live.name) || historyLineName(op.line);
    switch (op.op) {
        case 'create': return `${name} 首次开通（${op.from}—${op.to}）`;
        case 'open':
            return op.from === op.to ? `${name} ${op.from} 站开通` : `${name}：${op.from}—${op.to} 开通`;
        case 'close': return `${name}：${op.from}—${op.to} 停运`;
        case 'station_status':
            if (op.status === 'deferred') return `${name} ${op.station} 暂缓开通`;
            if (op.status === 'closed') return `${name} ${op.station} 临时停运`;
            return `${name} ${op.station} 恢复运营`;
        case 'rename': return `${name} 更名「${op.name}」`;
        case 'merge':
            return op.into ? `${name} 并入 ${historyLineName(op.into)}` : `${name} 停运拆解`;
        case 'service': return `${name} 开始售票`;
        default: return null;
    }
}

/**
 * 把某一天的全部 op 压成几句人话。
 *
 * <p>两个细节：</p>
 * <ul>
 *   <li>同一条线同一天的多个通车区间合成一句——2012-12-30 六号线既有「首次开通
 *       海淀五路居—白石桥南」又有「车公庄西—草房 开通」，逐条念会变成
 *       「六号线…；六号线…」，读起来像重复了两遍。</li>
 *   <li>单站的「暂缓开通」不念：一档里可能七八个站同时暂缓，统计行已经报了「暂缓 N」。</li>
 * </ul>
 */
function historyDayNotes(dayOps) {
    const out = [];              // 元素：{ text } 或 { line, isNew, parts: [] }
    const openGroups = new Map(); // line -> 上面那个对象
    for (const op of dayOps) {
        if (op.op === 'create' || op.op === 'open') {
            let g = openGroups.get(op.line);
            if (!g) {
                g = { line: op.line, isNew: false, parts: [] };
                openGroups.set(op.line, g);
                out.push(g);
            }
            if (op.op === 'create') g.isNew = true;
            // 单站只写站名：写「鼓楼大街 站」既别扭，遇上「北京站」还会变成「北京站站」
            const part = op.from === op.to ? op.from : `${op.from}—${op.to}`;
            if (g.parts.indexOf(part) < 0) g.parts.push(part);
            if (op.note) (g.custom = g.custom || []).push(op.note);
            continue;
        }
        const text = historyOpNote(op);
        if (text) out.push({ text });
    }
    return out.map(g => {
        if (g.text != null) return g.text;
        const live = historySnapshot && historySnapshot[g.line];
        const name = (live && live.name) || historyLineName(g.line);
        const head = `${name} ${g.isNew ? '首次开通' : '开通'}：${g.parts.join('、')}`;
        // 人工写的备注（「通车，仅接待参观，不售票」这种）跟着走，别被合并吃掉
        return g.custom && g.custom.length ? `${head}（${g.custom.join('；')}）` : head;
    }).filter(Boolean);
}

/** 本档的统计 + 站点清单，回调给独立的历史 Activity。 */
function historyNotify(iso) {
    if (!window.Android || !window.Android.onHistoryStats) return;
    const snap = historySnapshot || {};
    const byStation = new Map();
    const groups = [];
    for (const [key, line] of Object.entries(snap)) {
        const def = (historyCfg.lines || {})[key] || {};
        const seen = new Set();
        const stations = [];
        for (const dir of line.direction) for (const s of dir.station) {
            if (seen.has(s.name)) continue;
            seen.add(s.name);
            stations.push({
                name: s.name,
                label: (def.display || {})[s.name] || s.name,
                status: s.status || null
            });
            if (!byStation.has(s.name)) byStation.set(s.name, new Set());
            byStation.get(s.name).add(key);
        }
        groups.push({
            key, name: line.name, color: line.color,
            count: stations.length, segments: line.direction.length, stations
        });
    }
    let transfers = 0;
    const transferNames = [];
    byStation.forEach((set, name) => { if (set.size > 1) { transfers++; transferNames.push(name); } });
    const deferred = [], closed = [];
    byStation.forEach((_set, name) => {
        const s = historyStatusMap.get(name);
        if (s === 'deferred') deferred.push(name);
        else if (s === 'closed') closed.push(name);
    });
    // 本档相对上一档新增的站（站点面板按日期分组用）
    const prev = historyIndex > 0 ? historyDerive(historyDates[historyIndex - 1]).lines : null;
    const prevNames = new Set();
    if (prev) {
        for (const l of Object.values(prev)) {
            for (const d of l.direction) for (const s of d.station) prevNames.add(s.name);
        }
    }
    const newStations = [...byStation.keys()].filter(n => !prevNames.has(n));
    // 当天发生了什么，压成一行说明。
    // 排序：开线 > 并线 > 通车区间 > 区段停运 > 更名 > 售票 > 单站状态。
    // 单站的「暂缓开通」逐条念会把说明挤成一锅粥（暂缓数已经在统计行报了），
    // 一档里事件太多时也只念前三条，剩下的交给「站点」清单。
    const NOTE_RANK = { create: 0, merge: 1, open: 2, close: 3, rename: 4, service: 5, station_status: 6 };
    const dayOps = historyCfg.ops
        .filter(o => o.date === iso)
        .filter(o => !(o.op === 'station_status' && o.status === 'deferred'))
        .sort((a, b) => (NOTE_RANK[a.op] == null ? 9 : NOTE_RANK[a.op])
                      - (NOTE_RANK[b.op] == null ? 9 : NOTE_RANK[b.op]));
    const allNotes = historyDayNotes(dayOps);
    const notes = allNotes.length > 3
        ? allNotes.slice(0, 3).concat(`等 ${allNotes.length} 项`)
        : allNotes;
    const km = historyKmSeries ? historyKmSeries[historyIndex] : null;
    const payload = {
        date: iso, index: historyIndex + 1, total: historyDates.length,
        lines: groups.length, stations: byStation.size, transfers,
        transferNames, deferred, closed, newStations, notes, groups,
        km: km == null ? null : Math.round(km * 10) / 10,
        kmSeries: historyKmSeries
            ? historyKmSeries.map(v => Math.round(v * 10) / 10)
            : null
    };
    try {
        window.Android.onHistoryStats(JSON.stringify(payload));
    } catch (e) {
        console.warn('onHistoryStats 回调失败', e);
    }
}

// ---------- 对外入口 ----------

/** 进入历史模式并渲染指定日期（缺省 = 最后一档 = 今天）。 */
function historyEnter(iso) {
    if (!historyAvailable()) {
        console.warn('当前城市没有 history.ops，历史模式不可用');
        return false;
    }
    historyMode = true;
    futureMode = false;                 // 与「现在 / 未来」双轴互斥
    // 历史看图看的是「线网怎么长」，底图那层路网只会把 1969 年的一根线埋掉，
    // 所以进来时先关掉底图；用户仍可用「底图」按钮手动打开。
    if (historyPrevBasemap === null) historyPrevBasemap = basemapWanted;
    basemapWanted = false;
    historyDates = [...new Set(historyCfg.ops.map(o => o.date))].sort();
    historyIndex = historyDates.length - 1;
    if (iso && historyDates.indexOf(iso) >= 0) historyIndex = historyDates.indexOf(iso);
    historyPrevLines = null;            // 第一档不播生长动画
    // 取景框按「今天这张网」定，而不是按 data.stations 的全部站点：
    // stations 里还躺着 22 号线平谷、1 号线支线青龙湖东这些没开通的远期站，
    // 把它们算进包围盒，1969 年那 24 公里会被压成头发丝。
    const finalLines = historyDerive(historyDates[historyDates.length - 1]).lines;
    historyFrameStations = new Set();
    for (const l of Object.values(finalLines)) {
        for (const d of l.direction) for (const s of d.station) historyFrameStations.add(s.name);
    }
    // 48 档各算一次里程：纯推导 0.12ms/档，加起来不到 10ms，塞在进入时一次做完
    historyKmSeries = historyDates.map(iso => historyTotalKm(historyDerive(iso).lines));
    historyRender(historyDates[historyIndex]);
    return true;
}

/** 退出历史模式，恢复当前线网。 */
function historyExit() {
    if (!historyBase) return;
    historyMode = false;
    if (historyPrevBasemap !== null) { basemapWanted = historyPrevBasemap; historyPrevBasemap = null; }
    historyIndex = -1;
    historySnapshot = null;
    historyFrameStations = null;
    historyPrevLines = null;
    historyKmSeries = null;
    historyStationIndex = null;
    historyStatusMap = new Map();
    historyDisplayMap = new Map();
    historyColorMap = new Map();
    drawMap(historyBase);
}

/**
 * 拖动时间轴：120ms 内只认最后一次，不逐帧重绘。
 * （和 scheduleStyleUpdate 一个思路：拖动中画面跟手，落定后补一次完整渲染）
 */
function historySetDate(iso, immediate) {
    if (!historyAvailable()) return;
    if (!historyMode) { historyEnter(iso); return; }
    const i = historyDates.indexOf(iso);
    if (i < 0) return;
    historyIndex = i;
    clearTimeout(historyDebounceTimer);
    if (immediate === true) {
        historyRender(iso);
        return;
    }
    historyDebounceTimer = setTimeout(() => historyRender(iso), 120);
}

/** 返回最早可用的历史日期。 */
function historyFirst() { return historyDates.length ? historyDates[0] : null; }
/** 返回最晚可用的历史日期。 */
function historyLast() { return historyDates.length ? historyDates[historyDates.length - 1] : null; }
/** 返回全部可用历史日期的副本。 */
function historyAllDates() { return historyDates.slice(); }

/** 点击站点：把这一档里该站的信息回传（历史模式不做规划） */
function historyFocusStation(name) {
    if (!window.Android || !window.Android.onHistoryStation) return;
    const lines = [];
    for (const [key, line] of Object.entries(historySnapshot || {})) {
        for (const dir of line.direction) {
            if (dir.station.some(s => s.name === name)) {
                lines.push({ name: line.name, color: line.color });
                break;
            }
        }
    }
    const def = {};
    let label = name;
    for (const l of Object.values(historyCfg.lines || {})) {
        if (l.display && l.display[name]) label = l.display[name];
        for (const s of l.stations || []) if (s === name) def[name] = true;
    }
    const payload = { name, label, status: historyStatusMap.get(name) || null, lines };
    try {
        window.Android.onHistoryStation(JSON.stringify(payload));
    } catch (e) {
        console.warn('onHistoryStation 回调失败', e);
    }
}

// 兼容：地图页没有历史入口时什么也不做（入口在独立的 HistoryActivity）
/** 历史入口状态更新钩子（当前为空实现）。 */
function historyUpdateEntry() { /* no-op */ }

window.historyEnter = historyEnter;
window.historyExit = historyExit;
window.historySetDate = historySetDate;
window.historyAllDates = historyAllDates;
window.historyFirst = historyFirst;
window.historyLast = historyLast;
