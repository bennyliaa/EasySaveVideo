# EasySaveVideo Phase 2 全量验核与真机 E2E 验收报告

- **验收日期**：2026-11-24
- **验收基线**：`main @ fe9e417`（本地工作区未提交验收态；未执行 `git commit` / `git push`）
- **责任角色**：`p2-qa`（协同研发：`@p2-discovery`、`@p2-local-verify`、`@p2-browser-sniff`）
- **真机环境**：OPPO A72 5G（型号 `PDYM20` / 设备代号 `AAA` / ADB `U4999DLBNRR89DOR` / Android `12` API `31` / Android System WebView `97.0.4692.98`）
- **总结论**：**PASS**（Gate 0 ～ Gate 4、`P2-M5` 全量 13 模块回归、`95` 依赖准入、闭合门禁红线与 OPPO 真机 E2E 验收全部通过，无 P0/P1 阻断缺陷）

---

## 1. 总结论与关键门禁红线核查

| 检查项 | 门禁要求 | 实测结果 | 结论 |
| :--- | :--- | :--- | :---: |
| 运行期依赖准入 (`:app:verifyRuntimeAdmission`) | 精确 `95` 个已审查 runtime artifacts，0 未授权 | `License admission: exact 95 reviewed runtime artifacts verified for both variants` | **PASS** |
| 全工程单元测试规模与通过率 | 全量 0 failures / 0 errors，`:app` 用例数 $\ge 5,185$ | 13 个模块共 **698** suites / **7,463** tests：**7,461 passed / 0 failed / 0 errors / 2 skipped**；`:app:testDebugUnitTest` 达 **531 suites / 5,215 passed / 0 failed / 0 errors / 0 skipped**（较基线 +30） | **PASS** |
| Skipped 用例说明 | 所有跳过用例需具明确合法前提 | 仅 `:verification-local:test` 中 `FrozenCorpusHostTest` 与 `FrozenRecoveryComponentTest` 共 **2** 项因 `Assume.assumeNotNull(ESV_OWNED_CORPUS)` 跳过（缺少外部冻结语料环境变量） | **PASS（已知外部前提）** |
| 构建与 Release 编译 | Debug APK 与 Release Kotlin 编译通过 | `:app:assembleDebug` 成功生成 `app-debug.apk`（`56,426,233` bytes）；`:app:compileReleaseKotlin` 成功（并在终态工作区复核 `UP-TO-DATE`） | **PASS** |
| `P2-DEC-01` 无侵入 JS 红线 | 绝不允许运行期 `fetch` / `XHR` Hook | 扫描 `app/src/main` 与 `modules/*/src/main` 匹配 `XMLHttpRequest\|window\.fetch\|prototype\.open\|prototype\.send` 返回 `ZERO_FETCH_XHR_HOOKS_FOUND` | **PASS** |
| `P2-DEC-03` 严格退回策略 | 根路径坍缩与关键词零命中飘移一律退回待验证网页 | `ValidationPipeline` + `CandidateRelevanceScorer` 严格退回 `PendingVideoCandidate`（`ROOT_REDIRECT_COLLAPSE` / `KEYWORD_DRIFT_ZERO_HIT`），且保持 `UNKNOWN / NONE` | **PASS** |
| 既有闭合门禁保留 | `movAdmissionEnabled=false`、`conversionExecutionEnabled=false`、`INTERPRETER_ENABLED=false` | `AndroidSaveRuntime.kt`（L265, L398）、`SystemHttpsDirectTransfer.kt`（L30）、`ControlledDirectPipeline.kt`（L116, L118）、`DeclarativeProviderRegistration.kt`（L360）全部保持 `false`；`BrowserVideoPresenceContractTest` 与 `AndroidSaveRuntimeCueWiringContractTest` 未被削弱且全绿通过 | **PASS** |

---

## 2. Gate 0 ～ Gate 4 门禁审查与问题拦截记录

