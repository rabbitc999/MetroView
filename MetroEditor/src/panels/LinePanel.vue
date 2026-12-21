<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { store, showToast, touch } from "../state";
import {
  stationMap, setLineAttr, setDirAttr, addDirection, deleteDirection,
  moveStationInDir, removeStationFromDir, insertStation,
  addSegment, removeSegment, setSegmentAttr,
  addWaypointPoint, removeWaypointPoint,
  setTangent, clearTangent,
} from "../editor/mutate";

const sel = computed(() => store.sel as any);
const lineId = computed(() => sel.value.lineId);
const line = computed(() => store.data?.lines?.[lineId.value]);
const dirs = computed(() => line.value?.direction || []);

// 当前展开的方向：waypoint/tangent 选中时跟随 sel，否则手动切换
const dirIdx = ref(0);
watch(
  () => [store.sel, lineId.value],
  () => {
    if (sel.value.kind === "waypoint" || sel.value.kind === "tangent") dirIdx.value = sel.value.dirIdx;
    if (dirIdx.value >= dirs.value.length) dirIdx.value = 0;
  },
  { immediate: true }
);
const dir = computed(() => dirs.value[dirIdx.value]);
const wpAfter = ref("");
const tangentStation = ref("");

/** 生成方向的显示标签。 */
function dirLabel(d: any, i: number) {
  if (d.start && d.end) return `${i + 1}. ${d.start}↔${d.end}`;
  return `${i + 1}. 方向 ${i + 1}`;
}

// ---------------------------------------------------------------- 站序
/** 在方向内上移或下移站点。 */
function moveStation(i: number, delta: number) {
  const j = i + delta;
  if (j < 0 || j >= dir.value.station.length) return;
  moveStationInDir(lineId.value, dirIdx.value, i, j);
}

/** 从当前方向移除站点。 */
function removeStation(i: number) {
  const nm = dir.value.station[i].name;
  if (!confirm(`从「${line.value.name}」方向 ${dirIdx.value + 1} 移除站点「${nm}」？（站本体保留，自动镜像对向）`)) return;
  removeStationFromDir(lineId.value, dirIdx.value, nm);
}

/** 在指定站后插入新站，优先用高德 POI 定位。 */
async function insertAfter(i: number) {
  const afterName = dir.value.station[i].name;
  const nm = prompt("新站名：");
  if (!nm) return;
  const sm = stationMap(store.data);
  const after = sm[afterName];
  let lon: number, lat: number;
  if (sm[nm]) {
    ({ lon, lat } = sm[nm]);
  } else {
    // 新站默认放在与相邻站的中点（可在站点面板再拖/POI 校正）
    const nxt = dir.value.station[i + 1];
    if (nxt && sm[nxt.name]) {
      lon = (after.lon + sm[nxt.name].lon) / 2;
      lat = (after.lat + sm[nxt.name].lat) / 2;
    } else {
      lon = after.lon; lat = after.lat;
    }
  }
  if (!insertStation(lineId.value, dirIdx.value, afterName, nm.trim(), lon, lat)) {
    showToast("插入失败");
  }
}

// ---------------------------------------------------------------- 区间类型
const SEG_TYPES = ["elevated", "ground", "underground", "fare_zone"];

/** 进入区间分段类型的点选模式。 */
function pickSegment(type: string) {
  store.pick = { kind: "segment", lineId: lineId.value, dirIdx: dirIdx.value, from: null, segType: type };
  showToast("在地图上依次点击起点站、相邻终点站");
}

// ---------------------------------------------------------------- 关键点
/** 进入几何控制点新增模式。 */
function pickWpPoint(after: string) {
  store.pick = { kind: "wp-add", lineId: lineId.value, dirIdx: dirIdx.value, after };
  showToast(`在地图上点击「${after}」之后要经过的位置（可连点，Esc 结束）`);
}

const WPTYPE_HINT: Record<string, string> = { elevated: "高架", ground: "地面", underground: "地下", fare_zone: "计费区" };

// ---------------------------------------------------------------- 切线
/** 读取站点切线覆盖值。 */
function tangentOf(nm: string) {
  return dir.value.tangents?.[nm] || null;
}

/** 编辑站点切线。 */
function editTangent(nm: string) {
  const cur = tangentOf(nm);
  const s = prompt(`「${nm}」切线偏移（经度,纬度，如 0.002,-0.001）：`, cur ? cur.join(",") : "0.002,0");
  if (!s) return;
  const [dl, da] = s.split(",").map(Number);
  if (!isFinite(dl) || !isFinite(da)) { showToast("格式错误"); return; }
  setTangent(lineId.value, dirIdx.value, nm, dl, da);
}

/** 删除站点切线覆盖。 */
function delTangent(nm: string) {
  clearTangent(lineId.value, dirIdx.value, nm);
}

/** 为当前线路新增方向。 */
function onAddDirection() {
  addDirection(lineId.value);
  dirIdx.value = dirs.value.length - 1;
}

