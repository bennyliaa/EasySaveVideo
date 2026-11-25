# EasySaveVideo Phase 2 开发里程碑与阶段门禁计划

| 属性 | 内容 |
|---|---|
| 基线 | `EasySaveVideo main @ fe9e417` / `Specification v0.3_CN` / `2026-11-24` |
| 范围 | 模块一（通用搜索解读与关键词预排）、模块二（端侧本地验证深度增强）、模块三（浏览器网页视频嗅探升级）、模块四（去平台化收敛与门禁护栏） |
| 强制门禁 | 任一里程碑必须通过其 Exit Criteria 及全量相关单元测试、契约测试与 runtime admission 校验后，方可进入下一阶段 |
| 工具链与依赖基线 | `Gradle` + `Android Studio JBR 21`（`/Applications/Android Studio.app/Contents/jbr/Contents/Home`）；禁止擅自新增未经审查的三方依赖，精确维持 **96** 个 runtime artifacts（GeckoView 153 `arm64-v8a` + SnakeYAML 2.2 替换 `androidx.webkit:webkit:1.17.1`） |
| 关联文档 | [01 Phase 2 技术需求文档](01_Phase2_Technical_Requirements.md)、[v0.3 开发里程碑](../EasySaveVideo_Spec_v0.3_CN/03_Development_Milestones.md)、[v0.3 开发里程碑 Update 1](../EasySaveVideo_Spec_v0.3_CN/03_Development_Milestones_update1.md) |

---

## 第 1 章 Phase 2 总体路线图与 Gate 原则

### 1.1 实施路线全图

```text
基线：main @ fe9e417（Discover Options UI 完成 / 95 runtime artifacts / 5,185 单元测试全绿）
                  │
                  ▼
     P2-M0：16 类通用网页样本基准构建、基线实测与共享契约冻结
                  │
             [Gate 0] ── 契约冻结 & 基线数据留档（无阻塞变更）
          ┌───────┴──────────────────────────────────┐
          ▼ (主线A: 发现与本地验证侧)                   ▼ (主线B: 浏览器嗅探侧，M0后可适度并行)
     P2-M1：模块一（通用搜索解读与关键词-视频智能匹配）     P2-M3：模块三前半（多维被动嗅探、Referer透传与顶栏联动）
          │                                          │
      [Gate 1]                                   [Gate 3]
          ▼                                          │
     P2-M2：模块二（端侧本地验证引擎深度增强）           │
          │                                          │
      [Gate 2]                                       │
          └──────────────────┬───────────────────────┘
                             ▼
     P2-M4：模块三后半 + 模块四（点击补抓与魔数确认、HLS主/子清单聚重、去平台化收敛）
                             │
                        [Gate 4]
                             ▼
     P2-M5：可选深度嗅探独立评审、全量回归对比与真机 E2E 验收
                             │
                   [Phase 2 Release Gate]
```

### 1.2 并行调度与治理原则

1. **并行分工规则**：在 `P2-M0` 完成共享契约冻结后，**主线 A**（`P2-M1` / `P2-M2`，集中在 `modules/discovery` 与 `modules/verification-local`）与 **主线 B**（`P2-M3`，集中在 `app/.../browser` 与 `app/.../save`）的模块边界清晰、文件基本正交，可在各自独立分支/工作树中适度并行推进，但合并入 `main` 时须依次通过对应 Gate 校验。
2. **工作量与工期原则**：严格遵循项目既有工程治理规范——**不在缺乏实测前承诺未经验证的日历工期**，统一使用相对工程量级（`S` 小型 / `M` 中型 / `L` 大型）标记，并以 Gate 准出项作为唯一完成凭据。
3. **测试优先与边界不退让**：涉及既有契约测试（包括 `DeclarativeProviderWiringContractTest`、`DirectConcurrencyRuntimeContractTest`、`AndroidSaveRuntimeCueWiringContractTest` 等）及 `verifyRuntimeAdmission` 的门禁，任何阶段不得通过放宽或跳过测试来“凑绿”。

---

## 第 2 章 Phase 2 里程碑总览表