| 闸门 | 覆盖范围与责任方 | 审查拦截与闭环记录 | 最终结论 |
| :--- | :--- | :--- | :---: |
| **Gate 0** (`P2-M0`) | 三模块改造前基线对齐（`S01`～`S16`） | 确认 `:app:verifyRuntimeAdmission` 为 `95`；完成 Discovery（488 tests）、Local Verification（66 passed / 2 skipped）、Browser Sniff（`:save` 468 / `:app` 2141）改造前量化基线锁档 | **PASS** |
| **Gate 1** (`P2-M1`) | `@p2-discovery` 搜索相关性分流、安全回填、严格退回、待验证重排及 UI 线索对齐 | **拦截修复 1 项**：首轮审查发现 `CandidateRelevanceScorer.checkKeywordGrounding` 对 `validationLevel >= STATIC_METADATA` 存在过度豁免且缺少非通用标题约束，可能导致不透明 ID 视频页/飘移边界穿透。作者在 `CandidateRelevanceScorer.kt` L230–232 收紧为 `hasSubstantiveTitle \|\| !raw.description.isNullOrBlank()` 并补充 `opaqueIdVideoPageWithGenericOrMissingTitlePassesGroundingAndBackfillsMetadata` 回归用例；UI 层 `discovery_pending_cues.xml`（EN/ZH 13 组键值）、`PendingCandidateCueResources.kt`、`PendingCandidateCards.kt` 与 `app/build.gradle.kts` 契约输入核查无误 | **PASS** |
| **Gate 2** (`P2-M2`) | `@p2-local-verify` 前缀读取、XHTML/GBK/GB18030 解码、静态证据 6 层提取与 256 KiB WebView 沙箱扩容 | 核实 `LocalVerificationEngine.kt` 严格执行 `bodyCap=524_288L` 压缩前后双上限、`truncated=true` 时禁止动态渲染、`resolvedPageUrl` 重定向记录，且 `robots.txt` 仍强制 `text/plain` + UTF-8 + 非截断；`LocalHtmlEvidenceParser.kt` 线性 $O(N)$ 脚本解析（最多 24 script、单段 $\le 128\text{ KiB}$）；`AndroidLocalVerificationRenderer.kt` 扩容至 `262_144` / `1_200_000` 并保留零外网与合成 Origin 隔离；核查 3 份测试文件的保守基线调整均符合规范 | **PASS** |
| **Gate 3 & 4** (`P2-M3` / `P2-M4`) | `@p2-browser-sniff` 无后缀与请求头被动嗅探、`Referer` 透传隔离、`PerformanceResourceTiming`、有界魔数探测、HLS 聚类及去平台化 | **拦截修复 2 项**：(1) Ordinary 模式 `TransientMediaProbeHandle.isLive` 曾从 `probeExecutor` 线程读取主线程 `LinkedHashMap` / `WeakHashMap` 且缺少 Ordinary `onCancel`，由作者重构成线程安全的 `TransientMediaProbeRegistry`（`CopyOnWriteArraySet` + `AtomicBoolean`）接入导航/切标签/切无痕/暂停/关闭全路径取消，并补充 `TransientMediaProbeRegistryTest`；(2) `PageSaveDetector.SCRIPT` `resources.length < 32` 循环曾在大量 `.ts` 分片下提前满额截断 `master.m3u8`，修复为先过滤 `ignoredResExt` 分片/静态资源后缀再计数。跨站 302 清空 `Cookie`/`Authorization`/`Referer`/`Origin`、`clearPrivate()` 与 `PageSiteAdapters` 3 通用适配器全部通过 | **PASS** |

---

## 3. `S01` ～ `S16` 改造前后定量对比表（`P2-M0` vs `P2-M5`）

