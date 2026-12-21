/** 验证拖拽前后覆盖层手柄与 map.js 站点圆的对齐情况 */
import puppeteer from "puppeteer-core";
const EDGE = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe";
const browser = await puppeteer.launch({ executablePath: EDGE, headless: true, args: ["--no-sandbox"] });
const page = await browser.newPage();
await page.setViewport({ width: 1280, height: 800 });
const logs = [];
page.on("pageerror", (e) => logs.push(`[pageerror] ${e.message}`));
page.on("console", (m) => { if (m.type() === "error") logs.push(`[error] ${m.text().slice(0, 120)}`); });

await page.goto("http://localhost:5173/", { waitUntil: "networkidle2" });
await new Promise((r) => setTimeout(r, 800));
await page.evaluate(async () => {
  await window.__edDebug.openPath("D:/Desktop/Workspace/MetroAndroid/app/src/main/assets/map/北京地铁.json");
});
await new Promise((r) => setTimeout(r, 2200));

// 取某个站：map.js 圆位置 vs overlay 手柄位置
/** 测量当前视图变换，供平移诊断使用。 */
const measure = () => page.evaluate(() => {
  const w = window;
  const sd = w.__stationData.find((s) => s.name === "西单");
  // map.js 画的圆：g.stations circle? 找含站名 title/数据的 circle
  const g = w.__svg.select("g");
  const gt = g.attr("transform");
  const overlay = document.querySelectorAll("#ed-overlay g:first-of-type circle");
  // overlay 手柄位置（找最接近预期屏幕位置的）
  const t = w.__edGetT ? w.__edGetT() : null;
  return {
    stationXY: { x: sd.x, y: sd.y },
    gTransform: gt,
    overlayCount: overlay.length,
    firstOverlay: overlay[0] ? { cx: overlay[0].getAttribute("cx"), cy: overlay[0].getAttribute("cy") } : null,
    t,
  };
});

const before = await measure();
logs.push("--- before: " + JSON.stringify(before));

// 模拟拖拽平移：在 svg 上 mouse down → move → up
const svgBox = await (await page.$("#container svg")).boundingBox();
const cx = svgBox.x + svgBox.width / 2, cy = svgBox.y + svgBox.height / 2;
await page.mouse.move(cx, cy);
await page.mouse.down();
await page.mouse.move(cx - 80, cy - 40, { steps: 10 });
await page.mouse.up();
await new Promise((r) => setTimeout(r, 400));

const after = await measure();
logs.push("--- after: " + JSON.stringify(after));

// 对齐检查：map.js 站圆的实际渲染位置 vs overlay 圆
const align = await page.evaluate(() => {
  const w = window;
  const sd = w.__stationData.find((s) => s.name === "西单");
  // 从 g transform 计算 map.js 站圆的屏幕位置
  const g = w.__svg.select("g").node();
  const ctm = g.getScreenCTM();
  const pt = new DOMPoint(sd.x, sd.y).matrixTransform(ctm);
  // overlay 里最近的圆
  let best = null, bestD = Infinity;
  document.querySelectorAll("#ed-overlay circle").forEach((c) => {
    const x = +c.getAttribute("cx"), y = +c.getAttribute("cy");
    const dd = Math.hypot(x - pt.x, y - pt.y);
    if (dd < bestD) { bestD = dd; best = { x, y, r: c.getAttribute("r") }; }
  });
  return { mapScreen: { x: pt.x, y: pt.y }, nearestOverlay: best, dist: bestD };
});
logs.push("--- align: " + JSON.stringify(align));
console.log(logs.join("\n"));
await browser.close();
