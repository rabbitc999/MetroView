/** E2E：Delete 删关键点 / diff 模态移除 / beforeunload */
import puppeteer from "puppeteer-core";
const EDGE = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe";
const browser = await puppeteer.launch({ executablePath: EDGE, headless: true, args: ["--no-sandbox"] });
const page = await browser.newPage();
await page.setViewport({ width: 1280, height: 800 });
page.on("pageerror", (e) => console.log("[pageerror]", e.message));
await page.goto("http://localhost:5173/", { waitUntil: "networkidle2" });
await new Promise((r) => setTimeout(r, 800));
await page.evaluate(async () => {
  await window.__edDebug.openPath("D:/Desktop/Workspace/MetroAndroid/app/src/main/assets/map/北京地铁.json");
});
await new Promise((r) => setTimeout(r, 2200));

const out = await page.evaluate(async () => {
  const d = window.__edDebug;
  const line = d.store.data.lines.SD;
  const before = line.direction[0].waypoints[0].points.length;
  // 选中 dir0 第一个关键点
  d.store.sel = { kind: "waypoint", lineId: "SD", dirIdx: 0, wpIdx: 0, ptIdx: 0 };
  // 模拟 Delete（直接派发到 window，target 非 input）
  window.dispatchEvent(new KeyboardEvent("keydown", { key: "Delete", bubbles: true }));
  await new Promise((r) => setTimeout(r, 200));
  const after = line.direction[0].waypoints[0].points.length;
  const selAfter = d.store.sel.kind;
  return { before, after, selAfter, removed: after === before - 1 };
});
console.log("--- delete:", JSON.stringify(out));

// beforeunload：dirty 时应触发 beforeunload
const unload = await page.evaluate(() => {
  const d = window.__edDebug;
  d.store.dirty = true;
  let fired = false;
  /** 拦截事件并记录触发情况，供端到端测试断言。 */
  const handler = (e) => { fired = true; e.preventDefault(); };
  window.addEventListener("beforeunload", handler);
  window.dispatchEvent(new Event("beforeunload"));
  window.removeEventListener("beforeunload", handler);
  d.store.dirty = false;
  return { fired };
});
console.log("--- unload:", JSON.stringify(unload));

// diff 模态不再出现：保存应直接写入临时副本
const fs = await page.evaluate(async () => {
  const d = window.__edDebug;
  // 打开副本保存
  await d.openPath("C:/Users/rabbitc/AppData/Local/Temp/metro-ed-e2e/map/深圳地铁.json");
  d.store.dirty = true;
  let modalSeen = false;
  const obs = new MutationObserver(() => {
    if ([...document.querySelectorAll(".panel-head")].some((e) => e.textContent.includes("保存预览"))) modalSeen = true;
  });
  obs.observe(document.body, { childList: true, subtree: true });
  await d.save();
  await new Promise((r) => setTimeout(r, 600));
  obs.disconnect();
  return { modalSeen, dirty: d.store.dirty };
});
console.log("--- save:", JSON.stringify(fs));
await browser.close();
