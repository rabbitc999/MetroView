/** 全局响应式状态（单城市文件版） */
import { reactive } from "vue";
import { scheduleRefresh } from "./editor/mapHost";

/** 编辑器当前的选中对象类型（站点/站台/线路/控制点/切线）。 */
export type Selection =
  | { kind: "station"; name: string }
  | { kind: "platform"; name: string; lineId: string }
  | { kind: "line"; lineId: string }
  | { kind: "waypoint"; lineId: string; dirIdx: number; wpIdx: number; ptIdx: number }
  | { kind: "tangent"; lineId: string; dirIdx: number; name: string }
  | null;

/** 编辑器当前的地图点选模式（区间/新增控制点）。 */
export type PickMode =
  | { kind: "segment"; lineId: string; dirIdx: number; from: string | null; segType: string }
  | { kind: "wp-add"; lineId: string; dirIdx: number; after: string }
  | null;

/** 编辑器全局响应式状态的类型定义。 */
export interface Store {
  filePath: string | null; // 后端绝对路径（正斜杠）
  fileName: string | null;
  fileToken: string | null; // /localfs 会话 token
  baseUrl: string | null; // 传给 map.js 的 baseUrl
  data: any | null;
  rawText: string;
  indent: number | 0; // 0 = 紧凑
  dirty: boolean;
  mode: "now" | "future";
  sel: Selection;
  pick: PickMode;
  lineFilter: string;
  nextFactor: number; // 新站/重算 next 时的直线距离系数
  toast: string | null;
  showPlatHandles: boolean; // 是否常显分线站台手柄
  statusMsg: string;
}

export const store = reactive<Store>({
  filePath: null,
  fileName: null,
  fileToken: null,
  baseUrl: null,
  data: null,
  rawText: "",
  indent: 2,
  dirty: false,
  mode: "now",
  sel: null,
  pick: null,
  lineFilter: "",
  nextFactor: 1.0,
  toast: null,
  showPlatHandles: false,
  statusMsg: "",
});

/** 探测 JSON 文件的实际缩进宽度（首条缩进行的前导空格数）；无换行/未缩进 → 0（紧凑） */
export function detectIndent(text: string): number {
  for (const line of text.split("\n")) {
    const m = line.match(/^( +)\S/);
    if (m) return m[1].length;
    if (/^\t\S/.test(line)) return 2; // tab 文件无法原样保留，退化为 2 空格
  }
  return 0; // 单行紧凑
}

let toastTimer: number | undefined;
/** 显示短暂提示消息，并自动清除。 */
export function showToast(msg: string, ms = 2600) {
  store.toast = msg;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (store.toast = null), ms);
}

/** 任何数据修改后调用：标记脏 + 节流刷新渲染 */
export function touch() {
  store.dirty = true;
  scheduleRefresh();
}

/** 保存成功后清除脏标记。 */
export function markSaved() {
  store.dirty = false;
}

/** 数据里的 key_city（POI 搜索的城市名用） */
export function keyCity(): string {
  return store.data?.key_city || store.fileName?.replace(/\.json$|地铁$/, "") || "";
}