/** 删除当前方向。 */
function onDeleteDirection() {
  if (!confirm(`删除方向 ${dirIdx.value + 1}？`)) return;
  deleteDirection(lineId.value, dirIdx.value);
  dirIdx.value = 0;
}

/** 在地图上选中站点并打开其面板。 */
function selectStation(nm: string) {
  store.sel = { kind: "station", name: nm };
}
</script>

<template>
  <div v-if="line" class="lp-body">
    <!-- 线路属性 -->
    <div class="field-row">
      <span class="label">名称</span>
      <input :value="line.name" style="flex:1" @change="setLineAttr(lineId, 'name', ($event.target as HTMLInputElement).value)" />
    </div>
    <div class="field-row">
      <span class="label">颜色</span>
      <input type="color" :value="line.color" @change="setLineAttr(lineId, 'color', ($event.target as HTMLInputElement).value)" />
      <span class="label" style="width:auto">开通年</span>
      <input type="number" :value="line.open_year" style="width:70px" @change="setLineAttr(lineId, 'open_year', +($event.target as HTMLInputElement).value)" />
      <span class="label" style="width:auto">限速</span>
      <input type="number" :value="line.maxspeed" style="width:70px" @change="setLineAttr(lineId, 'maxspeed', +($event.target as HTMLInputElement).value)" />
    </div>
    <div class="field-row">
      <label style="display:flex; gap:4px; align-items:center; font-size:12px">
        <input type="checkbox" :checked="!!line.special" @change="setLineAttr(lineId, 'special', ($event.target as HTMLInputElement).checked)" /> special 票价线
      </label>
      <label style="display:flex; gap:4px; align-items:center; font-size:12px">
        <input type="checkbox" :checked="!!line.pending" @change="setLineAttr(lineId, 'pending', ($event.target as HTMLInputElement).checked)" /> pending
      </label>
      <label style="display:flex; gap:4px; align-items:center; font-size:12px">
        <input type="checkbox" :checked="!!line.disabled" @change="setLineAttr(lineId, 'disabled', ($event.target as HTMLInputElement).checked)" /> disabled
      </label>
    </div>

    <!-- 方向选择 -->
    <div class="section">方向</div>
    <div class="dir-tabs">
      <button
        v-for="(d, i) in dirs" :key="i"
        class="dir-tab" :class="{ active: i === dirIdx }"
        @click="dirIdx = i; store.sel = { kind: 'line', lineId }"
      >{{ dirLabel(d, i) }}</button>
      <button class="dir-tab add" @click="onAddDirection">＋</button>
    </div>
    <div class="field-row" style="padding: 0 4px">
      <label style="display:flex; gap:4px; align-items:center; font-size:12px">
        <input type="checkbox" :checked="!!dir.is_future" @change="setDirAttr(lineId, dirIdx, 'is_future', ($event.target as HTMLInputElement).checked)" /> is_future（未来线路）
      </label>
      <label style="display:flex; gap:4px; align-items:center; font-size:12px">
        <input type="checkbox" :checked="!!dir.is_loop" @change="setDirAttr(lineId, dirIdx, 'is_loop', ($event.target as HTMLInputElement).checked)" /> 环线
      </label>
      <span style="flex:1"></span>
      <button class="danger" @click="onDeleteDirection">删方向</button>
    </div>

    <!-- 站序 -->
    <div class="section">站序（拖不动就用上下移）</div>
    <div class="st-list">
      <div v-for="(s, i) in dir.station || []" :key="i" class="st-row"
        :class="{ current: store.sel?.kind === 'station' && (store.sel as any).name === s.name }">
        <span class="idx">{{ i + 1 }}</span>
        <span class="st-name" @click="selectStation(s.name)">{{ s.name }}</span>
        <span class="next">next={{ s.next ?? "—" }}</span>
        <button @click="moveStation(i, -1)" :disabled="i === 0">↑</button>
        <button @click="moveStation(i, 1)" :disabled="i === dir.station.length - 1">↓</button>
        <button @click="insertAfter(i)">插站</button>
        <button class="danger" @click="removeStation(i)">删</button>
      </div>
    </div>

    <!-- 区间类型 -->
    <div class="section">区间类型（segment_types）</div>
    <div v-for="(sg, i) in dir.segment_types || []" :key="i" class="seg-row">
      <select :value="sg.type" @change="setSegmentAttr(lineId, dirIdx, i, 'type', ($event.target as HTMLSelectElement).value)">
        <option v-for="t in SEG_TYPES" :key="t" :value="t">{{ WPTYPE_HINT[t] || t }}</option>
      </select>
      <span style="font-size:12px">{{ sg.from }} → {{ sg.to }}</span>
      <input type="number" step="0.05" min="0" max="1" :value="sg.r0" style="width:54px" title="起点侧 0~1 比例位置"
        @change="setSegmentAttr(lineId, dirIdx, i, 'r0', ($event.target as HTMLInputElement).value === '' ? undefined : +($event.target as HTMLInputElement).value)" />
      <input type="number" step="0.05" min="0" max="1" :value="sg.r1" style="width:54px" title="终点侧 0~1 比例位置"
        @change="setSegmentAttr(lineId, dirIdx, i, 'r1', ($event.target as HTMLInputElement).value === '' ? undefined : +($event.target as HTMLInputElement).value)" />
      <button class="danger" @click="removeSegment(lineId, dirIdx, i)">删</button>
    </div>
    <div class="field-row">
      <button v-for="t in SEG_TYPES" :key="t" @click="pickSegment(t)">＋标注{{ WPTYPE_HINT[t] }}</button>
    </div>

    <!-- 关键点 -->
    <div class="section">关键点（waypoints，对向渲染自动镜像，数据单向存储）</div>
    <div v-for="(wp, wi) in dir.waypoints || []" :key="wi" class="wp-block">
      <div class="field-row">
        <span class="tag">{{ wp.after }} 之后</span>
        <span style="flex:1"></span>
        <button @click="pickWpPoint(wp.after)">加点</button>
      </div>
      <div v-for="(pt, pi) in wp.points || []" :key="pi" class="field-row" style="padding-left: 8px">
        <span style="font-size:11px; color:var(--text2)">点{{ pi + 1 }}</span>
        <input type="number" step="0.000001" :value="pt[0]" style="width:104px"
          @change="(() => { const v = +($event.target as HTMLInputElement).value; dir.waypoints[wi].points[pi][0] = v; touch(); })()" />
        <input type="number" step="0.000001" :value="pt[1]" style="width:104px"
          @change="(() => { const v = +($event.target as HTMLInputElement).value; dir.waypoints[wi].points[pi][1] = v; touch(); })()" />
        <button class="danger" @click="removeWaypointPoint(lineId, dirIdx, wi, pi)">删</button>
      </div>
    </div>
    <div class="field-row" v-if="dir.station?.length">
      <select v-model="wpAfter" style="flex:1">
        <option disabled value="">选站点后添加关键点…</option>
        <option v-for="(s, i) in dir.station.slice(0, -1)" :key="i" :value="s.name">{{ s.name }} 之后</option>
      </select>
      <button :disabled="!wpAfter" @click="pickWpPoint(wpAfter); wpAfter = ''">新增关键点组</button>
    </div>

    <!-- 切线 -->
    <div class="section">切线（tangents，站名 → [经度偏移, 纬度偏移]）</div>
    <div v-for="s in dir.station || []" :key="'t' + s.name" class="field-row" v-show="tangentOf(s.name)">
      <span class="tag">{{ s.name }}</span>
      <span style="flex:1; font-size:12px; font-family:monospace">
        {{ tangentOf(s.name)?.[0] ?? "" }}, {{ tangentOf(s.name)?.[1] ?? "" }}
      </span>
      <button @click="editTangent(s.name)">编辑</button>
      <button class="danger" @click="delTangent(s.name)">清除</button>
    </div>
    <div class="empty-tip" v-if="!Object.keys(dir.tangents || {}).length">该方向未设置切线（出站角度将自动计算）</div>
    <div class="field-row" v-if="dir.station?.length">
      <select v-model="tangentStation" style="flex:1">
        <option disabled value="">为站点设置切线…</option>
        <option v-for="s in dir.station" :key="s.name" :value="s.name">{{ s.name }}</option>
      </select>
      <button :disabled="!tangentStation" @click="editTangent(tangentStation); tangentStation = ''">设置</button>
    </div>
  </div>
