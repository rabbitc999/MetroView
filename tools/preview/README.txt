电脑版地铁线路图预览（tools/preview）

改完 map/src/*.ts / map/json/*.json 后，想在电脑上直接看效果，不用装 APK：
滚轮缩放、拖拽平移、随时切城市和未来模式。

地图源码在仓库根 map/（TS 模块 + json/ 线网数据）；改完先执行 node map/build.mjs，
生成 app/src/main/assets/html/map.js 并把 map/json 复制进 assets/map/，
预览页加载的是生成产物（Gradle 构建也会自动编译/复制）。

用法
----
    powershell -ExecutionPolicy Bypass -File tools/preview/start_preview.ps1

会自动起一个本地静态服务并打开浏览器（默认 http://127.0.0.1:8731）。
加 -NoBrowser 只起服务；-Port 8732 换端口。

务必用脚本打开，不要双击 index.html：
预览页用 fetch() 读城市 JSON，file:// 下会被浏览器同源策略挡住。

操作
----
  滚轮          缩放（d3.zoom 自带）
  拖拽          平移
  +  / −        按 1.25 倍缩放（也支持键盘 + -）
  重置 / Home   回到初始视图（双击空白处也行）
  顶栏          切城市、未来模式、打开任意 JSON（也可以直接把 JSON 拖进窗口）

为什么不直接打开 assets/html/map.html
------------------------------------
1. map.html 用 file:///android_asset/ 引脚本，浏览器里不存在这个路径；
2. 城市 JSON 里 stations 是数组，map.js 要的是按站名索引的对象
   （Android 侧由 MetroV2.applyTransforms 转换，此处写了等价转换）；
3. 离线底图已移除，预览只画线网，不再需要 netmap 瓦片。

加载的是 assets/html 下的构建产物：map.js 由 map/src/*.ts 编译，map.css 与 d3.min.js 原样使用。
（历史线网功能已移除，原先的 history.js 不再加载。）
所以这里看到的效果 = 手机上看到的效果。

两个实现坑（改这个文件时注意）
------------------------------
- 整个脚本包在 IIFE 里：map.js 是普通脚本、往全局塞了几十个变量，
  我这边任何同名顶层 const/let 都会让 map.js 整份解析失败。
- 缩放/重置必须用 d3.select(...) 包一层再 .transition()：
  querySelector 返回的是 DOM 元素，没有 .transition()，会静默失效。
