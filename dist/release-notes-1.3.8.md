# v1.3.8

## 线网数据源码迁移

- 16 城线网 JSON 源码从 `app/src/main/assets/map/` 迁到仓库根目录 `map/json/`，`app/src/main/assets/map/` 改为纯构建生成目录，整个目录不再入库。
- `map/build.mjs` 新增数据同步：把 `map/json/` 原样复制到 `assets/map/`，并清理源码里已删除城市的旧副本；`--check` 同时校验线网副本是否最新。
- Gradle 任务 `buildMapAssets` 的输入/输出覆盖 `map/json` 与 `assets/map`，并额外挂到 `test*` 任务之前：干净检出后直接跑单测或构建 APK 都会自动生成线网副本。

## 校验与工具同步

- 回归脚本开始前先运行 `node map/build.mjs` 备好生成资源；APK 内容核对改为从 `map/json/` 读取 16 城清单。
- 修复 `unify_maps.py` 里北京局运营线路清单引用了线网中不存在的 S2/HMX/TMX 导致校验失败的问题，恢复与当前 33 条线路一致。
- 单测改为直接读取 `../map/json/`；`route_planner.py`、`unify_maps.py`、`verify_station_coords.py`、`calibrate_city.py` 与预览启动脚本的默认/示例路径同步更新。
- README、AGENTS 与开发指南同步 `map/json/`、`map/src/`、`assets/html/`、`assets/map/` 的源码/生成产物边界。

## 验证

- 10/10 回归通过，203 项单测 0 失败 / 2 跳过。
- full debug / release 均构建通过，APK 16 城线网齐全，0 瓦片 / 0 ML Kit，`assets/html/` 四份前端资源与 `assets/map/` 16 城数据齐全。
