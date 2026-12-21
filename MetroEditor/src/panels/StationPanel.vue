<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { store, showToast, keyCity, touch } from "../state";
import {
  stationMap, setStationCoord, setPlatformCoord, renameStation,
  deleteStationEverywhere, recomputeNextAround,
} from "../editor/mutate";
import { searchAmap } from "../api";
import { gcj2wgs, isUsableMetroPoi, nameBase, havKm } from "../geo";

const sel = computed(() => store.sel as any);
const name = computed(() => sel.value.name);
const station = computed(() => stationMap(store.data)[name.value]);

const lon = ref(0);
const lat = ref(0);
watch(
  () => [store.sel, store.dirty],
  () => {
    if (station.value) { lon.value = station.value.lon; lat.value = station.value.lat; }
  },
  { immediate: true }
);

const newName = ref("");
watch(() => store.sel, () => { newName.value = ""; }, { immediate: true });

// ---------------------------------------------------------------- 分线站台
/** 该站 lines[] 条目（含 id/start/end/status），换乘站按线路单独编辑 platform_coord */
const lineEntries = computed(() => station.value?.lines || []);

/** 取站点在某线路上的分线站台坐标。 */
function platOf(entry: any): { lon: number; lat: number } | null {
  return entry.platform_coord || null;
}

/** 把当前位置应用为分线站台坐标。 */
function applyPlat(entry: any) {
  const c = platOf(entry);
  if (!c) return;
  setPlatformCoord(name.value, entry.id, { lon: c.lon, lat: c.lat });
}

/** 清除分线站台坐标。 */
function clearPlat(entry: any) {
  setPlatformCoord(name.value, entry.id, null);
}

// ---------------------------------------------------------------- POI 在线搜索
const kw = ref("");
const pois = ref<any[]>([]);
const searching = ref(false);

/** 按站名检索高德 POI。 */
async function doSearch() {
  const keyword = kw.value.trim() || nameBase(name.value);
  if (!keyword) return;
  searching.value = true;
  pois.value = [];
  try {
    const all = await searchAmap(keyword, keyCity());
    pois.value = all.filter((p) => isUsableMetroPoi(p.name)).slice(0, 15);
    if (!pois.value.length) showToast("没有可用的地铁 POI（已被过滤）");
  } catch (e: any) {
    showToast("POI 搜索失败: " + (e?.message || e));
  } finally {
    searching.value = false;
  }
}

/** 把选中的 POI 应用到站点坐标。 */
function applyPoi(p: any) {
  const [gLon, gLat] = p.location.split(",").map(Number);
  if (!isFinite(gLon) || !isFinite(gLat)) return;
  const [wLon, wLat] = gcj2wgs(gLon, gLat);
  setStationCoord(name.value, wLon, wLat);
  lon.value = +wLon.toFixed(6);
  lat.value = +wLat.toFixed(6);
  showToast(`已应用「${p.name}」并纠偏 GCJ→WGS`);
}

/** 用选中 POI 更新分线站台坐标（对当前 sel.kind==='platform' 或第一条线路） */
function applyPoiToPlatform(p: any, entry: any) {
  const [gLon, gLat] = p.location.split(",").map(Number);
  const [wLon, wLat] = gcj2wgs(gLon, gLat);
  setPlatformCoord(name.value, entry.id, { lon: +wLon.toFixed(6), lat: +wLat.toFixed(6) });
  showToast(`已更新 ${entry.id} 站台坐标`);
}

// ---------------------------------------------------------------- 其他操作
/** 应用手动输入的经纬度。 */
function applyCoord() {
  if (!isFinite(lon.value) || !isFinite(lat.value)) return;
  setStationCoord(name.value, lon.value, lat.value);
}

/** 重命名当前站点。 */
function doRename() {
  const nn = newName.value.trim();
  if (!nn || nn === name.value) return;
  if (renameStation(name.value, nn)) {
    store.sel = { kind: sel.value.kind, name: nn, ...(sel.value.lineId ? { lineId: sel.value.lineId } : {}) };
    showToast("已重命名（方向/换乘/关键点/区间/切线已同步）");
  }
}

/** 找该站所在的方向并重算其相邻 next */
function recomputeNext() {
  const data = store.data;
  let n = 0;
  for (const [lineId, line] of Object.entries<any>(data.lines || {})) {
    (line.direction || []).forEach((dir: any, dirIdx: number) => {
      if ((dir.station || []).some((s: any) => s.name === name.value)) {
        recomputeNextAround(lineId, dirIdx, name.value);
        n++;
      }
    });
  }
  touch();
  showToast(`已在 ${n} 个方向上重算相邻站间距`);
}

/** 删除当前站点。 */
function doDelete() {
  if (!confirm(`确定删除站点「${name.value}」？会同时从所有方向/换乘/关键点中移除。`)) return;
  deleteStationEverywhere(name.value);
  store.sel = null;
}

