// ============================================================
//  历史线网兼容层
//  历史线网功能已移除：以下占位变量/函数只为兼容地图渲染里残留的
//  historyMode 分支（恒 false，永不进入），避免删除 history.js 后 ReferenceError。
//  历史行程（用户坐车记录）不在此列，仍然保留。
// ============================================================

let historyBase: MapData | null = null;
let historyCfg: any = null;
let historyMode: boolean = false;
let historyCanonCache: any = null;
let historyDates: string[] = [];
let historyIndex: number = -1;
let historyFrameStations: Set<string> | null = null;
let historyStatusMap: Map<string, any> = new Map();
let historyDisplayMap: Map<string, string> = new Map();

function historyStationColor(_name?: string): string | null { return null; }
function historyFocusStation(_name?: string): void {}
function historyUpdateEntry(): void {}

/** 历史模式下站名字号的放大倍数：稀疏档位 2 倍，密集档位维持原样。 */
function historyLabelScale(): number {
    if (!historyMode) return 1;
    const n = stationData ? stationData.length : 0;
    if (n <= 30) return 2;
    if (n <= 90) return 1.5;
    return 1;
}

// 历史模式的取景框下限：不小于「今天这张网」包围盒的这个比例。
// 太小（比如直接按 1969 年那 17 个站取景）会让早期档位糊满整屏，和后面几档的
// 尺度感完全断掉；太大又会把一根线压成一条头发丝，站名全糊。0.35 是实测下来
// 1969 那根线既看得出形状、站名又还能认的折中值。
const HISTORY_MIN_FRAME: number = 0.15;
