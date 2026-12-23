# AGENTS.md

给接手这个仓库的 AI / 协作者。只写“改代码前必须知道的事”，架构细节看 `doc/02-开发指南.md`，用户用法看 `doc/01-使用指南.md`。

## 0. 快速开始

```bash
export JAVA_HOME="/c/Program Files/Java/jdk-22"   # 按本机实际路径改
./gradlew assembleFullDebug --offline --console=plain
adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk
adb shell am force-stop com.rabbitc.subway
adb shell am start -n com.rabbitc.subway/.activity.MainActivity
```

- 只发一个 `full` 包；APK 路径保留 `-full` 后缀。
- 当前版本 1.3.8；下一版 1.3.9。
- 改完跑 `python tools/regression_check.py`，当前基线 10/10、203 项单测 0 失败 / 2 跳过。
- 看界面用真机/模拟器截图，不要靠代码猜。

## 1. 项目是什么

- 包名 `com.rabbitc.subway`，Android 地铁浏览 + 路径规划 + 求职助手。
- 地铁是 Metro Editor 的纯消费端：只读地图 JSON，不编辑。
- 内置 16 城：北京、上海、广州、深圳、合肥、南京、徐州、成都、重庆、郑州、天津、苏州、西安、哈尔滨、杭州、武汉。
- 一个 JSON 可能装多个城市：`key_city` + `other_cities`，站点/线路各自带 `city`。
- 求职助手在 `jd/`，Kotlin，独立数据目录 `filesDir/jd/`。

**已删除，不要加回来**：

- 离线瓦片底图 / `src/tiles/` / `basemap` 渲染层
- 本地 OCR / ML Kit / `ocr` flavor
- `lite` / `tiny` flavor
- 历史线网地图（`HistoryActivity` / `TimelineView` / `history.js`）

历史行程 `TripHistory` 是另一件事，保留。

## 2. 硬规则

1. 普通页面和聊天骨架用 XML 布局；逻辑只做绑定。求职助手的聊天图片 / WebView 渲染可以代码建 View，但颜色、尺寸必须引用资源。
2. 颜色只引用 `colors.xml` 的 QQ 色板；主操作 `qq_blue` 白字，次级 `qq_blue_soft` + `qq_blue_dark`，危险 `qq_danger`。
3. Material3 按钮上色用 `app:backgroundTint`；styles.xml 里用无命名空间的 `<item name="backgroundTint">`。
4. 全应用锁竖屏：每个 `<activity>` 都加 `android:screenOrientation="portrait"`，新增 Activity 同样。
5. 头像用 `ShapeableImageView` + 50% 圆角，不用 `ImageView` / `clipToOutline`。
6. 不持久化 `content://` URI；相册/拍照结果先复制进 `getFilesDir()`，只存本地文件名/路径。
7. `com.rabbitc.subway.*` 子包用 `R` 必须显式 `import com.rabbitc.subway.R`。
8. 菜单统一从左侧滑出（`DrawerLayout` + `Gravity.START`）；首页/地图页/城市详情页标题栏头像均可点击打开；主界面左缘保留手势排除区。
9. 顶层三页带底栏，切换用 `CLEAR_TOP|SINGLE_TOP`；二级页 include 浅蓝标题栏，不带底栏。
10. 图标用 vector drawable，不用 emoji / 文字符号；compound drawable 配 `app:drawableTint`。

## 3. UI 规范

- 只做浅色，不跟随系统深色。
- 主色 `#12B7F5`，深蓝 `#0096D6`，浅蓝容器 `#E1F4FF`，标题栏 `#EAF5FC`，页面底 `#F5F6F8`，卡片 `#FFFFFF`，主文字 `#1A1A1A`，次文字 `#8A8A8A`，分割线 `#ECECEC`，危险 `#E24B4A`。
- 页面边距 12dp；卡片 padding 12/14/10；卡片间距 10dp；标题栏 56dp；列表行 44dp；按钮 40/44dp；圆角 12–16dp；无描边、无阴影。
- 两列表格用横向 `LinearLayout`：标签 `wrap_content` 不给 weight，值 `0dp + weight=1 + gravity=end`。不要用 `TableLayout` 承载长文本。
- 空字段整行 `GONE`，不显示“公司未识别 / 位置未识别 / 技能标签未识别”这类占位。
- 聊天页专用样式：`QqChatHeadBar / QqChatHeadTitle / QqChatComposer / QqChatInput / QqChatToolBar / QqChatRow(.Ai/.User) / QqChatBubbleBox(.Ai/.User/.Error) / QqChatBubbleText(.OnUser/.Error)`。改聊天 UI 先复用这些，不要再写一套。

