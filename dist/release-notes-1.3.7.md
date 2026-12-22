# v1.3.7

## 地图前端迁移到 TypeScript

- 地图脚本源码迁到仓库根目录 `map/`，按职责拆成 13 个 TypeScript 模块：`types`、`state`、`history`、`geometry`、`sizing`、`background`、`network`、`route`、`styles`、`render`、`bridge`、`ui`、`main`，并将 `map.html`、`map.css` 一起作为前端源码管理。
- 新增零依赖构建脚本 `map/build.mjs`（Node.js 22.13+ 内置 TS 类型擦除）：按顺序去类型后拼装成普通全局脚本，做语法自检并输出到 `app/src/main/assets/html/map.js`。
- Gradle 新增 `buildMapAssets` 任务，挂在 `preBuild` 与各 `merge*Assets` 之前：打包 APK 时自动重新编译 TS 并同步页面资源，缺失产物也能自动补齐。

## 地图资源整理

- 地图页面资源集中到 `app/src/main/assets/html/`：`map.js`、`map.html`、`map.css` 为构建产物，不再入库；`d3.min.js` 因 Android 内部 WebView 不联网而保留入库，构建脚本每次检查其存在。
- `app/src/main/assets/map/` 只保留 16 城线网 JSON；地图页加载路径改为 `file:///android_asset/html/map.html`。
- 电脑版预览页、联调页与开发文档同步更新到新路径。

## 校验与测试

- 回归第 3 步改为校验 `map/` TypeScript 可编译、`assets/html/` 生成物与源码一致，以及 `map.js` 语法。
- APK 内容核对新增检查：`assets/html/` 下四个前端资源必须齐全，旧 `assets/` 根目录前端副本禁止残留。
- `CityInfoTimelineTest` 时间轴断言同步到 1.3.6 取消 future 标记后的数据口径（22 号线、京雄快线计入现有里程）。

## 验证

- 10/10 回归通过，203 项单测 0 失败 / 2 跳过。
- full debug / release 均构建通过，APK 16 城线网齐全，0 瓦片 / 0 ML Kit，`assets/html/` 前端资源齐全。
