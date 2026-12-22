// ============================================================
//  Android 注入接口
//  loadDataFromAndroid / 路线绘制 / 线路高亮 / 缩放 / 错误提示。
// ============================================================
// ---------- Android 注入接口 ----------
function loadDataFromAndroid(jsonData: any, mode?: string, baseUrl?: string): void {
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

function showMapLoadError(): void {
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


// ---------- Android 调用的其他接口 ----------
function drawPathFromAndroid(stationNames: string[]): void {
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

function highlightLinesFromAndroid(lineIds: Array<string | number>): void {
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

function clearRouteFromAndroid(): void {
    lastViewCommand = null;
    window.__clearTempMode();
}

function zoomToStationsFromAndroid(stationNames: string[]): void {
    const points = stationNames
        .map(name => stationData.find(d => d.name === name))
        .filter(p => p !== undefined)
        .map(p => ({ x: p.x, y: p.y }));
    if (points.length > 0) {
        window.__zoomToPoints(points);
    }
}

function zoomToLinesFromAndroid(lineIds: Array<string | number>): void {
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

function showErrorFromAndroid(msg: string): void {
    alert('错误: ' + msg);
}
