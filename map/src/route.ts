// ============================================================
//  路径绘制（Android 路线规划结果）
//  沿站对轨道索引贴合绘制路线：起终点、换乘节点、步行虚线、路线站名。
// ============================================================
// ---------- 路径绘制（Android 调用） ----------
// 通用路线渲染：相邻站对查站对轨道索引取「规范化采样 + 线路色」，
// 逐段贴合真实轨道平滑绘制；同色相邻段合并；换乘站画白芯节点，
// 起终点画醒目白底节点。未匹配到线路的站对（异名虚拟换乘等）直线兜底。
const ROUTE_WIDTH: number = 1.4;
const ROUTE_ENDPOINT_R: number = 0.5;
const ROUTE_FALLBACK_COLOR: string = '#1A1A1A';

function flattenSampleArrays(arrs: number[][][] | null | undefined): number[][] {
    const flat = [];
    (arrs || []).forEach(s => {
        if (flat.length === 0) flat.push(...s);
        else flat.push(...s.slice(1));
    });
    return flat;
}

function renderRouteTrack(stationNames: string[], isRestore: boolean): void {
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

function drawTempLine(stationNames: string[], isRestore: boolean = false): void {
    // 临时路线独立于原始线路图层，清除时只需移除 tempLineGroup。
    renderRouteTrack(stationNames, isRestore);
}

// 路线高亮图层的随缩放样式（updateStyles / applyStylesSmoothly 共用）
function styleRouteLayer(k: number): void {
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

function clearTempMode(): void {
    setAllMode();
}
