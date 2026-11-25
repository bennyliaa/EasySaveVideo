# EasySaveVideo Phase 2 技术需求文档：通用视频搜索、本地解读验证与网页嗅探增强

| 属性 | 内容 |
|---|---|
| 基线 | `EasySaveVideo main @ fe9e417` / `Specification v0.3_CN` / `2026-11-24` |
| 范围 | Android 主工程（`com.easysavevideo.app`，`minSdk = 30`）—— 通用发现（`modules/discovery`）、端侧本地验证（`modules/verification-local`、`app/.../discovery`）、内置浏览器嗅探与保存链路（`app/.../browser`、`app/.../save`、`modules/save`） |
| 战略方向 | 停止新增特定视频平台私有接入，全面转向通用搜索结果解读、纯端侧本地验证增强与通用网页视频嗅探 |
| 关联文档 | [02 Phase 2 开发里程碑与阶段门禁计划](02_Phase2_Development_Milestones.md)、[v0.3 技术实现要求](../EasySaveVideo_Spec_v0.3_CN/04_Technical_Requirements.md)、[v0.3 开发里程碑](../EasySaveVideo_Spec_v0.3_CN/03_Development_Milestones.md) |
| 合规与证据边界 | 严守 `robots.txt` 与站点访问控制，禁止绕过 DRM/CAPTCHA/登录保护；仅借鉴开源工具设计思路，禁止拷贝 GPL/AGPL 代码；Android 内嵌浏览器与离线渲染引擎已全面迁移至 **Mozilla GeckoView 153 (`arm64-v8a`, MPL-2.0) + 内置 WebExtension `esv-gecko-bridge`**（零 `android.webkit`/`androidx.webkit`），保持 **96** 个已审查 runtime artifacts 边界（以 GeckoView 153 与 SnakeYAML 2.2 替换 `androidx.webkit:webkit:1.17.1`）及全部闭合门禁（`movAdmissionEnabled = false`、`conversionExecutionEnabled = false`、`INTERPRETER_ENABLED = false`、`acceptThirdPartyCookies = false`）；本文为规范性技术需求，具体阈值须以 `P2-M0` 本地样本基准实测校准，不伪造未测成功率 |

---

## 第 1 章 背景、战略转向与现状基线诊断

### 1.1 战略转向目标

随着视频分发场景的碎片化与商业平台反爬策略持续变化，逐一对接特定视频平台的私有接口或维护易碎的站点解析规则，既不符合 `EasySaveVideo`“去中心化、轻量可控、通用保存”的定位，也会带来高昂的维护与合规成本。Phase 2 确立以下战略转向：

1. **发现来源通用化**：往后不再接入新的特定商业视频平台私有适配器，以通用搜索引擎聚合结果（如 SearXNG 及已有合规开源公共源）作为主入口。
2. **手机端解读与关键词匹配强化**：在无额外外部验证服务器的纯手机端架构下，把算力和有限的网络预算集中在“最符合用户搜索关键词的真视频网页”上，避免非视频页面与不相关结果耗尽配额。
3. **浏览器网页嗅探通用化升级**：汲取 GitHub 主流开源网页视频嗅探工具与通用提取框架的成熟设计，补齐无后缀流媒体 URL、MSE/`blob:` 动态流、跨域 `<iframe>` 播放器与防盗链 `Referer`/`Origin` 上下文缺失等核心短板。

### 1.2 现状代码级基线诊断

对 `main @ fe9e417` 现有代码的逐模块核查表明，当前系统已具备严格的隐私隔离、预算管控与零外部依赖安全护栏，但在“通用搜索效率”、“端侧静态验证覆盖率”和“通用网页媒体嗅探能力”上存在以下 10 项具体瓶颈：