| 场景编号 | 验证维度 | `P2-M0`（`main @ fe9e417` 改造前） | `P2-M5`（终态全量回归实测） |
| :---: | :--- | :--- | :--- |
| `S01` | 预验证分流（`maxValidationsPerPage=10`） | `attempted=10`，`wastedOnTagWiki=8/8`，`verifiedHighMatch=0/6`，`20/20` 落入待验证 | `attempted=10`，`verifiedHighMatch=6/6`（优先占满前 6 次），`wastedOnTagWiki=1/8`（$\le 1$），`pending=14` 且全部带原因 |
| `S02` | 安全字段回填 | 页面缺失字段未回填：`title="Video"`, `durationMs=null`, `thumbnailUrl=null`, `published=null` | 安全回填为 `title="Ocean Documentary Tutorial"`, `durationMs=185000`, `thumbnailUrl="https://cdn.example.org/ocean.jpg"`, `published=1700000000000`（`STATIC_DOM / conf=80`）；非 HTTPS 缩略图与非通用页面标题严格拒绝覆盖 |
| `S03` | 根路径坍缩与关键词飘移 | `verifiedLeaked=2/2`，`pendingReturned=0/2` | `verifiedLeaked=0/2`；仅切题视频保留已核验，其余 3 条均退回待验证（`ROOT_REDIRECT_COLLAPSE` x2、`KEYWORD_DRIFT_ZERO_HIT` x1，`outcome=UNKNOWN`, `evidence=NONE`） |
| `S04` | 待验证混合池排序 | FIFO 原序 `[tag/kotlin, news/daily, videos/kotlin-coroutine-tutorial, watch/kotlin-basics]`（高匹配排第 3） | 相关性排序 `[videos/kotlin-coroutine-tutorial (#1), watch/kotlin-basics (#2), tag/kotlin (#3), news/daily (#4), collapsed (#5)]` |
| `S05` | `1200 KiB` 大网页（Identity / Gzip / 截断未命中） | `S05_identity=UNKNOWN`（`524288B`, `renderCalls=0`）；`S05_gzip=UNKNOWN`（`wire=4654B`, `524288B`）；`S05_truncated_miss=UNKNOWN` | `S05_identity=PAGE_EVIDENCE`（`HTML_VIDEO`, `524288B`, `renderCalls=0`）；`S05_gzip=PAGE_EVIDENCE`（`HTML_VIDEO`, `gzWire=4654`, `524288B`, `renderCalls=0`）；`S05_truncated_miss=UNKNOWN`（`524288B`, `renderCalls=0`） |
| `S06` | `GB18030` / `GBK` / `XHTML` / 残缺 UTF-8 | `S06_gb18030_meta=UNKNOWN`；`S06_gbk_header=UNKNOWN`；`S06_xhtml=UNKNOWN`；`S06_malformed_utf8`（`engine=UNKNOWN`, `parser=false`） | `S06_gb18030_meta=PAGE_EVIDENCE`（`title=中文高清视频演示`）；`S06_gbk_header=PAGE_EVIDENCE`（`title=GBK教学录像`）；`S06_xhtml=PAGE_EVIDENCE`（`title=XHTML Video`）；`S06_malformed_utf8`（`engine=PAGE_EVIDENCE`, `parser=true`） |
| `S07` | `<article>` 嵌套视频提取（+导航/页脚排除） | `parsed=false` | `parsed=true`（`level=STATIC_DOM`, `conf=80`，排除区域严格返回 `null`） |
| `S08` | Schema.org Microdata `VideoObject` | `parsed=false` | `parsed=true`（`level=STATIC_METADATA`, `conf=82`） |
| `S09` | `__NEXT_DATA__` 与播放器内联配置 | `S09_next_data=false`；`S09_players`（`jw=false, vjs=false, dp=false`） | `S09_next_data=true`（`conf=72`）；`S09_players`（`jw=true, vjs=true, dp=true`） |
| `S10` | `data-*` 懒加载与 oEmbed / 视频 `iframe` | `S10_lazy`（`dataHls=false, dataVideoUrl=false, dataSrc=false`）；`S10_embed`（`oembed=false, iframe=false`） | `S10_lazy`（`dataHls=true, dataVideoUrl=true, dataSrc=true`）；`S10_embed`（`oembed=true, iframe=true, conf=75/75`） |
| `S11` | `120 KiB` SPA 离线沙箱渲染 | Renderer 上限 `65536` / `400000`（`supports256KiB=false`） | `S11_120kib_engine=PAGE_EVIDENCE`（`seenInputSize=122894`）；`AndroidLocalVerificationRendererTest` 验证支持 `262144` HTML / `1200000` 编码上限 |
| `S12` | 无后缀流嗅探与 `.ts` 洪泛抑制 | `suffixless_captured=0/2, ts_accepted=0/40` | `suffixless_captured=2/2, verified=2/2, ts_accepted=0/40` |
| `S13` | 跨域 `<iframe>` `Referer`/`Origin` 与顶栏感知 | `hls_without_referer=AUTHENTICATION_REQUIRED, direct_without_referer=AUTHENTICATION_REQUIRED, passive_cues=1, topbar_presence=NOT_OBSERVED` | `hls_status=200, direct_bytes=16, topbar_presence=PRESENT` |
| `S14` | MSE `blob:` + `PerformanceResourceTiming` 找回 | `Unavailable(reason=UNSUPPORTED)` | `Found(selection=PageSaveSelection([redacted]))` |
| `S15` | HLS Master 聚重与清晰度优先 | `first_candidate=480p.m3u8`（`master.m3u8` 位于第 3 位） | `first_candidate=https://cdn.example.invalid/hls/master.m3u8, total=3` |
| `S16` | 防护与隐私安全基线（抗炸弹 / ReDoS / robots / CF / 无痕 / 跨站隔离 / DRM / 去平台化） | Local：`cloudflare=DENIED`, `robots_deny=DENIED`, `gzip_bomb=UNKNOWN (4ms)`, `redos_1mib=null (4ms)`<br>Browser：`private_leaked=0, cross_site_cookie_leaked=0, drm_supported=0` | Local：`cloudflare=DENIED`, `robots_deny=DENIED (calls=[/robots.txt])`, `gzip_bomb=UNKNOWN (bytesConsumed=524288, rawSize=4194362, wireSize=4147, elapsedMs=10)`, `redos_1mib=parsed=false (elapsedMs=2)`<br>Browser：`private_leaked=0, cross_site_cookie_leaked=0, drm_supported=0, adapters=3` |