| 里程碑 | 核心目标 | 覆盖技术需求 | 前置依赖 | 相对工作量 | 必交付物 | 关键 Gate 退出标准 |
| :--- | :--- | :--- | :--- | :---: | :--- | :--- |
| **`P2-M0`** | 样本基线构建、共享契约冻结与基线实测 | `P2-TR-16` | `main @ fe9e417` | `S` | 16 类本地样本固件、基准测试套件、`main` 基线数据报告、冻结接口清单 | 样本测试离线全可执行；基线指标留档；零新增依赖 |
| **`P2-M1`** | 模块一：通用搜索结果解读与关键词-视频智能匹配 | `P2-TR-01` ～ `P2-TR-04` | `P2-M0 PASS` | `M` | `QueryRelevanceMatcher`、`CandidateRelevanceScorer`、`ValidationPipeline` 预排、验证后融合与漂移复核、`Pending` 排序 | `:modules:discovery:test` 全绿；`S01`～`S04` 达标；既有排序契约无回退 |
| **`P2-M2`** | 模块二：端侧本地验证引擎深度增强 | `P2-TR-05` ～ `P2-TR-08` | `P2-M0 PASS`（推荐 `P2-M1` 后合入） | `L` | 512 KiB 前缀流式读取、GB18030/xhtml 支持、`<article>` 修复、4 类零流量通用提取器、256 KiB 离线沙箱校准 | `:modules:verification-local:test` 全绿；`S05`～`S11` 及负样本 `S16` 达标；无 OOM/ReDoS |
| **`P2-M3`** | 模块三前半：多维被动嗅探、防盗链上下文与顶栏联动 | `P2-TR-09`、`P2-TR-10`、`P2-TR-13` | `P2-M0 PASS` | `L` | 扩展 `ObservedMediaCue`、`DocumentMediaCueStore` 分级/降噪、`SystemBrowserHost` 头捕获、`BrowserSaveRequestContext` 透传、顶栏被动联动 | 嗅探与隐私单元测试全绿；跨域 iframe 亮灯与 Referer 传递验证通过；无痕/Cookie 隔离全过 |
| **`P2-M4`** | 模块三后半 + 模块四：保存期补抓确认、HLS 聚合与去平台化收敛 | `P2-TR-11`、`P2-TR-12`、`P2-TR-14` | `P2-M2 PASS` + `P2-M3 PASS` | `M` | 点击期 `PerformanceResourceTiming` 扫描、有界 `HEAD`/4 KiB 魔数确认、HLS 主/子清单聚重、通用化文案与适配器冻结确认 | `S12`～`S15` 全通过；保存列表主清单置顶准确；平台代码冻结核查通过 |
| **`P2-M5`** | 可选深度嗅探决策门、全量故障回归与真机 E2E 验收 | `P2-TR-15`、`P2-TR-16` | `P2-M4 PASS` | `M` | 深度嗅探开关裁决记录（合入或正式延期）、前后基准对比报告、全量单测报告、真机（API 30+/OPPO）验收截图与日志 | 全部单元测试 0 失败；95（GeckoView 迁移后更新为 96）artifacts 精确通过；Debug/Release 构建与真机 7 项 E2E 全过 |

---

## 第 3 章 `P2-M0`：样本基线构建、契约冻结与基准实测

### 3.1 目标与范围边界
- **做**：搭建对应需求第 7 章 `S01`～`S16` 的全离线 `MockWebServer` + HTML 测试样本集与指标采集测试桩；跑出当前 `main @ fe9e417` 在各个维度上的真实基线数据；冻结跨模块需要调整或新增的类型契约；确认零新增三方库即可覆盖全部方案。
- **不做**：不提前改动线上业务评分、解析器阈值、GeckoView/桥接扩展注入策略或界面表现。

### 3.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标文件 / 模块 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M0-T1` | 冻结模块一～三共享数据结构变更草案（`QueryRelevanceMatcher` 边界、`ValidationLevel` 置信档位、`CueConfidence`、`ObservedMediaCue` 扩展字段、`BrowserSaveRequestContext` 新增 `referer`/`origin`） | 契约设计定稿 & 接口占位评估 | `P2-TR-01` ～ `P2-TR-13` |
| `P2-M0-T2` | 在各模块 `test` 目录构建 `S01`～`S16` 离线可复现测试固件与指标统计基准套件 | `modules/discovery/src/test/...`、`modules/verification-local/src/test/...`、`app/src/test/...` | `P2-TR-16` |
| `P2-M0-T3` | 运行并记录 `main @ fe9e417` 基准指标报告（配额命中率、静态验证成功率、无后缀嗅探命中数、当前全量测试基线） | 输出至 Phase 2 基准记录 | `P2-TR-16` |
| `P2-M0-T4` | 依赖与门禁盘点：确认全部方案仅使用 Android SDK / JDK / OkHttp / Jsoup / org.json / 已有 Media3，运行 `:app:verifyRuntimeAdmission` 基线核对 | Gradle & runtime admission | `P2-TR-15` |

