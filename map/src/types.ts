// ============================================================
//  公共类型与全局声明
//  这里的 .ts 文件同属一个脚本作用域（构建时按 build.mjs 的模块顺序
//  顺序去类型后拼进同一个 IIFE），因此接口无需 import/export。
// ============================================================

declare const d3: any;

interface Window {
    [key: string]: any;
    Android?: {
        onMapReady?: () => void;
        onStationLongClick?: (stationName: string) => void;
        [key: string]: any;
    };
}

type Point = { x: number; y: number };
type LonLat = [number, number];
type XY = [number, number];

interface MapStationLine {
    id?: string;
    status?: string;
    platform_coord?: { lon: number; lat: number };
    [key: string]: any;
}

interface MapStation {
    name: string;
    lon: number;
    lat: number;
    lines?: MapStationLine[];
    platform_coords?: Record<string, LonLat>;
    other_names?: string[];
    [key: string]: any;
}

interface MapDirectionStation {
    name: string;
    status?: string;
    [key: string]: any;
}

interface MapWaypoint {
    after?: string;
    points?: LonLat[];
    [key: string]: any;
}

interface MapSegmentType {
    type?: string;
    from?: string;
    to?: string;
    r0?: number | string;
    r1?: number | string;
    [key: string]: any;
}

interface MapDirection {
    id?: string | number;
    station: MapDirectionStation[];
    is_loop?: boolean;
    is_future?: boolean;
    is_future_removed?: boolean;
    hide?: boolean;
    dashed?: boolean;
    draw_count?: number;
    waypoints?: MapWaypoint[];
    express_stops?: string[];
    segment_types?: MapSegmentType[];
    via_directions?: Array<string | number>;
    city?: string;
    history_exclude?: boolean;
    geometry?: any;
    [key: string]: any;
}

interface MapTrack {
    id: string;
    path: LonLat[];
    [key: string]: any;
}

interface MapSpan {
    track: string;
    from: string;
    to: string;
    from_km: number;
    to_km: number;
    [key: string]: any;
}

interface MapGeometry {
    polyline?: boolean;
    tracks?: MapTrack[];
    spans?: MapSpan[];
    [key: string]: any;
}

interface MapLine {
    name?: string;
    color?: string;
    city?: string;
    hide?: boolean;
    dashed?: boolean;
    capsule?: boolean;
    fare_system?: string;
    geometry?: MapGeometry | string | null;
    direction: MapDirection[];
    [key: string]: any;
}

interface MapBackground {
    water?: LonLat[][];
    green?: LonLat[][];
    building?: LonLat[][];
    river?: LonLat[][];
    road?: LonLat[][];
    highway?: LonLat[][];
    [key: string]: any;
}

interface MapBackgroundImage {
    Src?: string;
    Type?: string;
    Bounds?: number[];
    Opacity?: number;
    [key: string]: any;
}

interface MapData {
    key_city?: string;
    stations: Record<string, MapStation> | MapStation[];
    lines: Record<string, MapLine>;
    virtual_transfers?: Array<{ station_a: string; station_b: string }>;
    backgrounds?: MapBackgroundImage[];
    price?: { specialLines?: any[] };
    background?: MapBackground;
    history?: any;
    [key: string]: any;
}

/** drawMap 解析后的方向渲染对象（与 JSON 里的原始 direction 区分）。 */
interface RawDirection {
    key: string;
    groupKey: string;
    displayName: string;
    lineName: string;
    color: string;
    stationNames: string[];
    isLoop: boolean;
    lineId: string;
    isFuture: boolean;
    isFutureRemoved: boolean;
    visible: boolean;
    dirIndex: number;
    dirObj: MapDirection;
    fareSystem: string;
    geometry: string;
    dashed: boolean;
    capsule: boolean;
    segmentTypes: MapSegmentType[];
    waypoints: MapWaypoint[];
    expressStops: string[];
}

/** 站点渲染数据。 */
interface StationRender {
    name: string;
    status: any;
    labelGray: boolean;
    labelName: string;
    statusColor: any;
    lon: number;
    lat: number;
    x: number;
    y: number;
    dirKeys: string[];
    isActive: boolean;
    isFutureOnly: boolean;
    isTransfer: boolean;
    expressLines: Array<{ name: string; color: string }>;
    otherNames: string[];
    pendingLines: Array<{ name: string; color: string }>;
    nn?: number;
    [key: string]: any;
}

/** 合并后的线路（图例/高亮用）。 */
interface MergedLine {
    groupKey: string;
    displayName: string;
    keys: string[];
    color: string;
    stationNames: string[];
    isLoop: boolean;
}

/** 线路路径渲染数据（drawMap 12.x 生成）。 */
interface PathData {
    key: string;
    groupKey: string;
    displayName: string;
    color: string;
    lineId: string;
    d: string;
    isFuture: boolean;
    strokeDasharray: string;
    strokeWidth: number;
    opacity: number;
    segmentTypes: MapSegmentType[];
    dashed: boolean;
    capsule: boolean;
    fareSystem: string;
    geometry: string;
    effectiveStationNames: string[];
    smoothPoints: number[][];
    pts: any[];
    entries: any[];
    segSamples: number[][][];
    stationSegSamples: number[][][][];
    stationPairMap: Record<string, number[][][]>;
    coordinates: any[];
    services: Array<string | null>;
    __elevatedPairs?: Set<string>;
    [key: string]: any;
}

interface ViewCommand {
    kind: 'path' | 'lines';
    stations?: string[];
    ids?: Array<string | number>;
}