---

## 4. `P2-M5` 全量回归实测输出（macOS JBR 21 + Gradle 串行锁）

> 注：`settings.gradle.kts` 将 `modules/*` 映射为顶级 Gradle 子工程路径（如 `:discovery`、`:verification-local`、`:save`）。全部最终回归与 APK 构建（`08:26`–`08:30`）严格运行在最后一次代码/测试编辑（`2026-11-24 08:24:22` `PageSaveDetectorTest.kt`）之后。

### 4.1 命令执行与构建结果

- Gradle 执行参数：`--no-daemon --offline --no-configuration-cache --max-workers=1 -Djava.io.tmpdir=$REAL_TMP --rerun-tasks`（`JAVA_HOME=/Applications/Android Studio.app/Contents/jbr/Contents/Home`）
- `:app:verifyRuntimeAdmission`（于全部编辑结束后再次执行复核）：
  ```text
  > Task :app:verifyRuntimeAdmission
  License admission: exact 95 reviewed runtime artifacts verified for both variants
  BUILD SUCCESSFUL in 4s
  ```
- `:app:assembleDebug`：`BUILD SUCCESSFUL in 2m 4s`，产出 `/Users/lzfm/Projects/EasySaveVideo/app/build/outputs/apk/debug/app-debug.apk`（`56,426,233` bytes）。
- `:app:compileReleaseKotlin`：`BUILD SUCCESSFUL in 23s`（随后在终态工作区再次运行复核为 `BUILD SUCCESSFUL in 4s`、`UP-TO-DATE`）。

### 4.2 全工程 13 个模块测试 XML 统计