## 4. 数据口径

### 4.1 双时间轴

- `is_future`（未来才开通）与 `is_future_removed`（现在有、未来撤销）互斥。
- 现在模式只认非 `is_future`，未来模式只认非 `is_future_removed`。
- 影响建图、里程、方向胶囊、线路标签、地图渲染；改一处要六处一起看。

### 4.2 未开通 / 过站不停

- 部分开通线的未开通站：`stations[].lines[].status = "pending"`。
- 过站不停：`direction.station[].status = "pending"`，建图时跳过并把两侧距离并成跨站区间。
- 整线 / 整段未开通：方向 `is_future`。
- 新增暂缓站，`stations[].lines` 与 history 两处都要写；判断用 `StationUtils.isUnavailableStatus()`。

### 4.3 其他

- JSON 坐标全是 WGS-84。
- 站名在单个 JSON 内是全局唯一键；跨城重名必须消歧。
- 虚拟换乘：`virtual_transfers[]` 建站外步行边。
- 内置地图只从 APK assets 直读，不再落 `files/maps/` 副本；`files/maps/` 里只有用户导入/实测文件。源码在 `map/json/`，构建时复制到 `assets/map/`。
- 地图 JSON 由外部生成，改前确认不会被下一次导出覆盖。
- `background` 底图由工具生成：`gpkg_background.py` 出水/绿地/建筑，`gpkg_roads.py` 出 `road` 普通公路与 `highway` 高速（OSM 分省 GPKG 在 `D:/Desktop/Workspace/OSM/`）。道路压在水/绿地之上、线网之下；新增底图要素要同步 `map/src/background.ts` 的 `backgroundInit()`。

### 4.4 地图源码（map/）

- 地图源码都在仓库根目录 `map/`：
  - `src/*.ts`：前端脚本，按模块拆分（types / state / history / geometry / sizing / background / network / route / styles / render / bridge / ui / main）；
  - `map.html`、`map.css`：页面与样式源码；
  - `json/*.json`：16 城线网数据源码。
- `node map/build.mjs`（零依赖，需 Node.js 22.13+）做两件事：去 TS 类型后拼成 `app/src/main/assets/html/map.js` 并同步 html/css；把 `map/json/` 原样复制到 `app/src/main/assets/map/` 并清理已删城市旧副本。
- Gradle 任务 `buildMapAssets` 挂在 `preBuild`、各 `merge*Assets` 与 `test*` 之前：构建 APK、跑单测都会先编译前端并复制线网 JSON。
- `assets/html/` 下的 `map.js` / `map.html` / `map.css` 和整个 `assets/map/` 都是生成产物，已被 `.gitignore` 排除，不要手改；`assets/html/d3.min.js` 是离线依赖（Android 内部 WebView 不联网），保留入库，构建不重写它。
- 改前端只改 `map/src/*.ts`（或 `map/map.html` / `map.css`），改线网数据只改 `map/json/*.json`。

## 5. 求职助手

### 5.1 数据流

```text
文本 / 截图
  → JdVisionImport + JdVisionImportParser（视觉模型结构化 JSON）
  → JdParser + JdAddress + JdPlace + JdTags（本地兜底）
  → JdPipeline.recordFromFields / recordFromText
  → JdCommuteResolver（按目标城市）
  → JobScorer（90 分制）
  → JdRecordStore（records.jsonl）
  → ChatEngine / GreetingGenerator / ResumeTailor
  → ResumePdfExporter
```

### 5.2 字段与兜底

- `JdFields`：title、company、salary、salaryMinK/MaxK/Months、city、district、area、address、experience、education、companyStage/Scale/Industry/Website、jobType、department、headcount、workSchedule、publishedAt、deadline、skills、responsibilities、requirements、welfare、jdText、hrName/Company/Title。
- 图片 prompt 要求模型只输出 JSON；AI 非空字段覆盖本地解析，JSON 失败退回文本。
- 地址兜底：标签 → 街道级整行打分 → 通勤退商圈/区名。
- 城市/商圈兜底：已有字段 → 详细地址拆 → 原文城市行拆。
- 标签清洗：`STM32,|,计算机相关专业` 拆开，去空串/纯标点/`无/暂无/不限`。

### 5.3 评分与通勤

