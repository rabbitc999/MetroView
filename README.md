# Metro View

一个 Android 地铁线路浏览、路径规划与求职助手 App。

地图数据来自桌面端编辑器 [Metro Editor](https://github.com/rabbitc999/MetroEditor)，App 只负责阅读和计算，不内置编辑功能。除了地铁，还把「导入 JD → 评分 → 生成招呼语/简历 → 导出 PDF」做进了一个本地优先的求职助手。

## 能做什么

**地铁**

- 16 座城市的地铁线网浏览：北京、上海、广州、深圳、合肥、南京、徐州、成都、重庆、郑州、天津、苏州、西安、哈尔滨、杭州、武汉
- 起终点查询，支持最短时间、最少换乘、更多方案，可自定义距离/换乘/时间/拥挤/票价权重
- 路线详情：分段乘坐、换乘步行、票价、耗时、发车间隔、拥挤度
- 线路详情：方向切换、站点列表、运营时间、技术参数、线路示意图
- 城市详情：里程、计价规则、特殊线路票价、运营公司
- 收藏路线、历史行程、通勤距离、站点打卡、照片记录
- 虚拟换乘（出站步行换乘）、未来线路模式
- 局域网 TCP/UDP 多端同步：打卡、行程、投递记录、求职配置、简历主稿

**求职助手**

- 导入 JD：粘贴文本，或选招聘截图交给视觉模型识别
- 自动识别职位、公司、薪资、城市/区/商圈、详细地址、经验学历、技能、职责、要求、福利、HR、公司规模/融资阶段、用工性质、部门、招聘人数、作息、发布/截止时间等
- 90 分制评分：通勤 + 待遇 + 薪资 + 附加；另有 100 分制字段匹配
- 三种通勤口径：坐地铁、纯步行、手填分钟。地铁按 JD 目标城市单独查图，不依赖主界面当前城市；没有地铁数据的城市自动降级为步行/手填
- AI 招呼语与定制简历；没有 API Key 时招呼语降级为模板
- 和 AI 对话：文字、图片、SVG/HTML 卡片，可全屏预览
- 全屏微调招呼语/简历，导出 A4 PDF；支持证件照与正文插图

## 截图

<table>
<tr>
<td align="center"><img src="image/query.png" width="230"><br><sub>路线查询</sub></td>
<td align="center"><img src="image/route_detail.png" width="230"><br><sub>路线详情</sub></td>
<td align="center"><img src="image/map.png" width="230"><br><sub>线路地图</sub></td>
</tr>
</table>

## 安装

- Android 12（API 31）及以上
- 不上架应用商店，直接安装 APK
- 全应用锁定竖屏

```bash
adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk
adb shell monkey -p com.rabbitc.subway 1
```

## 快速上手

### 查地铁

1. 首页填起点、终点，选「最短时间 / 最少换乘 / 更多选项」。
2. 点查询，结果卡会给出耗时、票价、换乘次数与分段路线。
3. 底栏「地图」看线网；「城市详情」看里程、票价规则和运营公司。
4. 右滑抽屉里还有收藏、历史行程、通勤距离、站点打卡等入口。

### 导入一份 JD

1. 抽屉进入「求职助手」→「导入 JD」。
2. 粘贴招聘文本，或点「识别 JD 截图（AI）」选一张截图。
3. 字段能识别完整时，App 会自动建档案并直接打开这个岗位的 AI 会话；识别不全则回填输入框，让你检查后手动保存。
4. 详情页可以改原文、改字段、切换通勤模式、重新算分。
5. 生成招呼语或定制简历，全屏微调后导出 PDF。

### 配置 AI

「求职设置」里填 OpenAI 兼容端点、模型名和 API Key。Key 只存本机 `filesDir/jd/ai.json`。

- 文字生成：任意兼容 Chat Completions 的模型。
- 图片识别：模型必须支持图片输入（vision）。纯文本模型会返回 400。
- 不填 Key 也能用：评分、通勤、模板招呼语、PDF 导出都不依赖网络。

## 通勤是怎么算的

求职助手不复用主界面当前加载的城市，而是按 JD 自己的城市单独读取线网：

- 有独立地图文件的城市（如深圳）直接建图。
- 地图里隐含的城市（如东莞在深圳/广州地图的 `other_cities` 里）会扫描候选文件，选能落到公司站/住处站的那份。
- 公司定位按「详细地址 → 商圈 → 区名 → 站名直配」逐级兜底。
- 目标城市没有地铁数据（如宿州）时：有住处和公司坐标就按直线步行估算；坐标不全就提示手填分钟。

## 数据与隐私

所有业务数据默认只在本机：

```text
filesDir/jd/
├── ai.json          AI 端点与 Key
├── profile.json     个人信息与简历结构
├── scoring.json     评分口径
├── records.jsonl    JD 档案
├── resume_main.md   简历主稿
├── jd_rules.json    JD 解析规则
├── templates.json   招呼语模板与 AI 提示词
├── chats/           每个 JD 的 AI 会话与聊天图片
├── images/          简历图片
└── exports/         PDF 与配置备份
```

联网只发生在：调用你配置的 AI 接口、高德地理编码（填了 Key 时）、GitHub 版本检查（可关闭）。没有自建服务器。

## 从源码构建

前置：Android Studio / JDK 11+ / Android SDK 35。

```bash
export JAVA_HOME="/c/Program Files/Java/jdk-22"   # 按本机实际路径改
./gradlew assembleFullDebug --offline --console=plain
./gradlew testFullDebugUnitTest --offline
python tools/regression_check.py                # 10 步完整回归，含 APK 构建与内容核对
```

当前只发一个 `full` 包，产物：

```text
app/build/outputs/apk/full/debug/app-full-debug.apk
app/build/outputs/apk/full/release/app-full-release.apk
```

更细的开发说明见 [`doc/02-开发指南.md`](doc/02-开发指南.md)。

## 目录速览

```text
app/src/main/java/com/rabbitc/subway/
├── activity/   页面
├── adapter/    列表适配器
├── algroithm/  建图、寻路、时间与票价（包名历史拼写，未改）
├── data/       地图缓存、加载、解析
├── jd/         求职助手：解析、评分、通勤、AI、聊天、PDF
├── network/    TCP/UDP 多端同步
├── utils/      工具与口径
├── view/       地图/线路示意图
└── widget/     通用控件
app/src/main/assets/map/   16 城线网 JSON
doc/                       使用与开发文档
tools/                     数据脚本、回归、调试工具
```

## 文档

- [使用指南](doc/01-使用指南.md)：每个功能怎么用、常见问题
- [开发指南](doc/02-开发指南.md)：架构、数据、算法、求职助手、构建与验证
- [文档索引](doc/00-索引.md)
- [归档文档](doc/archive/)：早期深度笔记，可能已过时

## 相关资源

- [Metro Editor](https://github.com/rabbitc999/MetroEditor)：地图数据编辑器
- [D3.js](https://d3js.org/)：地图渲染
- [Gson](https://github.com/google/gson)：JSON 解析

## 许可证

Apache License 2.0，详见 [LICENSE](LICENSE)。