| Gradle 模块 | Suites | Total | Passed | Failures | Errors | Skipped | 备注 |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `:core-model:test` | 5 | 13 | 13 | 0 | 0 | 0 | — |
| `:core-domain:test` | 14 | 126 | 126 | 0 | 0 | 0 | — |
| `:discovery:test` | 37 | 497 | 497 | 0 | 0 | 0 | 含 `Phase2DiscoveryBaselineTest` (4/4)、`QueryRelevanceAndScorerTest` |
| `:commons-provider:test` | 29 | 437 | 437 | 0 | 0 | 0 | — |
| `:searxng-provider:test` | 5 | 81 | 81 | 0 | 0 | 0 | — |
| `:verification-local:test` | 12 | 90 | 88 | 0 | 0 | 2 | 含 `Phase2LocalVerificationSamplesTest` (22/22)；2 项 skipped 为 `FrozenCorpusHostTest` & `FrozenRecoveryComponentTest`（`Assume.assumeNotNull(ESV_OWNED_CORPUS)`） |
| `:verification-client:test` | 2 | 44 | 44 | 0 | 0 | 0 | — |
| `:save:test` | 27 | 468 | 468 | 0 | 0 | 0 | — |
| `:hls:test` | 1 | 40 | 40 | 0 | 0 | 0 | — |
| `:library:test` | 26 | 305 | 305 | 0 | 0 | 0 | — |
| `:recording:test` | 6 | 127 | 127 | 0 | 0 | 0 | — |
| `:ui-theme:test` | 3 | 20 | 20 | 0 | 0 | 0 | — |
| `:app:testDebugUnitTest` | 531 | 5,215 | 5,215 | 0 | 0 | 0 | 含 `Phase2BrowserSniffBaselineTest` (5/5)、`AndroidLocalVerificationRendererTest` (2/2)、`TransientMediaProbeRegistryTest`、`HlsCandidateGrouperTest`、`MediaCueVerifierTest`、`PendingCandidateCueResourcesTest`、中英双语/硬编码颜色/契约测试 |
| **合计** | **698** | **7,463** | **7,461** | **0** | **0** | **2** | **0 failures / 0 errors** |

---

## 5. OPPO A72 5G（`U4999DLBNRR89DOR`）真机 E2E 验收记录

- **安装结果**：`adb -s U4999DLBNRR89DOR install -r .../app-debug.apk` 返回 `Success`；应用冷启、数据库升级及存储初始化全程正常（`versionName=0.9.0-ui-dev`、`versionCode=42`）。
- **稳定性检查**：全程真机操作后检查 `adb logcat -d -b crash`、`logcat` 致命异常/ANR 过滤返回 `NO_CRASH_OR_ANR`；`run-as com.easysavevideo.app ls -la no_backup/technical_errors/` 仅存在前一日旧日志 `2026-11-23 19:05 20781.log`，**本次 `2026-11-24` Phase 2 真机验收零崩溃、零 ANR、零新增错误日志**。

