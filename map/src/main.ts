// ============================================================
//  入口：禁用浏览器默认长按、窗口自适应、暴露全局接口
// ============================================================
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
//  窗口自适应
// ============================================================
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
function replayViewCommand(): void {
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
