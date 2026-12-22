// ============================================================
//  主绘图函数 drawMap
//  解析方向、投影坐标、构建轨道采样、绘制线路/站点/叠加层与交互。
// ============================================================
// ============================================================
//  主绘图函数
// ============================================================
function drawMap(data: MapData): void {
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