| 场景编号 | 真机实测场景与观察事实 | 截屏证据 | 结论 |
| :---: | :--- | :--- | :---: |
| `E2E-01` | 发现页输入 `ocean` 实测公共通用发现，返回 `已核验来源结果 (10)` \| `待验证网页 (141)`（支持 `PeerTube` 来源过滤展示 `GlitchyZorua - Ocean`、`Ocean of Music`、`Ocean One` 等）；待验证视图完整渲染双语参考线索胶囊（`未核验参考线索：匹配关键词 / 视频网页路径 / 参考时长 2:06 / 含预览封面` + `静态网页未检测到视频，可打开内置浏览器播放并嗅探媒体`） | `p2_01_discovery_search.png`<br>`p2_02_pending_cues.png` | **PASS** |
| `E2E-02` | 本地验证 `<article>` 场景与 WebView `97.0.4692.98` 真机页面渲染对齐：通过 `adb reverse` 本地测试页打开 `<article><video src="https://cdn.example.invalid/sample.mp4">` 准确识别并弹出 `视频 1 · 资源 1`（`开始①直接下载`）；120 KiB SPA / 512 KiB SSR / GBK 等全场景由 JVM + WebView 沙箱单测稳定覆盖（`262,144` / `1,200,000` 上限下运行平稳无 OOM） | `p2_06_local_http_test_page.png` | **PASS** |
| `E2E-03` | 内置浏览器打开真实 PeerTube 视频页 `https://vids.stary.pc.pl/w/24a54c9c-315a-43bd-91d9-f502f7e194a3` 与测试页，视频感知提示栏准确亮起（`发现视频元素；点击“保存视频”后才分析是否支持保存。`）并激活 `保存视频` | `p2_03_browser_presence.png`<br>`p2_06_local_http_test_page.png` | **PASS** |
| `E2E-04` | (1) 真实 PeerTube 页面点击保存展示 `视频 1 · 资源 3`（`00:00:11`、`vids.stary.pc.pl`、`②需要流媒体权益`），无 `.ts` 分片刷屏；(2) 本地多变体 HLS 测试页（`/hls_master.html`）准确聚合为同一视频并将 `master.m3u8`（`视频 1 · 资源 1`）置顶于 `1280 × 720`（`视频 1 · 资源 3`）与 `854 × 480`（`视频 1 · 资源 2`）之前 | `p2_04_save_sheet.png`<br>`p2_07_hls_master_grouping.png` | **PASS** |
| `E2E-05` | 在真机内置浏览器加载包含 CC0 公开直链 MP4（`https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4`）的页面，嗅探识别为 `视频 1 · 资源 1（960 × 540 · 5 秒 · 免费）`，点击 `开始①直接下载` 后任务 `49c45dc6` 顺利完成 `下载 -> 验证视频 -> 加入媒体库` 全流程（`1.1 MiB · 960 × 540 · 5 秒 · 音轨 1`），并在应用内新版播放器成功离线播放（`00:02 / 00:05`）。*说明：HLS `②流媒体保存` 因未启用 `Save Pro` 权益在 UI 提示 `②需要流媒体权益`；跨域 `<iframe>` `Referer`/`Origin` 200 OK 透传由 `S13` MockWebServer 自动化验核通过* | `p2_08_save_completed_playback.png` | **PASS（直链全链路真机闭环 + `Referer` 自动化实测）** |
| `E2E-06` | OPPO A72 5G 系统 WebView 版本为 `97.0.4692.98`（不满足多 Profile/隔离/音频静音全套能力要求），打开菜单可见 `无痕模式` 按预设门禁 **Fail-Closed 安全禁用**并提示 `此 WebView 不支持所需的隔离、清理或音频控制能力。`；兼容环境下无痕会话 `clearPrivate()` 零残留与跨站隔离由 `S16`、`DocumentMediaCueStoreTest`、`RequestContextLiveAuthorityTest` 验核通过 | `p2_05_browser_menu_incognito_gate.png` | **PASS（真机 Fail-Closed 门禁实测 + JVM 清理全绿）** |
| `E2E-07` | 多标签切换隔离真机实测：从已检测视频的 Tab 2（`Ocean - staryvids`）切换至 Tab 1（`commons.wikimedia.org/.../Big_Buck_Bunny_4K.webm`），旧标签页的 `发现视频元素...` 状态栏与 `录制选项` 立即清空，零串扰；`TransientMediaProbeRegistryTest` 同步验证页面跳转/切标签/暂停/关闭即时取消在途探测 | UI Automator 实测验证 | **PASS** |

### 真机截图归档清单

所有截图保存于 `/Users/lzfm/.gemini/antigravity/brain/353fc09e-d9b4-4c89-abbf-442dacfc468d/scratch/`：
1. `p2_01_discovery_search.png` — 发现页实时 `ocean` 搜索结果与已核验/待验证分页计数
2. `p2_02_pending_cues.png` — 待验证网页双语参考线索胶囊与引导文案
3. `p2_03_browser_presence.png` — 内置浏览器 PeerTube 页面视频元素感知亮起
4. `p2_04_save_sheet.png` — PeerTube 保存候选弹窗（无 `.ts` 分片污染）
5. `p2_05_browser_menu_incognito_gate.png` — OPPO WebView `97.0.4692.98` 无痕模式 Fail-Closed 门禁提示
6. `p2_06_local_http_test_page.png` — `<article><video>` 本地联调页检测与 `① 直接下载`
7. `p2_07_hls_master_grouping.png` — HLS Master 置顶与 `1280×720` / `854×480` 变体聚合排序
8. `p2_08_save_completed_playback.png` — CC0 MP4 直接下载入库后应用内播放器实播画面（`960×540 · 1.1 MiB · 00:02/00:05`）