### 3.3 自动化验证与准出检查单（Gate 0）
- **验证命令**：
  - `./gradlew :app:verifyRuntimeAdmission`
  - `./gradlew :modules:discovery:test :modules:verification-local:test :app:testDebugUnitTest`
- **准出标准**：
  - [ ] `S01`～`S16` 样本固件无需外网即可稳定重复执行；
  - [ ] 基准测试报告记录完整且无捏造数值；
  - [ ] 共享接口变更已定稿，确认不触碰 `movAdmissionEnabled`、`conversionExecutionEnabled`、`INTERPRETER_ENABLED`。
- **风险与降级**：若个别真机测试样本无法完全通过纯 JVM 单元测试模拟（如 GeckoView 真实渲染 `performance.getEntriesByType('resource')`），在 `P2-M0` 中拆分为“JVM payload 解析契约 + 节点/沙箱/真机 E2E 专项用例”。

---

## 第 4 章 `P2-M1`：模块一 —— 通用搜索结果解读与关键词-视频智能匹配

### 4.1 目标与范围边界
- **做**：实现搜索候选入验前重排、验证后与 `sourceReported` 的安全融合、验证后“关键词-内容”防漂移复核，以及“待验证网页”池的相关性排序与线索标签。
- **不做**：不改动网络搜索源协议本身（SearXNG 请求格式），不引入离线词向量大模型或外部 NLP 库。

### 4.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标文件 / 类 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M1-T1` | 从 `ResultPool.kt` 无损抽离中英文分词与打分器为 `QueryRelevanceMatcher`，保持原有 `ResultPool` 排序结果一比特不变 | [ResultPool.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ResultPool.kt)、新建 `QueryRelevanceMatcher.kt` | `P2-TR-01` |
| `P2-M1-T2` | 实现 `CandidateRelevanceScorer`，计算“关键词覆盖 + 通用视频页概率信号 + 聚合页负向降权”；改造 `CandidateUrlPool` / `ValidationPipeline.validatePage()` 在弹出验证前执行确定性预排 | [ValidationPipeline.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ValidationPipeline.kt)、新建 `CandidateRelevanceScorer.kt` | `P2-TR-01` |
| `P2-M1-T3` | 实现验证后 `RawVideoResult` 与 `CandidateUrl.sourceReported` 字段安全融合（仅补全空缺的合法时长/封面/日期/兜底标题，不升级 `ValidationLevel`） | [ValidationPipeline.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ValidationPipeline.kt) / `VideoVerificationCoordinator` | `P2-TR-02` |
| `P2-M1-T4` | 实现验证后 `KeywordGroundingCheck`：检测重定向站点根路径坍缩与关键词零命中弱证据推广短片，落实降权或退回待验证（按 `P2-DEC-03` 决议） | `modules/discovery`、校验协调层 | `P2-TR-03` |
| `P2-M1-T5` | 更新 `PendingCandidatePool` / 发现页展示投射，按关键词相关性 + 视频页概率排列“待验证网页”并展示轻量线索标签 | [PendingCandidates.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/PendingCandidates.kt)、`app/.../discovery/` | `P2-TR-04` |

### 4.3 自动化验证与准出检查单（Gate 1）
- **验证命令**：`./gradlew :modules:discovery:test :app:testDebugUnitTest`
- **准出标准**：
  - [ ] `S01`（高相关视频页优先耗用验证配额）、`S02`（元数据安全补全）、`S03`（首页跳转/侧边栏无关小视频不再占领顶部）、`S04`（待验证队列排序）全部通过；
  - [ ] 现有 `ResultPoolTest`、`ValidationPipelineTest`、`SessionCandidateAdmissionTest`、`PendingCandidatesTest` 100% 通过无退化；
  - [ ] 配额上限（4/10/20）、`poolCapacity = 500`、并发取消与 `Seen` 独立性无任何破坏。
- **风险与降级**：若通用 URL 特征降权误伤某类合法视频短链接（如 `/s/abc123`），确保逻辑上只使用“温和降权”而非一刀切过滤（仍留在候选尾部及待验证页中）。

---

## 第 5 章 `P2-M2`：模块二 —— 手机端本地验证引擎深度增强

