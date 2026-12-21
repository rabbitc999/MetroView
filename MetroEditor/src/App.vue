<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { store, showToast, detectIndent } from "./state";
import { openFile, openFilePath, saveFile, saveFileAs } from "./api";
import { refreshNow } from "./editor/mapHost";
import TopBar from "./panels/TopBar.vue";
import LineList from "./panels/LineList.vue";
import StationPanel from "./panels/StationPanel.vue";
import LinePanel from "./panels/LinePanel.vue";
import TileDownload from "./panels/TileDownload.vue";
import ValidationBar from "./panels/ValidationBar.vue";
import { validateData } from "./editor/validate";
import { rebuild } from "./editor/overlay";

const showTiles = ref(false);
const ready = ref(false); // 已有可编辑数据

// 页面标题跟随当前文件
watch(
  () => store.fileName,
  (n) => { document.title = n ? `MetroEditor · ${n}` : "MetroEditor"; },
  { immediate: true }
);

onMounted(() => {
  // 顶部留白页：等用户 打开 / 新建
});

/** 通用装载：解析 + 缩进探测 + 渲染 */
function loadContent(content: string, path: string | null, token: string | null, baseUrl: string | null) {
  const json = JSON.parse(content);
  store.data = json;
  store.rawText = content;
  store.indent = detectIndent(content);
  store.filePath = path;
  store.fileName = path ? path.split("/").pop()! : null;
  store.fileToken = token;
  store.baseUrl = baseUrl || location.href; // 新建未保存文件无 basemap，随便给一个
  store.sel = null;
  store.pick = null;
  store.dirty = false;
  ready.value = true;
  rebuild();
  refreshNow();
}

/** 工具栏「打开」：调用后端对话框并把结果载入编辑器。 */
async function onOpen() {
  if (store.dirty && !confirm("当前有未保存修改，确定丢弃？")) return;
  try {
    const r = await openFile();
    loadContent(r.content, r.path, r.token, r.baseUrl);
  } catch (e: any) {
    showToast("打开失败: " + (e?.message || e));
  }
}

/** 新建：给一份最小可渲染模板 */
function onNew() {
  if (store.dirty && !confirm("当前有未保存修改，确定丢弃？")) return;
  const template = {
    key_city: "示例市",
    city: "示例市地铁",
    stations: [],
    lines: [],
    transfers: [],
    virtual_transfers: [],
    open_times: [],
    price: { specialLines: [] },
  };
  loadContent(JSON.stringify(template, null, 2), null, null, null);
  store.dirty = true;
  showToast("已新建：保存（Ctrl+S）或「另存为」落盘");
}

// 序列化时沿用原文件的缩进宽度，否则一次保存就会产生整文件 diff。
/** 按当前缩进设置把内存中的地图对象序列化成文本。 */
function buildContent(): string {
  return JSON.stringify(store.data, null, store.indent > 0 ? store.indent : undefined);
}

/** 保存：直接落盘（原子写 + .bak）。有阻断性校验错误时拒绝写入。 */
async function onSave() {
  if (!store.data) return;
  const errors = validateData(store.data).filter((i) => i.level === "error");
  if (errors.length) {
    showToast(`存在 ${errors.length} 条校验错误，未写入（详见底部校验条）`, 5000);
    return;
  }
  const content = buildContent();
  if (!store.filePath) return onSaveAs();
  try {
    await saveFile(store.filePath, content);
    store.rawText = content;
    store.dirty = false;
    showToast("已保存（原内容备份为 .json.bak）");
  } catch (e: any) {
    showToast("保存失败: " + (e?.message || e));
  }
}

/** 另存为：选择新路径后写入并更新会话信息。 */
async function onSaveAs() {
  if (!store.data) return;
  const errors = validateData(store.data).filter((i) => i.level === "error");
  if (errors.length) {
    showToast(`存在 ${errors.length} 条校验错误，未写入（详见底部校验条）`, 5000);
    return;
  }
  try {
    const content = buildContent();
    const name = store.fileName || `${store.data.key_city || "新地图"}地铁.json`;
    const r = await saveFileAs(name, content);
    loadContent(r.content, r.path, r.token, r.baseUrl);
    showToast("已另存");
  } catch (e: any) {
    showToast("另存失败: " + (e?.message || e));
  }
}

/** 分发顶栏动作到对应的处理函数。 */
function onTopbarAction(action: string) {
  if (action === "open") onOpen();
  else if (action === "new") onNew();
  else if (action === "save") onSave();
  else if (action === "save-as") onSaveAs();
  else if (action === "tiles") showTiles.value = true;
}

// Ctrl+S 保存
window.addEventListener("keydown", (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
    e.preventDefault();
    onSave();
  }
});

// 自动化/测试钩子：无副作用，仅暴露流程入口
(window as any).__edDebug = {
  store,
  openPath: async (p: string) => {
    const r = await openFilePath(p);
    loadContent(r.content, r.path, r.token, r.baseUrl);
  },
  save: onSave,
  saveAs: onSaveAs,
};

// 未保存修改时，离开页面前提示
window.addEventListener("beforeunload", (e) => {
  if (!store.dirty) return;
  e.preventDefault();
  e.returnValue = "";
});
</script>

<template>
  <TopBar @action="onTopbarAction" />

  <div v-if="ready" class="panel sidebar-left">
    <div class="panel-head">线路列表</div>
    <LineList />
  </div>

  <div v-if="ready" class="panel sidebar-right">
    <div class="panel-head">
      {{
        store.sel?.kind === "station" || store.sel?.kind === "platform"
          ? "站点编辑"
          : store.sel && ["line", "waypoint", "tangent"].includes(store.sel.kind)
          ? "线路编辑"
          : "属性"
      }}
    </div>
    <div class="panel-body">
      <StationPanel v-if="store.sel?.kind === 'station' || store.sel?.kind === 'platform'" />
      <LinePanel v-else-if="store.sel && ['line', 'waypoint', 'tangent'].includes(store.sel.kind)" />
      <div v-else class="empty-tip">
        点击地图上的站点圆圈，或在左侧选择线路
      </div>
    </div>
  </div>

  <div v-if="store.pick" class="editing-hint">
    {{
      store.pick.kind === "segment"
        ? `拾取区间：${store.pick.from ? "起点 " + store.pick.from + "，请点相邻的终点站" : "请点击起点站"}（Esc 取消）`
        : `添加关键点：在地图上点击要经过的位置（可连点多个，Esc 结束）`
    }}
  </div>

  <TileDownload v-if="showTiles" @close="showTiles = false" />

  <!-- 校验状态：常驻编辑区底部 -->
  <ValidationBar />

  <div v-if="store.toast" class="toast">{{ store.toast }}</div>
</template>
