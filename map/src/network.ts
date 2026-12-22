// ============================================================
//  时间轴可见性 / 线路服务区段
// ============================================================
/**
 * 该方向在当前显示模式下是否应参与绘制。
 * is_future 与 is_future_removed 完全对称，取决于 futureMode。
 */
function isDirectionVisible(dir: any): boolean {
    // 历史模式：快照里没有 is_future / is_future_removed，全部方向都要画。
    // 但显式标了 history_exclude 的（如步行接驳这种现网临时线）不画。
    if (historyMode) return dir.history_exclude !== true;
    const isFuture = dir.isFuture === true || dir.is_future === true;
    const isRemoved = dir.isFutureRemoved === true || dir.is_future_removed === true;
    if (isFuture) return futureMode === true;      // 未来方向仅未来模式显示
    if (isRemoved) return futureMode !== true;     // 将撤销方向仅现在模式显示
    return true;
}

// 数据字段保留「共线/贯通」用于识别，界面显示时去掉这些字样。
function cleanLineDisplayName(name: string | null | undefined): string {
    return (name || '').replace(/共线/g, '').replace(/贯通/g, '');
}

function serviceSegments(directions: any[]): Map<string, Array<'through' | null>> {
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
