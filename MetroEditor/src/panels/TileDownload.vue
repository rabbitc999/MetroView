<script setup lang="ts">
import { computed, ref } from "vue";
import { store, showToast } from "../state";
import { downloadTiles, estimateTileCount, type TilesResult } from "../api";

const emit = defineEmits<{ (e: "close"): void }>();

/** 默认 bbox：优先已有 basemap，其次站点范围外扩 0.05° */
function defaultBbox(): [number, number, number, number] {
  const b = store.data?.basemap?.bbox;
  if (Array.isArray(b) && b.length === 4) return [b[0], b[1], b[2], b[3]];
  const sts = store.data?.stations || [];
  if (!sts.length) return [116.0, 39.6, 116.8, 40.2];
  let lonMin = 999, latMin = 999, lonMax = -999, latMax = -999;
  for (const s of sts) {
    if (typeof s.lon !== "number") continue;
    lonMin = Math.min(lonMin, s.lon); latMin = Math.min(latMin, s.lat);
    lonMax = Math.max(lonMax, s.lon); latMax = Math.max(latMax, s.lat);
  }
  return [
    +(lonMin - 0.05).toFixed(4), +(latMin - 0.05).toFixed(4),
    +(lonMax + 0.05).toFixed(4), +(latMax + 0.05).toFixed(4),
  ];
}

const name = ref(store.fileName?.replace(/\.json$/, "").replace(/地铁$/, "") || "新地图");
const bbox = ref(defaultBbox());
const zmin = ref(store.data?.basemap?.zmin ?? 10);
const zmax = ref(store.data?.basemap?.zmax ?? 13);
const ext = ref<"webp" | "png" | "jpg">("webp");
const style = ref<"vector" | "satellite">("vector");

const count = computed(() => {
  const b = bbox.value;
  if (!b.every((v) => isFinite(v)) || b[0] >= b[2] || b[1] >= b[3]) return 0;
  if (zmin.value > zmax.value) return 0;
  return estimateTileCount(b, zmin.value, zmax.value);
});

const overLimit = computed(() => count.value > 20000);
const busy = ref(false);
const result = ref<TilesResult | null>(null);

/** 发起瓦片下载并显示结果。 */
async function go() {
  if (overLimit.value || count.value === 0) return;
  busy.value = true;
  result.value = null;
  try {
    showToast(`开始下载 ${count.value} 块瓦片（每块完成后无进度提示，请耐心等待）…`, 6000);
    const r = await downloadTiles({
      name: name.value || "basemap",
      bbox: bbox.value,
      zmin: zmin.value,
      zmax: zmax.value,
      ext: ext.value,
      style: style.value,
    });
    result.value = r;
    showToast(
      r.failed === 0
        ? `完成：${r.written} 块瓦片已打包 ${r.zipPath}`
        : `完成（${r.failed} 块失败）：${r.zipPath}`
    );
  } catch (e: any) {
    if (String(e?.message || e).includes("已取消")) showToast("已取消");
    else showToast("下载失败: " + (e?.message || e));
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="modal-mask" @click.self="emit('close')">
    <div class="modal panel">
      <div class="panel-head" style="display:flex; align-items:center">
        底图瓦片下载（AMap 在线 → zip 打包）
        <span style="flex:1"></span>
        <button @click="emit('close')">✕</button>
      </div>
      <div class="td-body">
        <div class="field-row">
          <span class="label">名称</span>
          <input v-model="name" style="flex:1" />
        </div>
        <div class="field-row">
          <span class="label">bbox</span>
          <input v-model.number="bbox[0]" type="number" step="0.001" style="width:92px" title="经度最小" />
          <input v-model.number="bbox[1]" type="number" step="0.001" style="width:92px" title="纬度最小" />
          <input v-model.number="bbox[2]" type="number" step="0.001" style="width:92px" title="经度最大" />
          <input v-model.number="bbox[3]" type="number" step="0.001" style="width:92px" title="纬度最大" />
        </div>
        <div class="field-row">
          <span class="label">层级</span>
          <span style="font-size:12px; color:var(--text2)">z</span>
          <input v-model.number="zmin" type="number" min="3" max="17" style="width:56px" />
          <span style="font-size:12px; color:var(--text2)">~</span>
          <input v-model.number="zmax" type="number" min="3" max="17" style="width:56px" />
          <span class="label" style="width:auto">格式</span>
          <select v-model="ext">
            <option value="webp">webp（App 现用，自动转码）</option>
            <option value="png">png</option>
            <option value="jpg">jpg</option>
          </select>
        </div>
        <div class="field-row">
          <span class="label">样式</span>
          <select v-model="style" style="flex:1">
            <option value="vector">矢量路网（与 App 现有 basemap 同源）</option>
            <option value="satellite">卫星影像</option>
          </select>
        </div>

        <div class="estimate" :class="{ warn: overLimit, bad: count === 0 }">
          预计 {{ count }} 块瓦片<span v-if="overLimit">（超过 20000 上限，请缩小范围）</span>
          <span v-else-if="count === 0">（bbox 或层级无效）</span>
        </div>

        <button class="primary" style="width:100%" :disabled="busy || overLimit || count === 0" @click="go">
          {{ busy ? "下载中…（完成后弹窗选择保存位置）" : "下载并打包 zip" }}
        </button>
        <div class="hint">
          下载流程：先弹「保存位置」对话框 → 并发抓取瓦片 → 按需转码 webp → 打包为
          <code>{名称}/{z}/{x}/{y}.{ext}</code> + <code>basemap.json</code> 的 zip。
          解压后把目录放进 assets/netmap/，并在城市 JSON 的 <code>basemap.dir</code> 指向它。
        </div>
        <div v-if="result" class="result">
          <div>输出：{{ result.zipPath }}</div>
          <div>总数 {{ result.total }} · 成功 {{ result.written }} · 失败 {{ result.failed }}</div>
          <div v-for="(f, i) in result.failures" :key="i" style="color: var(--warn); font-size: 11px">{{ f }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.modal-mask { position: fixed; inset: 0; background: rgba(0,0,0,.35); display: flex; align-items: center; justify-content: center; z-index: 1000; }
.modal { width: 480px; max-height: 80vh; display: flex; flex-direction: column; }
.td-body { display: flex; flex-direction: column; gap: 10px; padding: 12px; overflow-y: auto; }
.field-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.label { font-size: 12px; color: var(--text2); width: 40px; flex-shrink: 0; }
.estimate { font-size: 13px; background: var(--card-gray); border-radius: 8px; padding: 8px 10px; }
.estimate.warn { color: var(--warn); font-weight: 600; }
.estimate.bad { color: var(--danger, #e24b4a); }
.hint { font-size: 11px; color: var(--text2); line-height: 1.6; }
.hint code { background: var(--card-gray); padding: 0 4px; border-radius: 4px; }
.result { font-size: 12px; background: var(--primary-soft); border-radius: 8px; padding: 8px 10px; word-break: break-all; }
</style>
