// ============================================================
//  线网背景图层（水系 / 绿地 / 建筑 / 道路）
// ============================================================
// ============================================================
//  线网背景图层（水系 / 绿地 / 建筑 / 道路，非离线瓦片）
// ============================================================
let backgroundLayer = null;  // <g class="background">

/** 建图层：必须插在 g 的第一个孩子，才能压在线网下面 */
/** 线网底图：水域 / 河道 / 绿地 / 普通公路 / 高速公路。数据来自 JSON 的 background 字段（WGS-84）。
 *  视觉层级（append 顺序即由底到顶）：绿地(最底) → 建筑 → 水 → 河 → 普通公路 → 高速公路(最前)。
 *  即：道路在最前面，其次是水，最后是绿地。 */
function backgroundInit(data: MapData): void {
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