/** 站点 → 地图上居中（复用 map.js 的聚焦逻辑，没有就跳过） */
function focusStation() {
  const w = window as any;
  if (typeof w.focusStationFromAndroid === "function") {
    w.focusStationFromAndroid(name.value);
  } else {
    showToast("渲染层未提供定位功能");
  }
}

const distToPoi = computed(() => {
  if (!pois.value.length || !station.value) return null;
  return (p: any) => {
    const [gLon, gLat] = p.location.split(",").map(Number);
    const [wLon, wLat] = gcj2wgs(gLon, gLat);
    return havKm(station.value.lon, station.value.lat, wLon, wLat).toFixed(3);
  };
});
</script>

<template>
  <div v-if="station" class="sp-body">
    <div class="field-row">
      <span class="label">站名</span>
      <span style="flex:1; font-weight:600">{{ name }}</span>
      <button @click="focusStation">定位</button>
    </div>

    <div class="field-row">
      <span class="label">改名</span>
      <input v-model="newName" placeholder="新站名" style="flex:1" @keyup.enter="doRename" />
      <button @click="doRename">应用</button>
    </div>

    <div class="field-row">
      <span class="label">坐标</span>
      <input type="number" step="0.000001" v-model.number="lon" style="width:110px" />
      <input type="number" step="0.000001" v-model.number="lat" style="width:110px" />
      <button @click="applyCoord">应用</button>
    </div>

    <div class="field-row">
      <span class="label">间距</span>
      <span style="flex:1; color:var(--text2)">重算该站相邻方向的 next（next 系数 {{ store.nextFactor }}）</span>
      <button @click="recomputeNext">重算</button>
    </div>

    <div class="section">分线站台（换乘站按线路单独编辑）</div>
    <div v-for="(e, i) in lineEntries" :key="i" class="plat-row">
      <span class="tag" :style="{ background: store.data.lines[e.id]?.color || '#888', color: '#fff' }">
        {{ store.data.lines[e.id]?.name || e.id }}
      </span>
      <span v-if="e.status === 'pending'" class="tag warn">pending</span>
      <span v-if="!platOf(e)" style="color:var(--text2); font-size:12px">无站台坐标</span>
      <span style="flex:1"></span>
      <template v-if="platOf(e)">
        <input
          type="number" step="0.000001" style="width:100px"
          :value="platOf(e)!.lon"
          @change="($event.target as HTMLInputElement).value && (e.platform_coord = { lon: +($event.target as HTMLInputElement).value, lat: e.platform_coord.lat })"
        />
        <input
          type="number" step="0.000001" style="width:100px"
          :value="platOf(e)!.lat"
          @change="($event.target as HTMLInputElement).value && (e.platform_coord = { lon: e.platform_coord.lon, lat: +($event.target as HTMLInputElement).value })"
        />
        <button @click="applyPlat(e)">应用</button>
        <button @click="clearPlat(e)">清除</button>
      </template>
    </div>
    <div v-if="!lineEntries.length" class="empty-tip">该站没有所属线路条目</div>

    <div class="section">AMap POI 在线搜索</div>
    <div class="field-row">
      <input v-model="kw" :placeholder="'关键词（默认 ' + nameBase(name) + '）'" style="flex:1" @keyup.enter="doSearch" />
      <button class="primary" :disabled="searching" @click="doSearch">{{ searching ? "搜索中…" : "搜索" }}</button>
    </div>
    <div v-for="(p, i) in pois" :key="i" class="poi-item">
      <div style="flex:1">
        <div style="font-size:13px">{{ p.name }}</div>
        <div style="font-size:11px; color:var(--text2)">{{ p.address || p.cityname }} · 距当前 {{ distToPoi?.(p) }}km</div>
      </div>
      <button @click="applyPoi(p)">设站点</button>
      <button v-for="(e, j) in lineEntries.slice(0, 2)" :key="j" @click="applyPoiToPlatform(p, e)">
        {{ (store.data.lines[e.id]?.name || e.id) + "站台" }}
      </button>
    </div>

    <div class="section">危险操作</div>
    <button class="danger" style="width:100%" @click="doDelete">删除此站（全数据联动移除）</button>
  </div>
</template>

<style scoped>
.sp-body { display: flex; flex-direction: column; gap: 8px; }
.section { margin-top: 6px; font-size: 12px; font-weight: 600; color: var(--primary-dark); border-top: 1px solid var(--line); padding-top: 8px; }
.field-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.label { font-size: 12px; color: var(--text2); width: 34px; flex-shrink: 0; }
.plat-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; padding: 4px 6px; background: var(--card-gray); border-radius: 6px; }
.poi-item { display: flex; align-items: center; gap: 6px; padding: 6px 8px; background: var(--card-gray); border-radius: 8px; flex-wrap: wrap; }
.tag { font-size: 11px; padding: 1px 6px; border-radius: 4px; }
.tag.warn { background: var(--warn); color: #fff; }
</style>
