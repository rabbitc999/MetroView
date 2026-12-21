<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { store, showToast } from "../state";
import { validateData, type ValidateIssue } from "../editor/validate";
import { fixNullNextAll } from "../editor/mutate";

/**
 * 编辑区底部的常驻校验状态条：
 * 折叠时一行显示问题计数，展开显示明细；提供「补齐缺失 next」一键修复。
 */
const expanded = ref(false);
const issues = ref<ValidateIssue[]>([]);

watch(
  () => [store.dirty, store.fileName, expanded.value],
  () => {
    if (!store.data) { issues.value = []; return; }
    try {
      issues.value = validateData(store.data);
    } catch {
      issues.value = [{ level: "error", msg: "数据异常，无法校验" }];
    }
  },
  { immediate: true }
);

const errors = computed(() => issues.value.filter((i) => i.level === "error"));
const warns = computed(() => issues.value.filter((i) => i.level === "warn"));
const infos = computed(() => issues.value.filter((i) => i.level === "info"));

/** 是否存在可自动修复的缺失 next */
const hasNullNext = computed(() => errors.value.some((i) => i.msg.includes("next 为空")));

const summary = computed(() => {
  const n = issues.value.length;
  if (!n || (n === 1 && issues.value[0].level === "info")) return "✓ 校验通过";
  return `✖ ${errors.value.length} 错误 · ⚠ ${warns.value.length} 警告 · ⓘ ${infos.value.length} 提示`;
});

/** 批量修复区间距离为空的问题。 */
function doFixNext() {
  const n = fixNullNextAll();
  showToast(n ? `已补齐 ${n} 处缺失 next（直线 × 系数）` : "没有可补齐的缺失 next");
}
</script>

<template>
  <div v-if="store.data" class="val-bar" :class="{ expanded }">
    <div class="val-head" @click="expanded = !expanded">
      <span :class="{ bad: errors.length, warnish: !errors.length && warns.length }">{{ summary }}</span>
      <span style="flex: 1"></span>
      <button v-if="hasNullNext" class="fix-btn" @click.stop="doFixNext">补齐缺失 next</button>
      <span class="caret">{{ expanded ? "▾" : "▴" }}</span>
    </div>
    <div v-if="expanded" class="val-list">
      <div v-for="(it, i) in issues" :key="i" class="issue" :class="it.level">
        <span class="lvl">{{ it.level === "error" ? "✖" : it.level === "warn" ? "⚠" : "ⓘ" }}</span>
        <span>{{ it.msg }}</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.val-bar {
  position: fixed; left: 12px; right: 12px; bottom: 0;
  z-index: 500;
  background: var(--card);
  border-radius: 10px 10px 0 0;
  box-shadow: 0 -2px 12px rgba(0,0,0,.08);
  max-height: 260px;
  display: flex; flex-direction: column;
}
.val-head {
  display: flex; align-items: center; gap: 10px;
  padding: 5px 14px; cursor: pointer; user-select: none;
  font-size: 12.5px; color: var(--text);
}
.val-head .bad { color: var(--danger); font-weight: 600; }
.val-head .warnish { color: var(--warn); font-weight: 600; }
.caret { color: var(--text2); font-size: 10px; }
.fix-btn {
  font-size: 12px; padding: 2px 10px;
  background: var(--primary-soft); color: var(--primary-dark);
  border: 1px solid var(--primary); border-radius: 6px;
}
.val-list { overflow-y: auto; padding: 2px 14px 8px; display: flex; flex-direction: column; gap: 2px; }
.issue { font-size: 12px; display: flex; gap: 6px; align-items: baseline; }
.issue.error { color: var(--danger); }
.issue.warn { color: var(--warn); }
.issue.info { color: var(--text2); }
.lvl { flex-shrink: 0; font-size: 11px; }
</style>