</template>

<style scoped>
.lp-body { display: flex; flex-direction: column; gap: 8px; }
.section { margin-top: 6px; font-size: 12px; font-weight: 600; color: var(--primary-dark); border-top: 1px solid var(--line); padding-top: 8px; }
.field-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.label { font-size: 12px; color: var(--text2); width: 34px; flex-shrink: 0; }
.dir-tabs { display: flex; flex-wrap: wrap; gap: 6px; }
.dir-tab { font-size: 12px; padding: 4px 8px; border: 1px solid var(--line); border-radius: 6px; background: var(--card-gray); }
.dir-tab.active { background: var(--primary-soft); color: var(--primary-dark); border-color: var(--primary); font-weight: 600; }
.dir-tab.add { width: 28px; }
.st-list { max-height: 220px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; }
.st-row { display: flex; align-items: center; gap: 6px; padding: 3px 6px; background: var(--card-gray); border-radius: 6px; }
.st-row.current { outline: 1px solid var(--primary); }
.st-row button { padding: 1px 6px; font-size: 11px; }
.idx { width: 22px; text-align: right; color: var(--text2); font-size: 11px; }
.st-name { flex: 1; cursor: pointer; font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.st-name:hover { color: var(--primary); text-decoration: underline; }
.next { font-size: 11px; color: var(--text2); width: 74px; }
.seg-row { display: flex; align-items: center; gap: 6px; padding: 4px 6px; background: var(--card-gray); border-radius: 6px; }
.wp-block { background: var(--card-gray); border-radius: 8px; padding: 6px; display: flex; flex-direction: column; gap: 4px; }
.tag { font-size: 11px; padding: 1px 6px; border-radius: 4px; background: var(--primary-soft); color: var(--primary-dark); }
</style>
