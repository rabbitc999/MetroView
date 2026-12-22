// ============================================================
//  全局状态（跨模块共享的可变渲染状态）
// ============================================================

let metroData: MapData | null = null;
const DPR: () => number = () => window.devicePixelRatio || 1;
let kFit: number = 1;   // 初始适配缩放系数（预投影坐标系下恒为 1，显式命名以固定口径）

let globalBounds: { minX: number; maxX: number; minY: number; maxY: number } | null = null;
let currentZoomK: number = 1;
let currentMode: 'all' | 'highlight' | 'route' = 'all';
let currentHighlightGroupKey: string = 'all';
let routeStationNames: string[] = [];
/** 与 routeStationNames 同步的 Set：路线模式下每帧都要判「这个站在不在路线上」，
 *  数组 includes 是线性扫描 × 1500 个站，换成 Set 才不拖帧。 */
let routeStationSet: Set<string> = new Set();

// 用于存储渲染上下文
let svg: any, g: any, pathGroup: any, stationGroup: any, tempLineGroup: any;
let pathElements: any, stationCircles: any, stationLabels: any;
let platformCircles: any;
let transferShapeGroup: any = null;
let zoomBehavior: any;
let stationData: StationRender[] = [];
let rawDirections: RawDirection[] = [];
// 站对轨道索引（drawMap 每次重建）：无序站对名 -> {samples: [[x,y]...], colors: [{color, groupKey}]}
// 供路线绘制按相邻站对贴合轨道并取线路色。
let pairTrackIndex: Map<string, { samples: number[][]; colors: Array<{ color: string; groupKey: string }> }> = new Map();
let lineIdToGroupKey: Map<string, string> = new Map();
let mergedLines: MergedLine[] = [];
let dirKeyToGroupKey: Map<string, string> = new Map();
let dirKeyVisible: Set<string> = new Set();

// 经纬度 → 地图坐标的线性投影，底图图层要复用它（这样瓦片和线网天然对齐）
let mapXScale: any = null;
let mapYScale: any = null;

// 显示模式：false = 现在模式（默认），true = 未来模式。
// 由 Android 通过 loadDataFromAndroid(json, futureMode) 注入。
//   - 现在模式：显示当前运营线路，隐藏仅未来规划方向（is_future），但显示将撤销方向（is_future_removed）。
//   - 未来模式：显示未来规划方向（is_future），隐藏将撤销方向（is_future_removed）。
let futureMode: boolean = false;

// 缩放样式更新调度
let updateScheduled: boolean = false;
let pendingK: number = 1;

// 已开通站点集合（在 drawMap 中填充）
const activeStationSet: Set<string> = new Set();

// ---------- 重绘后需要回放的视图状态 ----------
// 转屏 / 进出全屏都会触发 resize，drawMap() 会重建 svg、g 和所有图层，
// 已经画好的红色路线和线路高亮会一起消失（用户看到的就是「转一下屏路线就没了」）。
// 这里记下 Android 最近一次下达的绘制指令，重绘完成后原样再执行一遍。
let lastViewCommand: ViewCommand | null = null;

// 窗口自适应定时器（main.ts 的 resize 监听使用）
let resizeTimer: ReturnType<typeof setTimeout> | undefined;