- `ScoringConfig` 是评分口径唯一来源；`JobScorer` 出通勤/待遇/薪资/附加，经验系数乘总分。
- 地铁通勤：`metroMinutes` 只传列车分钟，`stationKm` 只传步行公里；不要重复加步行，否则通勤分恒 0。
- `JdCityMetro` 按目标城市独立建图，不切 `DataCache.keyCity`；候选文件先 `key_city` 再 `other_cities`。
- 公司定位：详细地址 → 商圈 → 区名 → 站名直配；只在候选图内找站。
- 没有地铁数据：有坐标走 `WALK`，无坐标切 `MANUAL` 提示手填。
- 已有档案不会自动重算，需要重新选模式或保存。

### 5.4 聊天与图片

- 每个 JD 一个 `chats/<jdId>.jsonl`；图片在 `chats/images/`。
- 选图即 `appendUserMessage`，只存文件名；发送 `appendUser=false`，避免重复。
- 纯图片消息不显示文字气泡。
- 注入的 JD/个人情况用 `visibleTranscript()` 过滤，不进聊天流。
- `RichContent` + `HtmlPreview`：```svg / ```html 用 WebView 渲染，全屏可缩放；JS 开但无 `@JavascriptInterface`，禁 file/content。
- WebView 离开页面必须 `destroy()`。

### 5.5 提示词模板

- 文案只在 `app/src/main/resources/prompts/`：`.tmpl` 走引擎，`defaults/` 下的 `.txt` 是设置页四项默认值（按原文读，里面是用户占位符）。
- 引擎在 `jd/prompt/TemplateEngine.kt`，语法与 JdAssistance 一致：`{{a.b}}` / `{% if %}` / `{% for %}` / `{% include %}` / `{# #}`。缺变量为空串。
- 取用只走 `jd/prompt/Prompts.kt`。别再在 Kotlin 里 `buildString { appendLine("【岗位信息】") }`，新提示词 = 加模板 + 加一个类型化入口。
- 空字段整块去掉用 `{% if %}`；行内中性词（未知/未写）在 `Prompts` 里定，模板不管兜底。
- 模板随 APK 打在 `prompts/` 根目录（Java 资源，不是 Android res），单测同一套 classpath；改文案不用重编 Kotlin。
- 写 KDoc 提到路径时别出现裸 `/*`（Kotlin 块注释会嵌套，`prompts/*.tmpl` 会把注释吃到文件尾）。

## 6. 构建与回归

```bash
./gradlew assembleFullDebug --offline --console=plain
./gradlew testFullDebugUnitTest --offline
python tools/regression_check.py
```

回归 10 步：线网一致性 → 深圳基线 → 地图构建与语法/一致性 → 已删功能残留 → 资源引用 → 录制语料 → JVM 单测 → 具名回归 → full debug/release → APK 内容核对（开始前先运行 `node map/build.mjs` 备好生成资源）。

- 单测基线 203 项，0 失败 / 2 跳过（需真实 API Key）。
- 具名回归 `JD-CHAT-001…007`。
- APK 必须 16 城齐全、0 瓦片 / 0 ML Kit。
- 警告 `MultiStopPlanActivity 未经检查`、`已过时 API` 可忽略。

## 7. 已知坑

- 改了 assets 地图但界面没变：确认重新构建并重装 APK（内置地图不再有磁盘副本）。
- 改了 `map/src/*.ts` 没生效：构建会由 `buildMapAssets` 自动重编译；本地预览前先跑 `node map/build.mjs`，别直接改 `assets/html/map.js`（生成产物，不入库）。
- `assets/html/d3.min.js` 必须保留（WebView 不联网，不能换 CDN）；构建脚本缺它会直接报错。
- 聊天图片/HTML 不是纯文本，别在 `bindBubble` 里只设 `text`。
- `JdImportActivity` 识别成功会自动建档案并进会话；字段不完整时不能强建。
- 图片识别必须 vision 模型；纯文本模型返回 400。
- 不要在新代码里引用已删除的 `basemap` / `ocr` / lite 资源。
- 文档不要写变更日志；历史看 `git log`。当前文档只有 `README`、`doc/01`、`doc/02`，旧深度笔记在 `doc/archive/`。

## 文档与提交规范

- **文档描述**：README 与文档的段落、介绍类文字不要用「标签：说明」式写法（`LABEL：XXX`），直接写成自然完整的句子；项目符号条目（`- **功能**：说明`）不在此限。
- **提交信息**：用简短的中文直接说清改了什么，例如 `更新README.md`、`补充 AGENTS.md 文档规范`；不加 emoji，不写无意义的前缀（如 `feat:` / `chore:`）。