### 5.1 目标与范围边界
- **做**：彻底改造大页面丢弃、编码与 `<article>` 误杀；新增 4 类零额外流量通用静态证据提取器；安全扩容离线沙箱 HTML 上限。
- **不做**：不在本地静态解析中追踪页面内的外链作二次/三次递归网络抓取（严格维持预算与防爬虫红线）；不修改 `robots.txt` 与挑战页拒绝逻辑。

### 5.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标文件 / 类 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M2-T1` | 改造 `LocalVerificationEngine`：移除“超 512 KiB 即返回 `null`”分支，支持 `Content-Length > 512 KiB` 及 `readIdentityBody`/`readGzipBody` 安全截取前 512 KiB 前缀，传入 `truncated` 标记以禁用动态沙箱仅跑静态层 | [LocalVerificationEngine.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalVerificationEngine.kt) | `P2-TR-05` |
| `P2-M2-T2` | 扩展响应头兼容 `application/xhtml+xml`；实现 `<meta charset>` 前缀嗅探与 `UTF-8`/`GB18030`/`ISO-8859-1` + `CodingErrorAction.REPLACE` 容错解码 | [LocalVerificationEngine.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalVerificationEngine.kt)、[LocalHtmlEvidenceParser.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalHtmlEvidenceParser.kt) | `P2-TR-06` |
| `P2-M2-T3` | 修复 `isEligibleVideo` 中对 `<article>` 的一刀切误杀（改由可见性、尺寸、广告容器与源属性联合判断），同时保持对 `<aside>`/`<footer>`/`<nav>`/`<svg>` 等区域的排除 | [LocalHtmlEvidenceParser.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalHtmlEvidenceParser.kt#L226-L245) | `P2-TR-07` |
| `P2-M2-T4` | 新增 4 类零网络静态提取器：① Schema.org Microdata `VideoObject`；② `data-src`/`data-hls`/`data-video-url` 等延迟加载属性；③ oEmbed 声明与视频特征 `<iframe>`；④ 受限扫描预算内的 SSR JSON（`__NEXT_DATA__`/`__INITIAL_STATE__`）与常用开源播放器配置公开流提取（无回溯、ReDoS 安全） | [LocalHtmlEvidenceParser.kt](../../../modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/LocalHtmlEvidenceParser.kt) | `P2-TR-07` |
| `P2-M2-T5` | 将 `AndroidLocalVerificationRenderer` 的静态离线渲染输入/输出 HTML 限制由 64 KiB 安全调整至 256 KiB，同步补充大数据边界与隔离单测 | [AndroidLocalVerificationRenderer.kt](../../../app/src/main/kotlin/com/easysavevideo/app/discovery/AndroidLocalVerificationRenderer.kt) | `P2-TR-08` |

### 5.3 自动化验证与准出检查单（Gate 2）
- **验证命令**：`./gradlew :modules:verification-local:test :app:testDebugUnitTest`
- **准出标准**：
  - [ ] 基准测试 `S05`（>512 KiB 页面）、`S06`（GBK/xhtml/坏字节）、`S07`（`<article><video>`）、`S08`（Microdata）、`S09`（SSR/播放器配置）、`S10`（延迟属性/oEmbed）、`S11`（120 KiB 离线沙箱）全部验证通过；
  - [ ] Gzip 压缩炸弹模拟、超长畸形内联脚本（1 MiB 无匹配噪声）压力单测耗时稳定在毫秒级（无 ReDoS、无 OOM）；
  - [ ] `S16` 挑战页拒绝（Cloudflare 等）与 `robots.txt` 拒绝 0 放行。
- **风险与降级**：若 API 30 低内存设备在 256 KiB 离线沙箱下触发压力，按 `P2-DEC-02` 实测调优至 `192 KiB` 或为截断/超阈值页快速降级为静态解析。

---

## 第 6 章 `P2-M3`：模块三前半 —— 浏览器多维被动嗅探、防盗链上下文与顶栏联动

### 6.1 目标与范围边界
- **做**：扩展 `DocumentMediaCueStore` 支持无后缀语义与请求头线索、压制分片噪音、绑定安全 `Referer`/`Origin` 请求上下文、打通 `BrowserSaveRequestContext` 瞬态透传，以及将已确认被动线索联动至顶栏 `BrowserVideoPresenceController`。
- **不做**：暂不在本里程碑引入任何页面运行期常驻 JS Hook，也不修改文件存储/导出与无痕销毁策略核心框架。

### 6.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标文件 / 类 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M3-T1` | 扩展 `ObservedMediaCue`（新增 `confidence`、`referer`、`origin`、`isMainFrame`、`masterHint` 内存字段，保留脱敏 `toString()`）；改造 `DocumentMediaCueStore.classifyCue` 加入语义查询参数/路径识别、`Range`/`Accept` 请求头线索，以及 `.ts`/`.m4s`/`.aac`/`.vtt` 分片抑制与优先级淘汰 | [DocumentMediaCueStore.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/DocumentMediaCueStore.kt) | `P2-TR-09` |
| `P2-M3-T2` | 经内置 WebExtension `esv-gecko-bridge`（`webRequest`）+ [GeckoPageBridge.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt) 安全提取并清洗请求头公开 HTTPS `Referer`/`Origin` 及响应 `Content-Type`，由 `SystemBrowserHost.handleNetCue` 传入 `mediaCueStore.record(...)`（严格排除敏感认证头） | [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt)、[GeckoPageBridge.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt) | `P2-TR-09`, `P2-TR-10`, `P2-TR-17` |
| `P2-M3-T3` | 扩展 `BrowserSaveRequestContext` 与保存链路传输头组装逻辑（Direct 下载器 / Stream 清单与分片拉取器），在保证跨站 Cookie 不泄露的前提下携带对应候选的精确 `Referer`/`Origin` | [BrowserSaveRequestContext.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/privacy/BrowserSaveRequestContext.kt)、`app/.../save/`、`modules/save/` | `P2-TR-10` |
| `P2-M3-T4` | 将 `DocumentMediaCueStore` 当前活跃文档 `(tabId, epoch, documentRevision)` 的已确认线索联动至 `BrowserVideoPresenceController`，并核对主/副标签页切换与无痕退出的状态对齐 | [SystemBrowserHost.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt)、[BrowserVideoPresenceController.kt](../../../app/src/main/kotlin/com/easysavevideo/app/browser/BrowserVideoPresenceController.kt) | `P2-TR-13` |

### 6.3 自动化验证与准出检查单（Gate 3）
- **验证命令**：`./gradlew :modules:save:test :app:testDebugUnitTest`
- **准出标准**：
  - [ ] `DocumentMediaCueStoreTest` 覆盖无后缀 `?format=hls` / `videoplayback?mime=video/mp4`、`Range`+`Accept` 头分类、`.ts` 洪泛不挤掉 `.m3u8`、优先级替换、广告域拒绝；
  - [ ] `S13` MockWebServer 测试验证：当跨域 `<iframe>` 请求携带 iframe 源 `Referer` 时下载成功、缺 `Referer` 时服务端返回 403；同时验证无痕模式退出或跨站重定向上下文不越界泄露 Cookie；
  - [ ] 现有 `BrowserVideoPresenceControllerTest` 与主文档身份防 ABA 契约全部保持通过，新增被动联动单测通过。
- **风险与降级**：部分第三方 `<iframe>` 或静态资源也会发出 `Range: bytes=0-`（例如超大 PDF 或分片音频），必须在请求路径/MIME 中严格过滤非媒体后缀（如 `.pdf`、`.mp3`、`.m4a`、`.zip`、字体与图像）并在 `P2-M4` 通过点击期有界魔数探测最终确认，绝不盲目显示为可保存视频。

---

## 第 7 章 `P2-M4`：模块三后半 + 模块四 —— 保存期补抓确认、HLS 聚合与去平台化收敛

### 7.1 目标与范围边界
- **做**：补全点击保存时的 `PerformanceResourceTiming` 零侵入资源补抓与有界 `HEAD`/4 KiB 魔数确认；落地 HLS 主/子清单聚重与清晰度标注；完成去平台化入口盘点与前端通用文案统一。
- **不做**：若 `P2-DEC-01` 尚未批复，本阶段不改动“深度 JS 运行时钩子”。

### 7.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标文件 / 类 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M4-T1` | 增强 `PageSaveDetector.SCRIPT`：点击保存时只读遍历 `performance.getEntriesByType('resource')` 最新 64 条相关资源，在安全白名单校验后作为辅助嗅探线索进入候选合并 | [PageSaveDetector.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSaveDetector.kt)、[PageSiteAdapters.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSiteAdapters.kt) | `P2-TR-11` |
| `P2-M4-T2` | 在保存准备/检测链路新增 `MediaCueVerifier`：对点击时收集到的 `SEMANTIC_HINT` / `HEADER_HINT` / 无后缀候选（上限 3 条、单条 $\le 2\text{ s}$），携带关联 `Referer` 发起有界 `HEAD` 或 4 KiB `Range` 请求校验 `Content-Type` / `#EXTM3U` / `ftyp` 魔数 | `app/.../save/`（协同 [PageSaveDetector.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSaveDetector.kt) 与 `AndroidSaveRuntime`） | `P2-TR-11` |
| `P2-M4-T3` | 实现 `HlsCandidateGrouper`：针对同文档多条 `.m3u8` 进行主/子清单聚类、过滤分片 URL、提取路径清晰度标识并置顶 Master Playlist | `app/.../save/`（候选项排序与弹窗展现） | `P2-TR-12` |
| `P2-M4-T4` | 去平台化收敛盘点：审计 `PageSiteAdapters.kt` 与 `ResultNormalizer.kt` 确保冻结新增平台代码；检查并统一中文/英文发现与嗅探提示文案 | [PageSiteAdapters.kt](../../../app/src/main/kotlin/com/easysavevideo/app/save/PageSiteAdapters.kt)、[ResultNormalizer.kt](../../../modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ResultNormalizer.kt)、`strings.xml` / Compose 文案 | `P2-TR-14` |

### 7.3 自动化验证与准出检查单（Gate 4）
- **验证命令**：`./gradlew :app:verifyRuntimeAdmission :modules:save:test :app:testDebugUnitTest`
- **准出标准**：
  - [ ] `S12`（无后缀流点击确认）、`S14`（MSE `blob:` 经 `PerformanceResourceTiming` 找回并可保存）、`S15`（Master+Variant 聚合与清晰度标签清晰展示）全部通过；
  - [ ] `MediaCueVerifier` 确认受页面离开/标签切换/`PrivateSessionLease` 即时取消控制，耗时严格受限且不把私有文件或 HTML 错误页误判为视频；
  - [ ] 新增文案中英双语契约检查通过，未触碰既有关闭门禁与当前 **96** artifacts（GeckoView 迁移后精确准入基线）上限。

---

## 第 8 章 `P2-M5`：可选深度嗅探决策门、全量回归与真机 E2E 验收

### 8.1 目标与范围边界
- **做**：对 `P2-DEC-01`（默认关闭的“深度流媒体嗅探开关”）做出正式架构裁决；运行 `S01`～`S16` 前后对比实验；跑通全工程构建与真机 E2E 验收；产出现实证据归档。
- **不做**：不以模拟结果替代真机浏览器播放/下载测试；若深度嗅探开关在 `P2-DEC-01` 决定推迟至 Phase 3，不强行塞入未审代码。

### 8.2 任务拆解表

| 任务 ID | 实施内容 | 精确目标 | 对应需求 |
| :--- | :--- | :--- | :--- |
| `P2-M5-T1` | **Decision Gate `P2-DEC-01` 裁决与执行**：若获批启用可选高级设置开关，严格按“默认关闭 + 关闭零注入 + 仅观察响应 `Content-Type` 不读包体/Cookie + 独立契约单测”实现；否则正式登记为 Phase 3 议题 | 设置页 + 浏览器开关契约（可选） | `P2-TR-15` |
| `P2-M5-T2` | 运行 `S01`～`S16` 完整基准对比测试，输出 Phase 2 相对 `P2-M0` 的量化提升归档报告 | Phase 2 验收证据报告 | `P2-TR-16` |
| `P2-M5-T3` | 执行全量单元测试、契约测试、`:app:verifyRuntimeAdmission`、Debug/Release 构建与静态门禁检查 | 全工程模块 | `P2-TR-15`, `P2-TR-16` |
| `P2-M5-T4` | 真机端到端验收（API 30 兼容设备/模拟器 + 真机如 OPPO 测试机），覆盖通用搜索→本地验证→浏览器打开→跨域/HLS 嗅探→保存与播放→无痕清零并留存截图证据 | 真机设备与 `docs/` 验收日志 | `P2-TR-16` |

---

## 第 9 章 跨里程碑回归门禁与真机验收清单

### 9.1 标准回归命令集（macOS 环境基线）

为避免默认 OpenJDK 17 触发 `List.removeLast()` 运行期异常，macOS 下统一绑定 Android Studio JBR 21 与受控 `TMPDIR` 执行全量验证：

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  TMPDIR=/Users/lzfm/Projects/EasySaveVideo/.tmp_gradle \
  ./gradlew :app:verifyRuntimeAdmission \
            :modules:discovery:test \
            :modules:verification-local:test \
            :modules:save:test \
            :app:testDebugUnitTest \
            :app:assembleDebug \
            :app:compileReleaseKotlin
```

- **强制核对项**：
  1. `:app:verifyRuntimeAdmission` 精确输出 **96** 个已审查 runtime artifacts、0 个未授权依赖（且零 `androidx.webkit`）；
  2. 所有单元测试套件 `0 failures / 0 errors`（仅已知 `ESV_OWNED_CORPUS` 2 项跳过，总规模不低于基线并包含 `GeckoZeroWebViewContractTest` 与 `GeckoBridgeAndMediaCueTest`）；
  3. 确认 `movAdmissionEnabled = false`、`conversionExecutionEnabled = false`、`INTERPRETER_ENABLED = false`、`acceptThirdPartyCookies = false` 契约全绿。

### 9.2 真机 E2E 端到端验收场景清单

| 验收编号 | 场景与操作步骤 | 期望真机表现 |
| :---: | :--- | :--- |
| `E2E-01` | 发现页输入中/英文关键词搜索，使用通用发现源（SearXNG）加载结果 | “已核验来源”首要条目高度切题，“待验证网页”顶部条目相关性明显高于尾部无关项 |
| `E2E-02` | 查看曾因 >512 KiB HTML 或 `<article>`/`GBK` 失败的典型开源/资讯视频页本地验证结果 | 能直接在搜索阶段识别并纳入“已核验来源”（若含公开视频证据） |
| `E2E-03` | 点击搜索结果中的网页或手动输入测试页在内置浏览器中打开（含跨域 `<iframe>` 视频页） | 播放器起播或资源捕获后，顶栏“检测到视频”指示状态准确亮起 |
| `E2E-04` | 点击浏览器保存按钮触发检查（含 `master.m3u8` + 子清晰度变体场景） | 主清单被优先合并/置顶且标注流类型与清晰度选项，无 `.ts` 分片刷屏 |
| `E2E-05` | 对依赖请求 `Referer` 的跨域嵌入式视频执行下载保存（Direct / Stream） | 携带对应 `Referer`/`Origin` 顺利完成下载封装为标准 MP4 并在新版播放页正常播放 |
| `E2E-06` | 在无痕浏览模式下播放与嗅探后关闭无痕会话 | `DocumentMediaCueStore` 与请求上下文立即清零，退出后普通列表/历史/日志无任何残余痕迹 |
| `E2E-07` | 连续多标签切换、快速导航中断保存检测、后台切换 | 后台在途发现 2 秒内中止，旧标签或已取消页面的被动线索绝不串扰当前选中页面 |

---

## 第 10 章 开放决策项与审批记录表（Decision Gate）

进入编码前或里程碑推进至对应闸门时，需由产品/技术负责人确认以下 3 项关键设计决策：

| 决策编号 | 待决问题 | 备选方案与推荐 | 关联里程碑 | 状态 |
| :--- | :--- | :--- | :---: | :---: |
| **`P2-DEC-01`** | 是否在 `P2-M5` 引入“设置页高级开关（默认关闭）：深度流媒体嗅探（运行期观察 `fetch`/`XHR` 响应 `Content-Type`）”？ | **方案 A（推荐保守上线）**：Phase 2 Core（`P2-M1`～`P2-M4`）先落地纯无侵入方案；`P2-M5` 若真机样本显示纯加密混淆 URL 占比高再作为默认关闭的高级开关启用<br>**方案 B**：Phase 2 全程不加入任何页面运行时 JS 钩子，延后至 Phase 3 | `P2-M5` | **已锁定（采用方案 B：Phase 2 零 `fetch`/`XHR` Hook，延后至 Phase 3；2026-11-24 已复核源码零注入）** |
| **`P2-DEC-02`** | 离线沙箱 `AndroidLocalVerificationRenderer` 的 HTML 上限从 `64 KiB` 提升至 `256 KiB` 后，API 30+ 机型的实际渲染超时与内存阈值设定？ | **推荐**：接入 `262,144` / `1,200,000` 上限并随 GeckoView 离线会话做内存与卡死物理槽隔离验证 | `P2-M2` | **已确认定案（采用 `262,144` / `1,200,000` 上限；`AndroidLocalVerificationRenderer` 已迁至隔离私有无头 `GeckoSession`，单测与 OPPO A72 5G API 31 真机全程零 OOM/零超时）** |
| **`P2-DEC-03`** | 验证后关键词一致性复核（`P2-TR-03`）判定为“根路径跳转坍缩或关键词零命中且仅发现无关宣传短片”的结果如何处理？ | **方案 A（推荐）**：明确发生根路径坍缩的降级退回“待验证网页”并标注原因；仅关键词零命中但网页结构合理的，先明显降权沉底至“已核验来源”末尾<br>**方案 B**：全部统一退回“待验证网页” | `P2-M1` | **已锁定（采用方案 B 严格模式：根路径坍缩 `ROOT_REDIRECT_COLLAPSE` 与关键词零命中飘移 `KEYWORD_DRIFT_ZERO_HIT` 一律退回“待验证网页”并标注原因，已核验来源保持纯净）** |
| **`P2-DEC-04`** | 面对 OPPO A72 5G（Android 12）等真机系统 `System WebView 97` 过旧导致 Cloudflare Turnstile 死循环，是否以自包含内核彻底替换 Android `WebView`？ | **方案 A**：保留系统 WebView 并仅展示外跳提示<br>**方案 B（最终批准）**：彻底删除 `android.webkit`/`androidx.webkit`，全量采用 **Mozilla GeckoView 153 (`arm64-v8a`, MPL-2.0)** + `esv-gecko-bridge` | `P2-TR-17` | **已锁定并完成（采用方案 B；2026-11-24 已全量迁完、过审 96 artifacts、删除 `vendor/webkit-maven` 并完成真机验核）** |

### 10.1 阶段闸门（Gate 0 ～ Gate 4、`P2-M5` 与 GeckoView 迁移）验收完成记录

> 完整 Phase 2 基线与真机证据归档于 [03_Phase2_Verification_Report.md](03_Phase2_Verification_Report.md)；注：Gate 0 ～ Release Gate 为迁入 GeckoView 之前（95 artifacts 基线）的历史里程碑门禁记录，最新内核迁移门禁见下表末行。

| 闸门 | 责任范围 | 验收结论 | 关键核验依据（2026-11-24） |
| :--- | :--- | :---: | :--- |
| **Gate 0 (`P2-M0`)** | 改造前 `S01`～`S16` 基线与依赖基线 | **PASS** | `:app:verifyRuntimeAdmission` 精确 `95` artifacts（历史基线）；三模块基线用例全量锁档 |
| **Gate 1 (`P2-M1`)** | `@p2-discovery` 分流 / 回填 / 退回 / 重排 / UI 线索对齐 | **PASS** | 收紧 `CandidateRelevanceScorer` 关键词落地豁免；`discovery` 497/497 + 双语/卡片契约全绿 |
| **Gate 2 (`P2-M2`)** | `@p2-local-verify` 前缀读取 / 编码 / 静态 6 层 / 256 KiB 沙箱 | **PASS** | `S05`～`S10` 静态命中 `0/6 -> 6/6`、`S16` 4/4 通过；`verification-local` 88 passed / 2 skipped（`ESV_OWNED_CORPUS`） |
| **Gate 3 & 4 (`P2-M3` / `P2-M4`)** | `@p2-browser-sniff` 无后缀 / `Referer` / 补抓确认 / HLS 聚重 / 去平台化 | **PASS** | 修复 `TransientMediaProbeRegistry` 跨线程与全路径取消、`.ts` 预过滤防 32 上限截断；`S12`～`S16` 全绿、`PageSiteAdapters` 维持 3 通用适配器 |
| **Release Gate (`P2-M5`)** | 全量回归 + 门禁红线 + OPPO A72 5G 真机 E2E（迁移前基线） | **PASS** | 13 模块 **698 suites / 7,463 tests（7,461 passed / 0 failed / 2 skipped）**；`:app:testDebugUnitTest` **5,215/5,215**（>= 5,185）；`:app:verifyRuntimeAdmission` **95**（历史基线）；OPPO A72 5G `E2E-01`～`E2E-07` 通过且零崩溃/零 ANR |
| **GeckoView Migration Gate** | 全量删除 `WebView`/`androidx.webkit`，迁至 GeckoView 153 `arm64-v8a` | **PASS** | `:app:verifyRuntimeAdmission` 精确 **96** artifacts；`GeckoZeroWebViewContractTest` 与 `GeckoBridgeAndMediaCueTest` 等 13 模块 **7,494** 测试（**0 failed / 2 skipped**）；Debug APK（`237M`，含 `libxul.so`、`assets/omni.ja`、`assets/esv-gecko-bridge/`）与 Release Kotlin 编译全过；OPPO A72 5G（`U4999DLBNRR89DOR`）冷启、`esvNetBridge`、`makertube.net` 渲染及保存候选识别、模式 2、与 `24vids.com` Turnstile 加载正常且零崩溃 |