| 领域 | 所在模块与文件 | 现状实现机制 | 核心瓶颈与问题 |
| :--- | :--- | :--- | :--- |
| 搜索候选入池 | [ValidationPipeline.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ValidationPipeline.kt#L8-L103) | `CandidateUrlPool` 按 `linkedMapOf` 插入（FIFO）顺序弹出候选；每页验证受 `maxValidationsPerPage` 限制（[AndroidDiscoveryController.kt](../../../app/src/main/kotlin/com/easysavevideo/app/discovery/AndroidDiscoveryController.kt#L972-L976)：省电 4 / 均衡 10 / 积极 20） | 验证前完全不评估关键词匹配度与视频页概率。百科页、标签聚合页、纯文本新闻若排在靠前位置，会直接耗尽本地验证配额 |
| 关键词相关性匹配 | [ResultPool.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ResultPool.kt#L84-L345) | 已有完整的 CJK 二元组/单元组 + Latin 整词匹配与 NFKC 归一化评分（`parseQueryTerms` / `scoreResult`），但仅作用于 `ResultPool` 中**已验证结果** | 优异的匹配能力未前置复用到“验证前候选排序”和“待验证网页展示排序” |
| 待验证网页池 | [PendingCandidates.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/PendingCandidates.kt#L15-L98) | `PendingCandidatePool` 按插入顺序保存未验证/未确认候选，仅做安全清洗与按 URL 合并 | “待验证网页”标签页缺乏按搜索关键词相关性与视频线索排序，噪音条目靠前 |
| 本地验证读取与编码 | [LocalVerificationEngine.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalVerificationEngine.kt#L187-L360) | `MAX_PAGE_BYTES = 524_288L`（512 KiB）；超出即中止并返回 `UNKNOWN`；要求 `Content-Type == text/html`、`charset == UTF-8`，且以 `CodingErrorAction.REPORT` 解码 | 现代 SSR 视频页/资讯页 HTML 常超 512 KiB，`JSON-LD`/`og:video` 在 `<head>` 中却因整页超限被一刀切放弃；`application/xhtml+xml` 与 GBK/GB18030 中文网页以及偶发乱码字节会导致整页判空 |
| 验证后融合与复核 | [LocalVerificationEngine.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalVerificationEngine.kt#L433-L440) | 验证成功直接返回网页提取的 `RawVideoResult`，未参考 `CandidateUrl.sourceReported`，也未对照 `SearchProfile.query` | ① 网页缺少时长/封面时未低优先级补齐引擎上报元数据；② 未做关键词一致性复核，页面侧边栏无关推广短片可能以高分进入“已核验来源” |
| 本地 HTML 解析器 | [LocalHtmlEvidenceParser.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalHtmlEvidenceParser.kt#L37-L244) | 仅支持 `JSON-LD VideoObject`、`og:video`/`twitter:player`、直出 `<video>`；且在 `isEligibleVideo()` 中无条件排除了 `<article>` 祖先节点下的 `<video>` | ① `<article>` 排斥误杀大量正文嵌视频页面；② 缺少 Schema.org Microdata、延迟加载属性（`data-src`/`data-hls`）、SSR JSON/常见开源播放器配置、视频 `<iframe>`/oEmbed 静态线索 |
| 离线动态验证沙箱 | [AndroidLocalVerificationRenderer.kt](../../../app/src/main/kotlin/com/easysavevideo/app/discovery/AndroidLocalVerificationRenderer.kt) | 原基线使用断网 WebView 沙箱且限制 `html.size <= 65536`；现重构为独立私有上下文无头 `GeckoSession` + 一次性 `127.0.0.1` HTTP + 严格 CSP + `webRequestBlocking` + `extractVerificationHtml`，并扩容至 256 KiB | 64 KiB 阈值过小会导致现代内联脚本页被跳过；须在扩至 256 KiB 的同时保持零外联请求与物理槽隔离 |
| 浏览器被动媒体嗅探 | [DocumentMediaCueStore.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/DocumentMediaCueStore.kt) & [GeckoPageBridge.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt) | 原基线仅精确匹配 `.m3u8`/`.mp4`/`.mov`/`.webm` 后缀且上限 32 条；现通过内置 WebExtension `esv-gecko-bridge`（`esvNetBridge`）被动监听 `webRequest` 请求/响应头并多级分级与降噪 | ① 无后缀签名流与仅有响应 `Content-Type` 的流需要结合头信息识别；② 需抑制 `.ts`/`.m4s` 分片噪音并防止 32 条配额溢出 |
| 请求头防盗链上下文 | [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt)、[GeckoPageBridge.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt) & [BrowserSaveRequestContext.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/privacy/BrowserSaveRequestContext.kt) | 通过 `esvNetBridge`（`webRequest.onBeforeSendHeaders`）捕获并清洗公开 HTTPS `Referer`/`Origin`，在 `BrowserSaveRequestContext` 瞬态透传并按 Cookie 门店分仓 | 跨域 `<iframe>` 播放器或校验 `Referer`/`Origin` 的 CDN 流在保存阶段易因缺少真实触发来源而返回 `403 Forbidden` |
| 保存点击检测与顶栏指示 | [PageSaveDetector.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSaveDetector.kt) & [content.js](../../../app/src/main/assets/esv-gecko-bridge/content.js) | 通过 `esvPageBridge` 按需执行同源 DOM + JSON-LD + `PerformanceResourceTiming` 扫描，并联动 `DocumentMediaCueStore` 被动线索点亮顶栏 | MSE `blob:` 配合无后缀流场景与跨域 `<iframe>` 内视频需结合按需 DOM 与被动 `webRequest` 线索协同捕获 |

### 1.3 GitHub 开源网页视频嗅探与通用提取调研及许可隔离矩阵

Phase 2 参考了社区主流开源工具的设计经验，严格遵循 v0.3 规格的源码审计规则，全部以 **`REFERENCE ONLY`** 方式学习架构模式，零拷贝、零感染项目许可证：

| 开源项目 | 仓库与许可证 | 审计结论 | 重点借鉴的技术机制 | 落入 Phase 2 的设计转化 |
| :--- | :--- | :--- | :--- | :--- |
| **cat-catch（猫抓）** | `xifangczy/cat-catch` (`GPL-3.0`) | **`REFERENCE ONLY`** | 多层拦截思路（URL 规则 + `Content-Type`/请求头特征）、无后缀流识别、区分主播放清单与分片噪音、保存请求 `Referer`/`Origin` 上下文 | 转化为 `DocumentMediaCueStore` 多级置信度嗅探、分片抑制与安全 `Referer`/`Origin` 绑定；深度 `fetch`/`XHR` 观察仅作为可审阅高风险选配在后期门禁讨论 |
| **The Stream Detector** | `54ac/stream-detector` (`MPL-2.0`) | **`REFERENCE ONLY`** | 专注 HLS/DASH 清单发现（`.m3u8` / `.mpd` 与 MIME 识别），将捕获流与 `Referer`/`Origin`/`User-Agent` 上下文成对关联，Master/Variant 分组 | 转化为 `ObservedMediaCue` 上下文绑定与 HLS Master/Variant 聚重展示 |
| **Android 内嵌浏览器嗅探样本与 GeckoView 扩展架构** | `warren-bank/Android-WebCast`、`nhcodes/StreamBrowser`、`m-salehi-v/mrowser` | **`REFERENCE ONLY`** | 参考请求/响应子资源检查与点击保存确认思路；Android 已进一步以 GeckoView 内置 WebExtension `webRequest.onBeforeSendHeaders`/`onHeadersReceived` 替代旧系统 `WebViewClient.shouldInterceptRequest` | 不复制第三方代理/APK 代码，基于自有 `SystemBrowserHost` + `GeckoPageBridge` + `esv-gecko-bridge` + `DocumentMediaCueStore` 实现零页面 `fetch`/`XHR` Hook 嗅探 |
| **yt-dlp `GenericIE`** | `yt-dlp/yt-dlp` (`Unlicense`) | **`REFERENCE ONLY`** | 不依赖平台私有 API 的**级联式通用网页提取策略**：JSON-LD → OpenGraph/Twitter → Microdata → HTML5 `<video>`/`data-*` → oEmbed → 常见开源播放器配置（JWPlayer/Video.js/DPlayer/Plyr/Artplayer）与 SSR 状态块 → 视频 `<iframe>` | 转化为 `LocalHtmlEvidenceParser` 零额外网络流量的 4 类静态通用提取器 |
| **res-downloader / N_m3u8DL-RE** | `putyy/res-downloader`、`nilaoda/N_m3u8DL-RE` (`MIT`) | **`REFERENCE ONLY`** | 强调不迷信文件扩展名，结合 `Content-Type` 与文件魔数（`#EXTM3U`、ISO BMFF `ftyp`）确认媒体流；HLS 优先选 Master Playlist | 转化为保存点击时有界 `HEAD`/前 4 KiB 魔数确认（仅在无后缀可疑流触发保存时执行）与主清单置顶 |

---

## 第 2 章 规范性技术需求总表（`P2-TR-01` ～ `P2-TR-16`）

| 需求 ID | 所属模块 | 技术需求摘要 | 主要目标位置 | 核心验证信号 |
| :--- | :--- | :--- | :--- | :--- |
| `P2-TR-01` | 模块一：通用搜索解读 | 验证前候选关键词相关性 + 通用视频页概率评分预排，优先分配本地验证配额 | `modules/discovery` (`QueryRelevanceMatcher`、`CandidateRelevanceScorer`、`ValidationPipeline`) | 混杂百科/标签页与目标视频页的候选池中，高相关视频页优先入验且不突破 `maxValidationsPerPage` |
| `P2-TR-02` | 模块一：通用搜索解读 | 验证后网页权威元数据与 `CandidateUrl.sourceReported` 安全融合，保留各自证据等级 | `modules/discovery`、`modules/verification-local` | 网页缺失封面/时长时由引擎报告低优先级补全，且绝不伪造高信任 `ValidationLevel` |
| `P2-TR-03` | 模块一：通用搜索解读 | 验证后“关键词-页面内容”一致性复核，识别首页跳转与侧边栏无关宣传短片（防搜 A 出 B） | `modules/discovery` | 与搜索词严重无关的验证通过页按策略降权或退回待验证并给出明确原因 |
| `P2-TR-04` | 模块一：通用搜索解读 | “待验证网页”池（`PendingVideoCandidate`）按关键词匹配度 + 视频线索重排并展示友好线索标注 | `modules/discovery` (`PendingCandidates`)、`app/.../discovery` | 待验证列表高相关视频线索稳定靠前，不破坏既有多来源 provenance 合并与状态隔离 |
| `P2-TR-05` | 模块二：端侧本地验证 | `LocalVerificationEngine` 流式前缀保留解析：>512 KiB 页面不再整页弃权，保留前 512 KiB `<head>`/首屏做静态分析 | `modules/verification-local` (`LocalVerificationEngine`) | >512 KiB 公开视频页可提取 `<head>` 内 `JSON-LD`/`og:video`；严格计量字节上限防 gzip 炸弹 |
| `P2-TR-06` | 模块二：端侧本地验证 | 非破坏性编码与 MIME 兼容：支持 `application/xhtml+xml`、`UTF-8`/`GB18030`/`ISO-8859-1` 与 `CodingErrorAction.REPLACE` | `modules/verification-local` (`LocalVerificationEngine`、`LocalHtmlEvidenceParser`) | GBK/GB18030 中文网页与含偶发坏字节页面可正确解码标题并提取媒体证据 |
| `P2-TR-07` | 模块二：端侧本地验证 | 修复 `<article><video>` 误杀；新增 Microdata、`data-*` 延迟加载、SSR/通用播放器配置、视频 `<iframe>`/oEmbed 静态提取 | `modules/verification-local` (`LocalHtmlEvidenceParser`) | 零额外 HTTP 请求完成 4 类新型通用样本解析；保留 ReDoS 防护与广告过滤 |
| `P2-TR-08` | 模块二：端侧本地验证 | 离线沙箱 `AndroidLocalVerificationRenderer` 迁移至独立私有无头 `GeckoSession` + 一次性 `127.0.0.1` + CSP + `webRequestBlocking`，HTML 容量校准至 256 KiB | `app/.../discovery` (`AndroidLocalVerificationRenderer`)、`esv-gecko-bridge` | 65 KiB–256 KiB SPA 页面可进入离线沙箱展开；保持零外联请求、私有 `contextId` 清理、严格 CSP 与物理槽隔离 |
| `P2-TR-09` | 模块三：浏览器嗅探 | 基于 `esv-gecko-bridge`（`esvNetBridge` 被动 `webRequest`）+ `DocumentMediaCueStore` 多维被动嗅探分级（后缀 + 响应 `Content-Type` + 语义/请求头线索）及 `.ts`/`.m4s` 碎片抑制 | `app/.../browser` (`DocumentMediaCueStore`、`GeckoPageBridge`)、`esv-gecko-bridge/background.js` | 无后缀 `?format=hls`、`videoplayback?mime=video/mp4` 及明确媒体 MIME 响应稳定收录，分片与非媒体 MIME 不挤占 32 条配额 |
| `P2-TR-10` | 模块三：浏览器嗅探 | 通过 `esvNetBridge` 为 `ObservedMediaCue` 捕获并清洗请求上下文 `Referer`/`Origin`，按 Cookie 分仓并在 `BrowserSaveRequestContext` 瞬态透传至保存链路 | `app/.../browser`、`app/.../save`、`modules/save`、`esv-gecko-bridge` | 跨域 `<iframe>` 防盗链流携带精确 `Referer`/`Origin` 保存成功；无痕分仓 `firefox-private` 与普通分仓 `firefox-default` 严格隔离、退出清零且无 CRLF 注入 |
| `P2-TR-11` | 模块三：浏览器嗅探 | 保存点击时通过 `esvPageBridge` 零侵入执行 `PerformanceResourceTiming` 补抓 + 有界 `HEAD`/前 4 KiB 魔数确认（`#EXTM3U` / `ftyp` / `Content-Type`） | `app/.../save` (`PageSaveDetector`)、`esv-gecko-bridge/content.js` | MSE `blob:` + 无后缀流可由资源计时补全并通过有界首包魔数验证确认可用性；零 `window.fetch`/`XHR` Hook |
| `P2-TR-12` | 模块三：浏览器嗅探 | HLS Master vs Variant 清单智能聚重、主清单置顶及清晰度/流类型标注 | `app/.../save` (`PageSaveDetector` / 候选排序 UI) | 主流与多清晰度子流不再平铺混淆，`master.m3u8` 稳定置顶并清晰区分 |
| `P2-TR-13` | 模块三：浏览器嗅探 | 将 `DocumentMediaCueStore` 已确认被动线索按精确文档身份联动 `BrowserVideoPresenceController`，并结合 `esvPageBridge` 按需 DOM 检查 | `app/.../browser` (`SystemBrowserHost`、`BrowserVideoPresenceController`)、`esv-gecko-bridge` | 跨域 `<iframe>` 内嵌播放页即使顶层无 `<video>` 也能点亮顶栏保存提示；同文档/切标签 ABA 零错位 |
| `P2-TR-14` | 模块四：架构收敛 | 冻结商业视频平台私有扩展，统一“通用搜索 + 通用网页保存”架构与前端产品文案 | `app/.../discovery`、`app/.../save`、strings 资源 | 新增源码零平台硬编码；已有 PeerTube/Archive.org 等合规开源适配不回退 |
| `P2-TR-15` | 合规与安全护栏 | 全链路保持隐私/无痕/安全红线、96 个已审查 runtime artifacts 及全部闭合门禁；坚持零页面 JS Hook（`P2-DEC-01`） | 全相关模块与契约测试 | `:app:verifyRuntimeAdmission` 精确 96 artifacts；`movAdmissionEnabled` 等三门禁保持 `false`；契约测试零破坏 |
| `P2-TR-16` | 质量与验收门禁 | 建立本地可复现 16 类通用网页样本基准集，实测基线与增量收益并完成全量回归与真机 E2E 验收 | `modules/*/test`、`app/test`、`docs/` | `P2-M0` 基准记录完整；全量单元测试 0 失败；真机 API 31（OPPO A72 5G）与构建证据齐备 |
| `P2-TR-17` | 引擎架构升级 | 全面移除 Android `WebView` / `androidx.webkit`，以内嵌 Mozilla GeckoView 153（`arm64-v8a`，MPL-2.0）+ `GeckoRuntimeOwner`/`GeckoPageBridge` 替代系统 WebView | `app/build.gradle.kts`、`app/.../browser/gecko/`、`SystemBrowserHost.kt`、`esv-gecko-bridge/`、`third_party/geckoview-153/` | `GeckoZeroWebViewContractTest` 通过，生产源码与构建脚本零 `android.webkit`/`androidx.webkit`，APK 内含 `libxul.so`、`assets/omni.ja` 与扩展资产 |

---

## 第 3 章 模块一：通用搜索结果解读与“关键词-视频”智能匹配（`P2-TR-01` ～ `P2-TR-04`）

### 3.1 数据流与匹配闭环设计

```text
通用搜索引擎 / 公共发现源返回 ProviderPage
        │
        ▼
 [CandidateUrlPool] ─── (去重入池，上限 500)
        │
        ▼  P2-TR-01（验证前智能预排，零网络开销）
 [CandidateRelevanceScorer]
   ├── 复用 QueryRelevanceMatcher（中英分词 / 短语 / CJK bigram）计算关键词匹配分
   ├── 计算通用视频页概率分（正向：上报时长/封面、/watch /video /embed URL特征；负向：/tag /search /user 等聚合/文档路径）
   └── 按综合分降序重排取用队列 -> 优先交付给限额 ValidationPipeline (4/10/20)
        │
        ├──▶ 超出本页配额的尾部候选 ──▶ [PendingCandidatePool]（P2-TR-04 按同口径相关性降序展示）
        │
        ▼  配额内候选进入本地验证
 [LocalVerificationEngine] (静态 / 离线沙箱)
        │
        ├──▶ 验证失败/未确认 ──▶ [PendingCandidatePool]（保留线索摘要与拒绝原因码）
        │
        ▼  验证成功产出 RawVideoResult
 [Metadata Fusion & Keyword Grounding] (P2-TR-02 / P2-TR-03)
   ├── P2-TR-02：保留网页标题/视频源等高权重字段，缺失的封面/时长允许由 sourceReported 低优先级补全（不升格证据）
   └── P2-TR-03：比对网页实际标题/描述/规范URL与搜索词；若发生首页跳转或仅匹配侧边栏无关推广视频 -> 降权或退回 Pending
        │
        ▼
 [ResultPool]（“已核验来源”最终呈现）
```

### 3.2 `P2-TR-01`：验证前候选智能预排（Pre-Validation Triage）

1. **共享匹配引擎抽取**：将 [ResultPool.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ResultPool.kt#L215-L370) 中的 `parseQueryTerms`、`normalizeText`、`containsWholeWord`、`isCjkCodePoint` 与词频加权逻辑抽取为 `modules/discovery` 内部共享组件 `QueryRelevanceMatcher`，确保“验证前预排”、“待验证排序”、“已验证结果排序”三处分词与中英文口径完全一致。
2. **候选预评分函数**：为每条 `CandidateUrl`（结合当前 `SearchProfile.query`）计算确定性整数分 `preScore = keywordScore + videoLikelihoodScore`，同分时按原始到达序号（FIFO `arrivalOrder`）打破平局，保证高相关条目排在配额区间内，同时在相同分档内保留多源交错（参考 `RELEVANCE_BUCKET_WIDTH` 分桶策略）。
   - **关键词匹配项（`keywordScore`）**：评估 `sourceReported.title`（高权重）、`sourceReported.description`（中权重）以及 `pageUrl` 路径可读 slug 片段（去除追踪参数、连字符转空格后匹配，低权重）。
   - **通用视频页概率项（`videoLikelihoodScore`）**：禁止硬编码任何具体站点域名或 ID 正则，仅使用通用网页语义信号：
     - 正向信号：搜索引擎已返回有效 `reportedDurationMs > 0`；已返回合法 HTTPS `reportedThumbnailUrl`；URL 路径包含常见视频播放语义词（`/watch`、`/video`、`/videos`、`/clip`、`/media`、`/embed`、`/player`）或直接媒体扩展名（`.mp4` / `.m3u8` / `.webm`）。
     - 负向信号（仅降权、不直接丢弃）：URL 路径明显属于非单体视频页面（`/search`、`/tag/`、`/tags/`、`/category/`、`/categories/`、`/user/`、`/author/`、`/login`、`/register`、`/about`、`.pdf`、`.png`、`.jpg`），防止聚合列表页白占有限验证次数。
3. **不变量约束**：`CandidateUrlPool` 容量上限 `500`、`ValidationPipeline.maxValidationsPerPage` 预算上限（4 / 10 / 20）、前台调度门与后台 2 秒取消机制、游标/入池事务原子性以及 `Seen` 独立持久化均保持不变。

### 3.3 `P2-TR-02`：验证后元数据安全融合

当 `LocalVerificationEngine` 验证某网页成功产出 `RawVideoResult` 时，允许按“权威级别严格隔离、空缺字段安全兜底”原则融合 `CandidateUrl.sourceReported`：
- **权威优先**：`videoConfirmed`、`validationLevel`、`validationConfidence` 与真实视频载体位置**完全由本地网页验证结果决定**，`sourceReported` 永远不能将 `UNVERIFIED`/`UNKNOWN` 网页升格为已验证视频。
- **空缺兜底**：当网页自身成功验证为真视频页（如仅包含原生 `<video src="...">` 标签），但网页未写明 `durationMs` 或 `thumbnailUrl`（或 `title` 为空泛占位名）时，可回填通过安全校验（HTTPS、合法长度与规范字符检查）的 `reportedDurationMs`、`reportedThumbnailUrl`、`reportedPublishedAtEpochMillis` 或 `sourceReported.title`。

### 3.4 `P2-TR-03`：验证后“关键词-内容”一致性复核

解决通用搜索常见痛点：“某篇文章页面恰好挂着一个站内宣传小视频，结果被当成用户想找的教程视频”。
- **检查维度**：在 `RawVideoResult` 产出后、最终进入“已核验来源”前，使用 `QueryRelevanceMatcher` 对验证得到的真实网页元数据（`raw.title`、`raw.description` 与最终规范 URL）与非空 `SearchProfile.query` 再次打分，并检查两个异常信号：
  1. **站点根路径坍缩**：搜索候选原本带深层视频路径（如 `/videos/lesson-1`），本地请求跟随重定向后落到根路径 `/` 或 `/home`、`/login`。
  2. **关键词零命中飘移**：原搜索词在验证前候选标题中（或本轮查询有效词根 $\ge 2$ 时）存在明确检索词，但最终验证产出的网页标题、描述与 URL 中核心词命中率为 0，且页面证据仅来自无独立标题的弱权重普通 `<video>`。
- **处置策略**：默认策略（见决策项 `P2-DEC-03`）建议将明确发生根路径坍缩或零命中飘移的页面**降级标记为弱相关性/退回待验证网页并附说明标签**，由用户决定是否在浏览器中亲自查看，不污染“已核验来源”顶部结果。

### 3.5 `P2-TR-04`：“待验证网页”相关性排序与线索表达

- 在 `PendingCandidates` / `DiscoveryUiState` 投影层，对未进入本轮配额或本地静态验核暂未命中的 `PendingVideoCandidate` 列表，按与 `CandidateRelevanceScorer` 同口径的“关键词匹配分 + 视频页线索分”进行排序。
- 仅基于本地安全验证事实向界面输出温和提示（如“匹配关键词 · 含时长/缩略图线索”或“静态页面未直接发现视频，可点击打开浏览器播放嗅探”），严禁将 `sourceReported` 误标为“已确认含视频”。

---

## 第 4 章 模块二：手机端本地验证引擎深度增强（`P2-TR-05` ～ `P2-TR-08`）

### 4.1 级联验证与解析流水线

```text
HTTP GET (遵守 robots.txt / 最多 2 跳 HTTPS 校验重定向 / 允许 text/html 与 application/xhtml+xml)
        │
        ▼  P2-TR-05：流式读取至 MAX_PAGE_BYTES (512 KiB)
  [完整正文 <= 512 KiB]  或  [超限截断前缀 == 512 KiB (truncated = true)]
        │
        ▼  P2-TR-06：字符集探测 (Header charset -> <meta charset> 前缀 -> UTF-8 兜底) + REPLACE 宽容解码
 [LocalHtmlEvidenceParser 静态多级提取] (P2-TR-07，全部零额外网络请求)
   ├─ Tier 1 (CONF=90, STATIC_METADATA): application/ld+json VideoObject
   ├─ Tier 2 (CONF=85, STATIC_METADATA): OpenGraph (og:video*) / Twitter Card (twitter:player*)
   ├─ Tier 3 (CONF=82, STATIC_METADATA): Schema.org Microdata (itemscope itemtype=...VideoObject)
   ├─ Tier 4 (CONF=80, STATIC_DOM)     : HTML5 <video>/<source>（修复 <article> 误杀 + 识别 data-src/data-hls 等）
   ├─ Tier 5 (CONF=75, STATIC_METADATA): <link rel="alternate" type="application/json+oembed"> 与视频特征 <iframe>
   └─ Tier 6 (CONF=72, STATIC_METADATA): 受限字节预算内 SSR JSON / 常见播放器配置中的公开 HTTPS 媒体源
        │
        ├──▶ 任意一层命中且非挑战页 ──▶ 返回 PAGE_EVIDENCE
        │
        ▼  全部静态层未命中 & 非截断页 & 允许动态渲染 & 长度 <= 256 KiB (P2-TR-08)
 [AndroidLocalVerificationRenderer] (独立私有 contextId 无头 GeckoSession + 127.0.0.1 一次性响应 + CSP + webRequestBlocking)
```

### 4.2 `P2-TR-05`：流式前缀保留解析（解决 >512 KiB 网页直接弃权）

改造 [LocalVerificationEngine.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalVerificationEngine.kt#L180-L360)：
1. **不再因 `Content-Length > bodyCap` 拒绝读取**：即使响应头声明 `Content-Length` 为 1.5 MiB，只要网络状态与预算允许，允许从响应流**读取最多 `bodyCap`（512 KiB）前缀后主动停止** 并关闭流（不再因读满 `bodyCap` 而将整份结果置 `null`）。
2. **`readIdentityBody` 与 `readGzipBody` 前缀安全**：
   - `readIdentityBody` 读满 `bodyCap` 时截断返回前缀字节并标记 `truncated = true`。
   - `readGzipBody` 必须严格同时限制**解压前线缆字节数上限**（防止 gzip 压缩炸弹耗尽流量/CPU）和**解压后缓冲区上限（`bodyCap`）**；任一到达上限即优雅停止解压并返回已获得的合法前缀 + `truncated = true`。
3. **计费与安全边界**：截断情况与原 `length < 0` 一致保留保守计量标记，且**严禁将 `truncated = true` 的残缺 HTML 送入 `AndroidLocalVerificationRenderer`**（避免未闭合标签在动态沙箱中触发无效脚本报错），仅送入 `Jsoup` 执行容错 DOM/Meta 静态提取。

### 4.3 `P2-TR-06`：编码与 `Content-Type` 非破坏性兼容

1. **MIME 扩充**：页面验证除 `text/html` 外，允许 `application/xhtml+xml`（`robots.txt` 仍严格保持 `text/plain`）。
2. **字符集解析优先级**（参考浏览器 HTML 嗅探规范但仅限安全白名单，不支持危险奇异编码）：
   1. HTTP 响应头 `Content-Type` 显式 `charset=`；
   2. 字节流前 2 KiB ASCII 安全扫描 `<meta charset="...">` 或 `<meta http-equiv="content-type" content="...charset=...">`；
   3. 均缺失或不在支持集时默认 `UTF-8`。
   - 白名单支持：`UTF-8`、`GB18030`（向下完整兼容 `GBK` / `GB2312` 中文站点）、`ISO-8859-1`。
3. **容错解码**：将 `LocalVerificationEngine.kt` 与 `LocalHtmlEvidenceParser.kt` 的静态文本解码从 `CodingErrorAction.REPORT` 改为 `CodingErrorAction.REPLACE`，避免页面底部一条评论或统计代码里夹杂个别损坏多字节序列导致整页静态证据作废。

### 4.4 `P2-TR-07`：修复误杀并新增 4 类零额外流量静态证据提取

在 [LocalHtmlEvidenceParser.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalHtmlEvidenceParser.kt) 中重构并扩展静态解析链（全程零新增 HTTP 请求）：

1. **修复 `<article>` 内 `<video>` 误杀**：
   - 从 `isEligibleVideo()` 的强制排除列表移除无条件的 `it.tagName() == "article"`。
   - 保留对不可见元素（`hidden`、`aria-hidden="true"`、`display:none`、`visibility:hidden`、宽高为 `0`）、噪音父容器（`svg`、`aside`、`template`、`noscript`）及广告标记（`ad`/`ads`/`advert`/`sponsored`）的过滤。
   - 当页面仅存在嵌入 `<article>` 内的 `<video>` 时，要求该 `<video>` 至少具备有效媒体源（`src` / `<source>` / 延迟属性 / `poster`）且非纯 1×1 追踪尺寸。
2. **新增 Tier 3 — Schema.org Microdata 提取**：
   - 扫描有限数量（上限 16 个）带有 `itemscope` 且 `itemtype` 包含 `schema.org/VideoObject`（大小写不敏感）的节点，读取其子孙 `itemprop`（`contentUrl`、`embedUrl`、`name`、`description`、`thumbnailUrl`、`duration`、`uploadDate`），严格复用 `safeUri` / `resolveSafeUri` 与广告源过滤。
3. **新增 Tier 4b — HTML5 延迟加载属性支持**：
   - 在 `extractVideoSources` 中除 `src` 与 `<source>` 外，补充解析通用播放器容器与 `<video>` 上的 `data-src`、`data-video-src`、`data-video-url`、`data-hls`、`data-hls-url`、`data-mp4`、`data-stream` 等常见通用属性（须同时通过公开 HTTPS 校验及扩展名或上下文媒体语义确认）。
4. **新增 Tier 5 — oEmbed 声明与视频特征 `<iframe>` 线索**：
   - 检测 `<link rel="alternate" type="application/json+oembed" href="...">`（或 `text/xml+oembed`），或包含明确视频播放语义的 `<iframe>`（例如允许全屏 `allowfullscreen` / `allow*="fullscreen"` 且 `src` 路径含 `/embed/`、`/player/`、`video`、`watch`，并且宽高非广告条幅比例、未命中广告域名）。
   - 不在静态解析器内额外追踪外链；若命中合规嵌入源，则产出指向该公开嵌入页/播放器的 `PageEvidence`（置信度低于直出源 `CONFIDENCE_DOM_VIDEO`），供用户一键在内置浏览器打开嗅探。
5. **新增 Tier 6 — 受限 SSR JSON / 常见播放器配置扫描**：
   - 仅检查页面前 `MAX_INLINE_SCRIPT_SCANS = 24` 个内联 `<script>`（单个文本截取/限制扫描长度 `<= 128 KiB`），且仅采用线性状态机扫描或简单非回溯锚定查找（杜绝嵌套量词 ReDoS 风险）：
     - SSR 数据块：`id="__NEXT_DATA__"`、`window.__INITIAL_STATE__`、`window.__NUXT__` 中使用受限深度 JSON/字段提取 `contentUrl` / `videoUrl` / `hlsUrl` / `mp4Url` / `m3u8` / `mp4`；
     - 通用前端播放器配置关键字（JWPlayer `file:`/`sources:`、Video.js `sources:`、DPlayer `video:{url:...}`、Plyr / Artplayer `url:`）：仅采纳通过 `resolveSafeUri` + 公开 HTTPS 校验 + 明确 `.m3u8`/`.mp4` 路径或 `type: application/x-mpegURL|video/mp4` 配对且排除广告黑名单域的 URL。
   - **置信度分级不越权**：所有新提取器的 `validationConfidence` 严格低于 `CONFIDENCE_JSON_LD (90)`，在 `ResultPool` 排序及前端展示上保持真实证据等级透明度。

### 4.5 `P2-TR-08`：GeckoView 离线沙箱容量校准与隔离重构

- 将 [AndroidLocalVerificationRenderer.kt](../../../app/src/main/kotlin/com/easysavevideo/app/discovery/AndroidLocalVerificationRenderer.kt) 的单页离线 HTML 输入/输出上限由 `65_536`（64 KiB）提升至 `262_144`（256 KiB），匹配调整 `encoded.length` 防护阈值（`1_200_000` 字符），并保持 `SYNTHETIC_ORIGIN = "https://esv-verification.invalid/"` 等不变契约。
- **GeckoView 零外联与隔离设计**：由于内置 WebExtension 仅向 `http://`/`https://` 注入且 `GeckoSession` 不使用 `android.webkit.WebView.loadDataWithBaseURL`，渲染器在本地绑定临时 `127.0.0.1` 一次性 `ServerSocket`（仅响应一次 `GET /esv_verify_<token>` 且强制附加 `Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'` 与 `Cache-Control: no-store`），并在加载前向 `esv-gecko-bridge` 注册 `registerOfflineUrl` 由 `webRequestBlocking` 阻断该标签全部子资源/外联请求。
- **零安全退让**：使用 `usePrivateMode(true)`、`contextId(contextId)`、`useTrackingProtection(true)`、`suspendMediaWhenInactive(true)` 隔离无头 `GeckoSession`；`NavigationDelegate` 仅允许一次性本地目标且 `onSubframeLoadRequest` 恒返回 `AllowOrDeny.DENY`、`onNewSession` 返回 `null`；`PermissionDelegate` 恒返回 `VALUE_DENY`/`reject()`；`PromptDelegate` 全部 `dismiss()`；结束时调用 `unregisterOfflineUrl`、`session.stop()/close()` 与 `clearPrivateContextData(contextId)`，并在未决 IPC 未完成时保持 `isPhysicallyIdle() == false` 物理槽隔离。

---

## 第 5 章 模块三：浏览器内嵌网页视频嗅探增强（`P2-TR-09` ～ `P2-TR-13`）

### 5.1 浏览器嗅探与防盗链透传总览图

```text
GeckoView (GeckoSession + BACKEND_TEXTURE_VIEW) 页面加载与播放
  │
  ├─► esv-gecko-bridge [background.js / esvNetBridge] 被动 webRequest (onBeforeSendHeaders + onHeadersReceived)
  │     └──► [DocumentMediaCueStore] (按 tabId + epoch + documentRevision 隔离)
  │           ├─ Tier A (CONFIRMED_EXT): .m3u8 / .mp4 / .mov / .webm 精确扩展名或明确响应 Content-Type（排除非媒体与 .ts/.m4s 分片）
  │           ├─ Tier B (SEMANTIC_HINT): 查询/路径参数 (?format=hls, mime=video/mp4, /hls/, videoplayback 等)
  │           └─ Tier C (HEADER_HINT)  : 通用 video/* 响应头，或 Range: bytes= + Accept: video/* / mpegurl
  │                 └── 同时采集并清洗请求头公开 HTTPS Referer / Origin（仅存内存，脱敏 toString）及挑战页指示线索
  │
  ├─► [BrowserVideoPresenceController] (P2-TR-13)
  │     └── 综合 esvPageBridge 按需同源浅层 DOM 检查 与 DocumentMediaCueStore 当前文档已确认线索 -> 亮起保存/录制提示
  │
  └─► 用户显式点击保存 [PageSaveDetector.inspectFromUserClick(source: PageSaveInspectionSource, ...)]
        ├─ 1. esvPageBridge [content.js / inspectPageSave]: 同源 DOM <video> / <source> / JSON-LD 扫描
        ├─ 2. P2-TR-11: 读取 performance.getEntriesByType('resource') 补抓漏掉的 fetch/xhr/video 资源
        ├─ 3. 分仓 Cookie 获取: esvNetBridge.getCookies 按 firefox-default / firefox-private 隔离读取并清洗控制字符
        ├─ 4. P2-TR-11: 对无后缀线索执行有界确认（最多 3 条、2s 超时、HEAD 或前 4 KiB 魔数 #EXTM3U / ftyp）
        ├─ 5. P2-TR-12: HLS Master/Variant 聚重排序与清晰度标注
        └─ 6. P2-TR-10: 通过 BrowserSaveRequestContext 绑定精确 Referer/Origin 与分仓凭证交由 Direct/Stream 保存
```

### 5.2 `P2-TR-09`：`DocumentMediaCueStore` 多维被动嗅探分级与碎片降噪

改造 [DocumentMediaCueStore.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/DocumentMediaCueStore.kt)：

1. **分级数据结构**：扩展 `ObservedMediaCue`，新增：
   - `confidence: CueConfidence`（`CONFIRMED_EXT` / `SEMANTIC_HINT` / `HEADER_HINT`）
   - `referer: String? = null`
   - `origin: String? = null`
   - `isMainFrame: Boolean = true`
   - `masterHint: Boolean = false`
   - 继续保持 `override fun toString() = "ObservedMediaCue([redacted])"`，严禁落盘、导出或记入业务日志。
2. **多维识别规则（含响应 `Content-Type` 协同）**：
   - **响应头过滤与晋升（`esvNetBridge` `onHeadersReceived` 协同）**：若响应 `Content-Type` 为明确非媒体类型（`text/*`、`image/*`、`font/*`、`audio/*`、`video/mp2t`、`application/javascript`、`application/json`、`application/xml`、`application/pdf`、`application/dash+xml`），直接拒绝，防止伪装 URL 入池；当子资源返回 `application/vnd.apple.mpegurl` / `application/x-mpegurl` 或 `video/mp4` / `video/quicktime` / `video/webm` 时直接晋升为 `CONFIRMED_EXT`，返回其他 `video/*` 时记为 `HEADER_HINT`。
   - **扩展名直认（`CONFIRMED_EXT`）**：保留 `.m3u8` / `.mp4` / `.mov` / `.webm` 匹配；兼容常见后缀后接参数段且路径分段含完整扩展名（非 `.ts`/`.m4s`/`.html`/`.js`）的场景。
   - **语义提示（`SEMANTIC_HINT`）**：识别典型动态流端点特征（路径分段包含 `hls`、`dash`、`manifest`、`playlist`、`videoplayback`；或查询参数键/值包含 `format=hls|mp4|m3u8`、`mime=video/mp4`、`mime=application/vnd.apple.mpegurl`、`type=hls|m3u8|mp4`、`ext=mp4|m3u8`）。
   - **请求头提示（`HEADER_HINT`）**：检查 `webRequest` 请求头——若同时满足：(a) 非广告/埋点/静态资源路径（排除 `.js`/`.css`/`.png`/`.jpg`/`.webp`/`.woff2`/`.svg`/`.html`）；(b) `Accept` 头含 `video/`、`application/vnd.apple.mpegurl`、`application/x-mpegurl`，或存在 `Range: bytes=...` 头且非图片/字体类型 —— 记为 `HEADER_HINT` 待点击保存时核实。
3. **分片抑制与高价值容量淘汰**：
   - `classifyCue` 明确拒绝媒体分片噪音（`.ts`、`.m4s`、`.m4f`、`.aac`、`.vtt`、`.srt`、`.key`）及已知广告域名，避免 HLS 起播几秒就将 `MAX_CUES_PER_DOCUMENT = 32` 塞满。
   - 若同文档条数将达上限且新入队列属于高价值线索（`CONFIRMED_EXT` 或含 `master` 特征），允许淘汰最早的低置信 `HEADER_HINT` 线索。

### 5.3 `P2-TR-10`：防盗链 `Referer`/`Origin` 上下文捕获与安全隔离透传

借鉴 `The Stream Detector` 对跨站播放器 403 的解法，同时严守 `PrivateBrowsingPolicy` 与防跨站凭证泄露约束：

1. **安全清洗与白名单采集**：
   - 在 [GeckoPageBridge.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt) 与 [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt) 经 `esvNetBridge`（`webRequest.onBeforeSendHeaders` / `onHeadersReceived`）接收的事件中，读取请求 `Referer` 与 `Origin`。
   - 仅保留通过严格校验（公开 HTTPS、不含控制字符/换行/内网地址）的 `referer` 与 `origin`（尤其当 `isMainFrame == false` 来自跨域 `<iframe>` 时，播放器发起请求携带的 `Referer` 即是该 iframe 源 URL，而非顶层地址栏 URL）。
   - **绝对不通过 `netCue` 消息读取或复制 `Cookie` 或 `Authorization` 头进入 `ObservedMediaCue`**；普通/无痕 Cookie 仅在页面提交与保存触发阶段经 `esvNetBridge.getCookies` 按 `firefox-default` / `firefox-private` 分仓读取并做 CRLF/长度清洗。
2. **瞬态透传与无痕边界**：
   - 扩展瞬态内存对象 [BrowserSaveRequestContext.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/privacy/BrowserSaveRequestContext.kt)，新增只读/瞬态字段 `referer: String? = null`、`origin: String? = null`（或在按候选项构建任务请求头时附加已校验的同源/资源匹配 `Referer`/`Origin`）。
   - 复用既有 `PrivateSessionLease` 与 `DocumentMediaCueStore.clearPrivate()` 门禁：一旦用户退出无痕标签或撤销租赁，内存上下文与所有线索同步清空；且下载环节重放跳转（HTTP 30x）跨越不同站域时，遵循原有凭证隔离策略（不得把站点 A 的 Cookie 发给站点 B，亦对敏感头做跨站校验）。

### 5.4 `P2-TR-11`：点击保存期零侵入资源补抓与有界魔数确认

在完全不破坏 [PageSaveDetector.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSaveDetector.kt) 与 [content.js](../../../app/src/main/assets/esv-gecko-bridge/content.js) “不向网页注入常驻 JS 钩子与页面计时器”契约的前提下：

1. **零侵入 `PerformanceResourceTiming` 补充快照**：
   - 仅在用户主动点击“保存”通过 `PageSaveInspectionSource` 向 `esvPageBridge` 发送按需 `inspectPageSave` 指令时，补充检查 `performance.getEntriesByType('resource')`（只读遍历末尾最新最多 `64` 条记录，筛选 `initiatorType` 属于 `video`/`audio`/`media`/`fetch`/`xmlhttprequest`/`other` 的公开 HTTPS URL，过滤已知广告/分片后缀）。
   - 这能补齐页面初始阶段发起的请求，以及 MSE 播放器通过 `fetch`/`XHR` 拉取的真实清单 URL（即使 `<video>` DOM 属性只显示 `blob:`）。
   - **协议双兼容解析**：`PageSaveDetector` 通过 `parseRawOrEncodedResponse` 同时兼容 WebExtension 端口返回的原始 JSON 字符串与既有引号包裹编码响应，保持主文档 `page` 与代际 token 校验不变。
2. **有界 `HEAD`/首包魔数确认（专治无后缀流）**：
   - 面对仅命中 `SEMANTIC_HINT` / `HEADER_HINT`、或通过 `PerformanceResourceTiming` 找回但缺少后缀与 MIME 的可疑 URL，在保存准备流程触发时执行严格有界探测：
     - 最多探测 `3` 条去重候选，单条总超时 $\le 2000\text{ ms}$，受当前页面身份校验与 `PrivateSessionLease` 取消门控制；
     - 优先使用目标线索自带的 `Referer`/`Origin` 发起 `HEAD`（若 `405 Method Not Allowed` 则发起带 `Range: bytes=0-4095` 的有限 `GET`，只读取最多 `4096` 字节即关闭流）；
     - 依据响应 `Content-Type`（`application/vnd.apple.mpegurl`、`application/x-mpegurl`、`video/mp4` 等）或首包魔数（`#EXTM3U` 判定为 `HLS_STREAM`；第 4–7 字节为 `ftyp` 判定为 `DIRECT_MP4`；`Content-Length` 顺带用于预估体积显示）将候选正式确认并进入可选保存列表，未能确认的则不伪造可保存状态。

### 5.5 `P2-TR-12`：HLS 主/子清单智能聚重与清晰度标注

- 当同一文档捕获到多条 `.m3u8` 时，在候选合并与排序阶段应用以下启发式规则（不改动闭源或受限解析路径，保持纯内存匹配与已知 MIME 判断）：
  - 若 URL 路径明确包含 `master`、`playlist`、`index` 等主清单语义，或关联自 `JSON-LD` / 主 `<video>`，给予主清单置顶加权；
  - 若路径含明确清晰度线索（如 `1080p`、`720p`、`480p`、`1920x1080`）或码率提示，在候选显示元数据中提取并规范标注，帮助用户在弹出的保存面板中一眼辨别主清单与独立码率子流，避免出现多条无差别的“HLS 流媒体”。

### 5.6 `P2-TR-13`：顶栏视频存在指示器与被动嗅探联动

- 在 [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt) 与 [BrowserVideoPresenceController.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/BrowserVideoPresenceController.kt) 中，保留同源浅层 DOM 检测路径（由 `esvPageBridge.checkVideoPresence` 最多扫描 64 节点浅层 DOM + `<video>` / 同源 `<iframe>` / `shadowRoot`）用于同源页快速判断，同时新增一条纯原生被动输入路径：
  - 当 `mediaCueStore.record(...)` 在**当前活跃且已提交的 `(tabId, epoch, documentRevision)`** 上首次收录到至少 1 条高置信媒体线索（`CONFIRMED_EXT` 或经确认的流线索），触发与现行 `BrowserVideoPresenceTarget` 严格对账（校验 `owner`、`epoch`、`navigation` 完全一致后）将指示状态更新为 `BrowserVideoPresence.PRESENT`。
  - 彻底解决“第三方跨域 `<iframe>` 内已经正常播放高清视频，但因同源隔离导致顶栏保存提示一直显示未检测到视频”的体验断层；同时杜绝后台标签页或上一个已导航页面的线索串扰当前文档。

### 5.7 `P2-TR-17`：浏览器引擎全面迁移至 Mozilla GeckoView 153

- **彻底移除系统 `WebView`**：由于低版本机型（如 OPPO A72 5G Android 12 内置冻结 `System WebView 97.0.4692.98`）导致现代人机验证循环失效，Android 端浏览器内核全面替换为应用内置的 **Mozilla GeckoView 153（`org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159`，MPL-2.0，仅打包 `arm64-v8a`）**，全仓生产源码、构建脚本与依赖清单彻底移除 `android.webkit.*`、`androidx.webkit.*`、`CookieManager.getInstance()` 及过时系统 WebView 降级提示横幅。
- **生命周期与隔离映射**：
  - [GeckoRuntimeOwner.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoRuntimeOwner.kt) 持有进程唯一 `GeckoRuntime`，统一配置安全浏览（SafeBrowsing DEFAULT）、Tracking Protection、Cookie 策略（默认禁止第三方 Cookie `ACCEPT_FIRST_PARTY`，普通与私有模式分别管控）、禁用登录自动填充与外部扩展 WebAPI，并在冷启即注册内置扩展 `esv-gecko-bridge`（启用 `incognito: "spanning"` 隐私上下文权限）。
  - [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt) 为每个活动标签创建 `GeckoView`（`BACKEND_TEXTURE_VIEW`）+ `GeckoSession`，主框架导航通过 `NavigationDelegate.onLoadRequest` 在同一会话内就地更新状态与 epoch，子帧受 `isAllowedSubframeUrl` 严格白名单限制（`onSubframeLoadRequest`），全屏通过 `ContentDelegate.onFullScreen` 与内联视图互斥挂载（避免并发双挂载），内容进程异常通过 `onCrash`/`onKill` 隔离并触发标签重置/私有会话退出。
  - 无痕隔离通过 `GeckoSessionSettings.Builder().usePrivateMode(true).contextId(session.name.value)` 配合 `StorageController.clearDataForSessionContext` 与 `MediaSession` 静音门控及 `PrivateProfileGeckoView` 输入连接撤销共同保障。

---

## 第 6 章 模块四：去平台化收敛、非目标与安全合规红线（`P2-TR-14` ～ `P2-TR-15`）

### 6.1 `P2-TR-14`：去平台化收敛边界

- **冻结新增私有平台解析器**：Phase 2 起，不在 `PageSiteAdapters.kt`、`ResultNormalizer.kt` 或 Discovery 模块中新增任何商业视频网站的私有 URL ID 解析器、专属 API 请求或反爬参数拼装。
- **保留现有公共兼容**：[PageSiteAdapterRegistry.defaults](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSiteAdapters.kt#L318-L324) 中的通用 `JsonLdVideoSiteAdapter` 为演进主线；既有已审计的 `PeerTubeSiteAdapter`、`ArchiveOrgSiteAdapter` 及相关开源源维持兼容，仅保留静态无网络增强不扩张权限边界。
- **通用优先文案**：梳理发现页与浏览器提示文案，避免暗示针对特定商业站点的抓取保证，统一表述为“通用视频网页检索、端侧安全验核与内置浏览器媒体保存”。

### 6.2 `P2-TR-15`：显式非目标（Non-Goals）与不可越红线

以下能力**明确不属于** Phase 2，开发与评审过程若触及须直接拒绝：

| 红线类别 | 明确禁止事项 | 既有保持不变的技术门禁 |
| :--- | :--- | :--- |
| 版权与访问控制 | 禁止绕过 Widevine/EME/ClearKey 等 DRM；禁止自动破解或跳过 Cloudflare/Turnstile/hCaptcha/reCAPTCHA；禁止伪造认证凭证或跨站点发送 Cookie | `LocalHtmlEvidenceParser.isStandaloneChallenge` 遇挑战页仍直接触发 `refuseOrigin` 与 `DENIED` |
| 爬取范围与服务端 | 禁止实现无深度上限的递归全站爬虫；禁止依赖自有远程视频验核服务器；本地验证严格遵守 `robots.txt` 与前后台调度门 | `LocalVerificationEngine`、`ValidationPipeline` 与后台 2 秒撤回门 |
| 开源许可证与依赖 | 禁止复制粘贴 `cat-catch` (GPL-3.0) 或任何 GPL/AGPL 代码；禁止擅自引入未经审核的第三方运行时依赖；GeckoView 153 仅按官方 MPL-2.0（`third_party/geckoview-153/LICENSE_REVIEW.md`）独立二进制方式接入且严控传递依赖 | `:app:verifyRuntimeAdmission` 精确维持 **96** 个已审查 runtime artifacts |
| 既有关闭门禁 | 禁止在未经单独需求批准前打开已明确关闭的功能闸门 | `movAdmissionEnabled = false`、`conversionExecutionEnabled = false`、`INTERPRETER_ENABLED = false`（[AndroidSaveRuntime.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/AndroidSaveRuntime.kt#L261-L394)、[DeclarativeProviderRegistration.kt](../../../app/src/main/kotlin/com/easysavevideo/app/discovery/DeclarativeProviderRegistration.kt#L360)） |

### 6.3 关于“深度 `fetch`/`XHR` 响应头运行时钩子”的隔离评审条件（Annex）

借鉴 `cat-catch` 对极端混淆参数流（连 URL 与 `PerformanceResourceTiming` 都不含格式线索、仅响应头携带 `Content-Type: application/vnd.apple.mpegurl`）的处理思路：
- **Phase 2 默认路径不引入网页运行期 JS Hook**，保持“仅被动网络观察 + 点击时 `PerformanceResourceTiming` + 有界首包验证”的零侵入模型；
- 若需作为可选高级能力引入（设置页“深度流媒体嗅探（实验性）”开关）：必须**默认关闭**、关闭时零注入字节、注入后严禁读取 `document.cookie` 或持久化日志，且须在 `P2-M5` 通过独立隐私/契约评审与用户确认（决策项 `P2-DEC-01`）方可合入。

---

## 第 7 章 测试样本矩阵与可量化验收指标体系（`P2-TR-16`）

### 7.1 本地可复现通用网页样本测试矩阵（16 类基准场景）

所有自动化基准测试基于本地 `MockWebServer` / 离线 HTML 固件构造，确保可离线 100% 稳定复现，严禁将联网真实商业站点用作 CI 硬断言：

| 样本编号 | 样本类型与构造特征 | 预期所属层级 | 目标覆盖需求 |
| :--- | :--- | :--- | :--- |
| `S01` | 搜索混杂池：20 条候选中前 8 条为低相关百科/标签聚合页，后 6 条为高匹配视频页 | 发现预排 | `P2-TR-01` |
| `S02` | 网页已确认 `<video>` 但缺时长/封面，`sourceReported` 带有合法 HTTPS 封面与时长 | 元数据融合 | `P2-TR-02` |
| `S03` | 页面主正文被跳转回站点首页 `/`，或仅有侧边栏无关推广短片 | 关键词复核 | `P2-TR-03` |
| `S04` | 未获验证配额与静默降级留入“待验证网页”的多来源高/低相关混合条目 | 待验证排序 | `P2-TR-04` |
| `S05` | 1.2 MiB 大体积 SSR HTML 页面，在前 60 KiB `<head>` 含完整 `JSON-LD VideoObject`（含 gzip） | 本地验证 | `P2-TR-05` |
| `S06` | `GB18030`/`GBK` 中文编码视频页 + `application/xhtml+xml` 页面 + 含个别非法 UTF-8 字节 HTML | 本地验证 | `P2-TR-06` |
| `S07` | `<article>` 文章正文中包含合法主 `<video src="...">` + 无广告标记 | 本地验证 | `P2-TR-07` |
| `S08` | 包含 `itemscope itemtype="https://schema.org/VideoObject"` 的 Microdata 视频页 | 本地验证 | `P2-TR-07` |
| `S09` | 内联 `<script>` 含 `__NEXT_DATA__` 或 JWPlayer/DPlayer `sources` 公开 `.m3u8` 配置的页面 | 本地验证 | `P2-TR-07` |
| `S10` | `<video data-hls="https://.../playlist.m3u8">` 延迟加载 + `<link type="application/json+oembed">` 页面 | 本地验证 | `P2-TR-07` |
| `S11` | 120 KiB 静态脚本在断网沙箱 `AndroidLocalVerificationRenderer` 动态生成 `<video>` | 本地沙箱 | `P2-TR-08` |
| `S12` | 无后缀签名流请求：`.../manifest?format=hls` 与 `.../videoplayback?mime=video/mp4`，伴随大量 `.ts` 分片 | 浏览器嗅探 | `P2-TR-09`, `P2-TR-11` |
| `S13` | 跨域 `<iframe>` 内嵌播放器触发 HLS 流，CDN 对非 iframe `Referer` 返回 403 | 浏览器嗅探 | `P2-TR-10`, `P2-TR-13` |
| `S14` | MSE `blob:` `<video>` + 页面早期已加载完成的 `fetch` 拉取 `.m3u8`（由 `PerformanceResourceTiming` 补回） | 浏览器嗅探 | `P2-TR-11` |
| `S15` | 同一页面出现 `master.m3u8` + `720p.m3u8` + `480p.m3u8` + 50 个 `.ts` 碎片请求 | 浏览器嗅探 | `P2-TR-09`, `P2-TR-12` |
| `S16` | 对照负样本集：Cloudflare 挑战页、`robots.txt` 禁止路径、含 `DRM/protected` `<video>`、无痕模式关闭清零 | 合规与负样本 | `P2-TR-15` |

### 7.2 可量化验收指标（须在 `P2-M0` 先测基线、后定阈值）

遵循项目“不在实验前伪造百分比目标”原则，`P2-M0` 必须先行运行 `S01`～`S16` 记录 `main @ fe9e417` 实测基线，随后以“相对基线绝对改善 + 零回退”作为各阶段退出门禁：

| 指标名称 | 定义 | 预期改善方向 | 门禁性质 |
| :--- | :--- | :--- | :--- |
| 配额内高相关视频页命中数 | 在 `maxValidationsPerPage = 10` 下，`S01` 样本进入“已核验来源”的目标关键词视频数 | 较 `P2-M0` 基线显著提升 | 硬门禁 |
| 无关推广视频误入率 | `S03` 漂移/无关短片直接排在“已核验来源”高位的数量 | 降为 0（降权或退回待验证） | 硬门禁 |
| 通用静态网页本地验证覆盖率 | `S05`～`S10` 样本经 `LocalVerificationEngine` 静态层一次验核成功数量 | 从基线低命中提升至 6/6 全覆盖 | 硬门禁 |
| 浏览器无后缀/跨域流发现成功率 | `S12`～`S15` 样本被捕获、点亮顶栏且保留有效 `Referer` 的数量 | 从基线近零提升至全场景可发现 | 硬门禁 |
| 负样本零误判与合规泄露数 | `S16` 挑战页拒绝、`robots.txt` 遵守、无痕退出残余条数、`verifyRuntimeAdmission` 授权数 | 误放行 = 0；残余 = 0；artifacts = 96 | 否决门禁 |
| 全量现有单测与契约回归通过率 | `:modules:discovery:test`、`:modules:verification-local:test`、`:app:testDebugUnitTest` | 100% 通过（0 失败/0 错误/0 跳过） | 否决门禁 |
