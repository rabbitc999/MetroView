<script setup lang="ts">
import { computed } from "vue";
import { store, showToast } from "../state";
import { addLine } from "../editor/mutate";

const lines = computed(() => {
  if (!store.data?.lines) return [];
  return Object.entries(store.data.lines).map(([id, l]: [string, any]) => ({
    id,
    name: l.name || id,
    color: l.color || "#888",
    dirCount: (l.direction || []).length,
    stationCount: new Set((l.direction || []).flatMap((d: any) => (d.station || []).map((s: any) => s.name))).size,
  }));
});

const filtered = computed(() => {
  const kw = store.lineFilter.trim().toLowerCase();
  if (!kw) return lines.value;
  return lines.value.filter((l) => l.name.toLowerCase().includes(kw) || l.id.toLowerCase().includes(kw));
});

/** 选中一条线路并更新面板。 */
function select(id: string) {
  store.sel = { kind: "line", lineId: id };
}

/** 新增线路。 */
function onAdd() {
  const name = prompt("线路名（如 12 号线）：");
  if (!name) return;
  const color = prompt("线路色（#RRGGBB）：", "#12B7F5");
  if (!color) return;
  const year = prompt("开通年份：", String(new Date().getFullYear()));
  if (!year) return;
  const id = addLine(name, color, parseInt(year, 10) || 2026);
  if (id) {
    store.sel = { kind: "line", lineId: id };
    showToast(`已新建 ${name}（${id}），请在方向里添加站点`);
  }
}
</script>

<template>
  <div class="ll-body">
    <div class="ll-filter">
      <input v-model="store.lineFilter" placeholder="过滤线路…" style="flex: 1" />
      <button class="primary" @click="onAdd">＋新建线路</button>
    </div>
    <div
      v-for="l in filtered"
      :key="l.id"
      class="station-row"
      :class="{ active: store.sel?.kind === 'line' && (store.sel as any).lineId === l.id }"
      @click="select(l.id)"
    >
      <span class="dot" :style="{ background: l.color }"></span>
      <span style="flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">{{ l.name }}</span>
      <span class="count">{{ l.stationCount }} 站</span>
    </div>
    <div v-if="!filtered.length" class="empty-tip">没有匹配的线路</div>
  </div>
</template>

<style scoped>
.ll-body { display: flex; flex-direction: column; min-height: 0; flex: 1; }
.ll-filter { display: flex; gap: 6px; padding: 8px 10px; border-bottom: 1px solid var(--line); }
.ll-filter input { flex: 1; min-width: 0; }
.ll-filter button { white-space: nowrap; flex-shrink: 0; }
.dot { width: 12px; height: 12px; border-radius: 50%; flex-shrink: 0; margin: 0 4px; }
.count { color: var(--text2); font-size: 11px; }
.station-row { cursor: pointer; }
.station-row.active { background: var(--primary-soft); color: var(--primary-dark); font-weight: 600; }
</style>
