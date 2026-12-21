<script setup lang="ts">
import { onMounted, onUnmounted, ref } from "vue";
import { store } from "../state";
import { refreshNow } from "../editor/mapHost";
import { rebuild } from "../editor/overlay";

const emit = defineEmits<{ (e: "action", action: string): void }>();

/** 切换现在/未来线网模式。 */
function toggleMode() {
  store.mode = store.mode === "now" ? "future" : "now";
  refreshNow();
}

/** 返回当前文件名（未打开时给出占位文本）。 */
function fileName() {
  return store.fileName || "（未保存的新地图）";
}

// ---------------------------------------------------------------- 底图开关
// map.js 的 #basemap-toggle 已被 CSS 隐藏（#map-controls display:none），
// 它仍是状态源：点击它走 basemapToggle() 完整逻辑（含 zoomToPoints 重取景），
// 顶栏按钮只做转发 + 镜像其 aria-pressed 状态。
const basemapOn = ref(true);

/** 同步底图按钮与后端状态。 */
function syncBasemapState() {
  const el = document.getElementById("basemap-toggle");
  if (el) basemapOn.value = el.getAttribute("aria-pressed") === "true";
}

/** 切换底图显示。 */
function toggleBasemap() {
  document.getElementById("basemap-toggle")?.click();
  setTimeout(syncBasemapState, 0);
}

let timer: number | undefined;
onMounted(() => {
  syncBasemapState();
  timer = window.setInterval(syncBasemapState, 800); // 新地图加载后自动同步
});
onUnmounted(() => clearInterval(timer));
</script>

<template>
  <div class="panel topbar">
    <strong style="color: var(--primary-dark)">MetroEditor</strong>

    <button @click="emit('action', 'open')">打开…</button>
    <button @click="emit('action', 'new')">新建</button>
    <button @click="emit('action', 'save')">保存</button>
    <button @click="emit('action', 'save-as')">另存为…</button>

    <span style="color: var(--text2); font-size: 12px; max-width: 220px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
      {{ fileName() }}
    </span>

    <span style="width: 1px; height: 20px; background: var(--line); margin: 0 4px"></span>

    <button @click="toggleMode">{{ store.mode === "now" ? "现在模式" : "未来模式" }}</button>
    <button :class="{ 'basemap-on': basemapOn }" @click="toggleBasemap">底图</button>

    <span style="color: var(--text2); font-size: 12px">next 系数</span>
    <input type="number" step="0.01" min="0.8" max="1.3" v-model.number="store.nextFactor" style="width: 64px" />

    <label style="display: flex; align-items: center; gap: 4px; font-size: 12px; color: var(--text2)">
      <input type="checkbox" v-model="store.showPlatHandles" @change="rebuild()" />
      常显站台手柄
    </label>

    <span style="flex: 1"></span>

    <span v-if="store.dirty" style="color: var(--warn); font-size: 13px">● 未保存</span>
    <button @click="emit('action', 'tiles')">瓦片下载</button>
  </div>
</template>

<style scoped>
.basemap-on {
  background: var(--primary-soft);
  color: var(--primary-dark);
  border-color: var(--primary);
  font-weight: 600;
}
</style>
