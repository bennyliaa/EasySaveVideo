# EasySaveVideo Phase 2.5 全量验核与真机 E2E 验收报告

- **验收日期**：2026-11-24
- **验收基线**：`main @ fe9e417` + Phase 2 + Phase 2.5 本地工作区（未执行 `git commit` / `git push`）
- **责任角色**：`p25-qa`（协同研发：`@p25-cloudflare-fix`、`@p25-blacklist-engine`、`@p25-discovery-ui`）
- **真机环境**：OPPO A72 5G（型号 `PDYM20` / 设备代号 `AAA` / ADB `U4999DLBNRR89DOR` / Android `12` API `31` / Android System WebView `97.0.4692.98`）
- **总结论**：**PASS**（5 项 Phase 2.5 增强需求分模块代码审查、权限与红线门禁、13 模块全量回归、精确 95 runtime artifacts 准入、Debug/Release 构建与 OPPO AAA 真机 E2E 实测全部通过，无 P0/P1 阻塞缺陷）

---

## 1. 总结论与关键门禁红线核查

| 检查项 | 门禁要求 | 实测结果 | 结论 |
| :--- | :--- | :--- | :---: |
| 运行期依赖准入 (`:app:verifyRuntimeAdmission`) | 精确 `95` 个已审查 runtime artifacts，0 未授权 | `License admission: exact 95 reviewed runtime artifacts verified for both variants` | **PASS** |
| 全工程单元测试规模与通过率 | 全量 0 failures / 0 errors，全部跑在最后一次代码编辑（`10:36:50`）之后 | 13 个模块共 **703** suites / **7,488** tests：**7,486 passed / 0 failed / 0 errors / 2 skipped**；`:app:testDebugUnitTest` 达 **534 suites / 5,231 passed / 0 failed / 0 errors / 0 skipped**（较 Phase 2 的 `5,215` 新增 `+16`） | **PASS** |
| Skipped 用例说明 | 跳过用例仅限已知外部环境前提 | 仅 `:verification-local:test` 中 `FrozenCorpusHostTest` 与 `FrozenRecoveryComponentTest` 共 **2** 项因缺少 `ESV_OWNED_CORPUS` 环境变量跳过 | **PASS（已知外部前提）** |
| 构建与 Release 编译 | Debug APK 与 Release Kotlin 编译通过 | `:app:assembleDebug` 成功生成 `/Users/lzfm/Projects/EasySaveVideo/app/build/outputs/apk/debug/app-debug.apk`（`56,795,813` bytes）；`:app:compileReleaseKotlin` 成功（`102 actionable tasks: 102 executed`） | **PASS** |
| 既有闭合门禁与默认设置 | `movAdmissionEnabled=false`、`conversionExecutionEnabled=false`、`INTERPRETER_ENABLED=false`、`acceptThirdPartyCookies=false` | `AndroidSaveRuntime.kt`（L265, L398）、`SystemHttpsDirectTransfer.kt`（L30）、`ControlledDirectPipeline.kt`（L116, L118）、`DeclarativeProviderRegistration.kt`（L360）及 `Settings.kt`（L18 `acceptThirdPartyCookies: Boolean = false`）全部保持 `false`；4 份锁定 XML（`discovery_address.xml` 5 键、`discovery_options.xml` 30 键、`video_presence.xml` 3 键、`browser_js_dialog.xml` 10 键）键数未改 | **PASS** |
| 零 `fetch`/`XHR` JS Hook | 严禁运行期注入 `fetch` / `XHR` Hook | 扫描 `app/src/main` 与 `modules/*/src/main` 匹配 `XMLHttpRequest\|window\.fetch\|prototype\.open\|prototype\.send` 返回 `ZERO_FETCH_XHR_HOOKS_FOUND` | **PASS** |
| 零 CAPTCHA 绕过与 UA 伪装 | 严禁自动过验证、改写 UA 或绕过 `robots.txt` | `SystemBrowserHost` 仅就地保留同一 `WebView` 会话、不修改 `userAgentString`；`BoundedSiteVideoCrawler` 强制执行 `LocalRobotsCache` / `LocalRobotsPolicy` 与 `isStandaloneChallenge` 拒绝 | **PASS** |

---

## 2. 分模块代码与契约审查明细

### 2.1 `@p25-cloudflare-fix`：人机验证页兼容性修复（第 3 项需求）

- **核心改动文件**：
  - [SystemBrowserHost.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt)
  - [BrowserScreen.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt)
  - [browser_challenge_cookies.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values/browser_challenge_cookies.xml) / [values-zh-rCN/browser_challenge_cookies.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values-zh-rCN/browser_challenge_cookies.xml)
  - [SystemBrowserChallengeNavigationTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/test/kotlin/com/easysavevideo/app/browser/SystemBrowserChallengeNavigationTest.kt)
- **QA 审查要点**：
  1. `shouldOverrideUrlLoading`（`SystemBrowserHost.kt` L1691–L1730）：合法主框架 `http/https` 非重定向页面内导航不再 `handler.post { load(next) }` 触发 `recreateEntry` 销毁 WebView；先执行 `invalidateDocumentAuthority(entry)`、校验 `entryLive(entry)` 与无痕 `prepareEntryNavigation(entry)`，随后调用 `owner.beginNavigation`，更新 `entry.request`、`entry.suppressed = false`、`entry.admission`、`entry.historyPosition = null`、`activeCueScope`、`challengeScope`、`cancelTransientMediaProbes`、`discoveryOrigins.invalidate`、`historyRecorder?.controlledNavigationRequested()` 并 `publish()`，最后返回 `!entryLive(entry) || !owner.isCurrent(next)`（正常路径 `false`），让 Chromium 在同一 `WebView` 内核实例内保留 `sessionStorage`、`Referer`、`Sec-Fetch-Site` 与挑战状态。
  2. `loadOwned()`（L1094–L1105）内 `recreateEntry(request.context)` 完整保留，兼容新地址打开与后台导航；`BrowserVideoPresenceContractTest`、`BrowserJsDialogContractTest`、`BrowserPrivateSameDocumentContractTest`、`DiscoveryAddressContractTest` 全部无需放宽即通过。
  3. Cookie 落盘：仅在 `onPageFinished`（L1789–L1791）中 `acceptedFinish == true` 且普通模式 `if (entry.session == null)` 时执行 `CookieManager.getInstance().flush()`；`doUpdateVisitedHistory` 与无痕模式均不触碰 `CookieManager`。
  4. 交互式 403/503 挑战页与第三方 Cookie 提示：`onReceivedHttpError`（L1873）通过 `isInteractiveChallengeHttpError`（L2028–L2041）识别 `cf-mitigated: challenge` 的 HTML 页面，避免误触发 `HTTP_FAILURE` 错误页替换；`shouldInterceptRequest`（L1649–L1665）在普通模式 `!settings.acceptThirdPartyCookies` 下识别 `challenges.cloudflare.com`、`hcaptcha.com`/`*.hcaptcha.com`、`www.recaptcha.net`、`www.google.com/recaptcha*` 子资源后在主线程二次校验当前 tab/epoch 并置位只读状态 `challengeThirdPartyCookieHint`；`BrowserScreen.kt`（L530–L572）渲染 SkinKit 合规提示条并调用 `onSettings(SettingsEdit.BrowserThirdPartyCookies(true))` + `browser.reload()`。

### 2.2 `@p25-blacklist-engine`：网站黑名单引擎、隐藏源存储与模式 2 爬虫（第 2 / 4 / 5 项底层）

- **核心改动文件**：
  - `:discovery`：[SiteBlacklistPolicy.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/discovery/src/main/kotlin/com/easysavevideo/discovery/SiteBlacklistPolicy.kt)、[ValidationPipeline.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/discovery/src/main/kotlin/com/easysavevideo/discovery/ValidationPipeline.kt)、[VideoDiscoveryCoordinator.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/discovery/src/main/kotlin/com/easysavevideo/discovery/VideoDiscoveryCoordinator.kt)、[SiteBlacklistPolicyAndPipelineTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/discovery/src/test/kotlin/com/easysavevideo/discovery/SiteBlacklistPolicyAndPipelineTest.kt)
  - `:verification-local`：[SiteFriendLinkExtractor.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/SiteFriendLinkExtractor.kt)、[BoundedSiteVideoCrawler.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/verification-local/src/main/kotlin/com/easysavevideo/verification/local/BoundedSiteVideoCrawler.kt)、[SiteFriendLinkAndCrawlerTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/modules/verification-local/src/test/kotlin/com/easysavevideo/verification/local/SiteFriendLinkAndCrawlerTest.kt)
  - `:app`：[SiteBlacklistStore.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/discovery/SiteBlacklistStore.kt)、[HiddenSiteSourceStore.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/discovery/HiddenSiteSourceStore.kt)、[Mode2SiteDiscoveryController.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/discovery/Mode2SiteDiscoveryController.kt)、[BlacklistAndMode2ControllerTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/test/kotlin/com/easysavevideo/app/discovery/BlacklistAndMode2ControllerTest.kt)
- **QA 审查要点**：
  1. `SiteBlacklistPolicy`：`normalizeHost` 仅剥离单个前导 `www.` 并完整保留多级域名（如 `vids.stary.pc.pl` 不会截断到 `pc.pl` 误伤 `other.pc.pl`，而 `www.a.com` 规范为 `a.com` 后同时拦截 `a.com` 与 `sub.a.com`）；`ValidationPipeline` 在验证前与校验后均复核 `pageUrl` 与 `resolvedPageUrl`；`VideoDiscoveryCoordinator.applyBlacklist` 同步剔除 `checkpoint.pool`、`pendingPool` 与 `pages` 并连续重编号，单测验证与 `DiscoveryCheckpointCodec` 往返完全兼容。
  2. `HiddenSiteSourceStore`（上限 32）独立存储于 `esv_hidden_site_sources_v1`，与 `OpenVideoProvidersRegistration`、`SearxngSourceRegistration`、`ProviderManagementScreen` 彻底隔离。
  3. `BoundedSiteVideoCrawler`：严格复用 `LocalHtmlEvidenceParser` 6 层静态解析、`LocalRobotsCache` 与 `isStandaloneChallenge`（遇挑战页/robots 拒绝立即停止）；`maxPages = 24`（主站 `<= 16` 页、友链最多 `4` 站且每站 `<= 3` 页）、单页 `512 KiB` 流式前缀、单请求 `6s` / 单轮 `25s` / 并发 `3`；`allowLoopbackForDebug = BuildConfig.DEBUG` 使 Release 构建严格拦截非公网 IP，Debug 构建允许 `adb reverse` 本地回路联调；支持 `GET <form>` 站内检索与无表单链接匹配，`SiteFriendLinkExtractor` 识别中英文友链容器与底栏外链主页并排除社交/分享/ICP 备案/广告/应用商店/黑名单域。

### 2.3 `@p25-discovery-ui`：发现页卡片交互、黑名单管理与模式 2 界面联动（第 1 / 2 / 4 / 5 项 UI）

- **核心改动文件**：
  - [PendingCandidateCards.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/ui/PendingCandidateCards.kt)
  - [DiscoverySiteModePanel.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/ui/DiscoverySiteModePanel.kt)
  - [DiscoveryScreen.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt)
  - [AndroidDiscoveryController.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/kotlin/com/easysavevideo/app/discovery/AndroidDiscoveryController.kt)
  - [discovery_blacklist.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values/discovery_blacklist.xml) / [values-zh-rCN/discovery_blacklist.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values-zh-rCN/discovery_blacklist.xml)
  - [discovery_site_mode.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values/discovery_site_mode.xml) / [values-zh-rCN/discovery_site_mode.xml](file:///Users/lzfm/Projects/EasySaveVideo/app/src/main/res/values-zh-rCN/discovery_site_mode.xml)
  - [app/build.gradle.kts](file:///Users/lzfm/Projects/EasySaveVideo/app/build.gradle.kts)（登记新增契约资源/源码输入）
  - 契约单测：[PendingCandidateWiringTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/test/kotlin/com/easysavevideo/app/ui/PendingCandidateWiringTest.kt)、[DiscoveryNavigationSourceContractTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/test/kotlin/com/easysavevideo/app/discovery/DiscoveryNavigationSourceContractTest.kt)、[DiscoveryBlacklistAndSiteModeContractTest.kt](file:///Users/lzfm/Projects/EasySaveVideo/app/src/test/kotlin/com/easysavevideo/app/ui/DiscoveryBlacklistAndSiteModeContractTest.kt)
- **QA 审查要点**：
  1. 待验证卡片彻底删除底部 `EsvButton(R.string.discovery_pending_open)`（“打开候选原网页”），外层 `Column` 改用 `.combinedClickable(onClick = { onOpen(candidate) }, onLongClick = ...)`，点击整张卡片直开浏览器。
  2. 已核验结果卡片（`DiscoveryScreen.kt` L1203–L1205）、待验证卡片（L1099–L1100）及模式 2 视频卡片（L1089–L1091）均支持长按弹出 `EsvDialog` 确认拉黑弹窗，确认后 `AndroidDiscoveryController.addBlacklistedDomain` 立即同步持久化并剔除 UI 与后台池/模式 2 结果；`optionsContent` 内新增 `网站黑名单` 管理卡片支持单项移除与清空。
  3. 地址栏上方新增模式 1/模式 2 分段切换；模式 1 原样保留 `MainActivity.onOpenAddress`；模式 2 地址提交触发 `mode2SiteController.startSiteCrawl`，下方搜索框触发 `mode2SiteController.searchKeyword`；双语资源键同步、SkinKit 无硬编码颜色与 `ResourceLanguageScanTest`/`BrandNameScanTest`/`DiscoveryHeaderPlanTest` 全数通过。

---

## 3. 全工程 13 模块终局回归实测输出

> 注：全部回归命令在最后一次代码/资源编辑（`2026-11-24 10:36:50` `DiscoveryScreen.kt`）之后，于 `2026-11-24 10:46–10:48` 通过 Gradle 串行锁 + JBR 21 执行（`--no-daemon --offline --no-configuration-cache --max-workers=1 --rerun-tasks`，并设置 `TMPDIR` 与 `JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/private/tmp/esv_phase2_gradle` 确保 `TestWorker` 子 JVM 解析到真实非软链路径以正确执行 `EditArtifactFilesTest`、`RecordedSegmentFilesTest`、`LocalHlsAddressTest` 与 `VaultMediaFilesTest` 规范路径校验）。

### 3.1 Gradle 构建与准入任务输出

- `:app:verifyRuntimeAdmission`：`License admission: exact 95 reviewed runtime artifacts verified for both variants`
- `:app:assembleDebug`：`BUILD SUCCESSFUL`，产出 `/Users/lzfm/Projects/EasySaveVideo/app/build/outputs/apk/debug/app-debug.apk`（`56,795,813` bytes）
- `:app:compileReleaseKotlin`：`BUILD SUCCESSFUL`（总回归 `BUILD SUCCESSFUL in 2m 7s`，`102 actionable tasks: 102 executed`）

### 3.2 全工程 13 模块单元测试 XML 统计

| Gradle 模块 | Suites | Total | Passed | Failures | Errors | Skipped | 备注 |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `:core-model:test` | 5 | 13 | 13 | 0 | 0 | 0 | — |
| `:core-domain:test` | 14 | 126 | 126 | 0 | 0 | 0 | 含 `RecoverySettingsTest` (`acceptThirdPartyCookies = false`) |
| `:discovery:test` | 38 | 502 | 502 | 0 | 0 | 0 | 含 `SiteBlacklistPolicyAndPipelineTest` (5/5) |
| `:commons-provider:test` | 29 | 437 | 437 | 0 | 0 | 0 | — |
| `:searxng-provider:test` | 5 | 81 | 81 | 0 | 0 | 0 | — |
| `:verification-local:test` | 13 | 94 | 92 | 0 | 0 | 2 | 含 `SiteFriendLinkAndCrawlerTest` (4/4)；2 skipped 为 `FrozenCorpusHostTest` & `FrozenRecoveryComponentTest`（`ESV_OWNED_CORPUS`） |
| `:verification-client:test` | 2 | 44 | 44 | 0 | 0 | 0 | — |
| `:save:test` | 27 | 468 | 468 | 0 | 0 | 0 | — |
| `:hls:test` | 1 | 40 | 40 | 0 | 0 | 0 | — |
| `:library:test` | 26 | 305 | 305 | 0 | 0 | 0 | — |
| `:recording:test` | 6 | 127 | 127 | 0 | 0 | 0 | — |
| `:ui-theme:test` | 3 | 20 | 20 | 0 | 0 | 0 | — |
| `:app:testDebugUnitTest` | 534 | 5,231 | 5,231 | 0 | 0 | 0 | 含 `SystemBrowserChallengeNavigationTest` (7/7)、`BlacklistAndMode2ControllerTest` (4/4)、`DiscoveryBlacklistAndSiteModeContractTest`、全部浏览器/发现/主题/扫描契约测试 |
| **合计** | **703** | **7,488** | **7,486** | **0** | **0** | **2** | **0 failures / 0 errors** |

---

## 4. OPPO A72 5G（`U4999DLBNRR89DOR`）真机 E2E 验收记录

- **安装与启动**：`adb -s U4999DLBNRR89DOR install -r .../app-debug.apk` 返回 `Success`；应用（`versionName=0.9.0-ui-dev`、`versionCode=42`）冷启及存储读写全程正常。
- **稳定性与默认设置复原**：
  - 全程实机操作后检查 `adb logcat -d -b crash` 返回 `NO_CRASH_OR_ANR`、`logcat` 致命异常/ANR 过滤返回 `NO_MAIN_FATAL_OR_ANR`。
  - `run-as com.easysavevideo.app ls -la no_backup/technical_errors/` 仅存在前一日旧日志 `2026-11-23 19:05 20781.log`，**本次 Phase 2.5 真机验收零崩溃、零 ANR、零新增错误日志**。
  - 验收收尾已将测试开启的 `third_party_cookies` 恢复为默认 `false`（`browser_settings_v1.xml` 实测确认 `<boolean name="third_party_cookies" value="false" />`、`restore_tabs="true"`）。

| 场景编号 | 对应需求 & 真机实测过程与观察事实 | 截屏证据 | 结论 |
| :---: | :--- | :--- | :---: |
| **(a)** | **待验证卡片去按钮 + 点击整卡直开**：实网搜索 `ocean` 返回 `已核验来源结果 (20)` \| `待验证网页 (80)`；切入 `待验证网页` 后校验 UI Automator 树彻底无 `打开候选原网页` / `Open candidate page` 按钮；直接点击 `www.bilibili.com` 待验证卡片信息区域即跳转内置浏览器打开 `https://m.bilibili.com/video/av113402621988594?site=OVERSEAS&lang=zh-Hans` 并触发视频元素嗅探 | `p25_01_pending_no_button.png`<br>`p25_02_pending_card_opened_browser.png` | **PASS** |
| **(b)** | **长按拉黑弹窗 + 实时移除 + 黑名单管理**：(1) 长按已核验结果卡片 `Quiet Ocean 4344 240410 40` 弹出 `将该网站加入黑名单？`（确认将 `archive.org` 加入），点击 `加入黑名单` 后 `已核验来源结果 (20)` 立即降为 `(0)`；(2) 长按待验证卡片 `www.bilibili.com` 确认将 `bilibili.com` 加入后 `待验证网页 (80)` 立即降至 `(60)` 且不再显示；(3) 进入 `发现选项 -> 网站黑名单`（`已屏蔽 2 个`）可见 `archive.org` 与 `bilibili.com`，点击单项 `移除` 变为 `已屏蔽 1 个`、再执行清除恢复为 `已屏蔽 0 个 / 暂无已屏蔽的网站。` | `p25_03_blacklist_confirm_dialog.png`<br>`p25_04_blacklist_removed_from_results.png`<br>`p25_05_blacklist_options_manage.png` | **PASS** |
| **(c)** | **Cloudflare 人机验证同窗兼容 + 第三方 Cookie 提示条**：通过 `adb reverse tcp:18081 tcp:18081` 访问本地模拟挑战页 `/cf_challenge`（返回 `HTTP 403` + `CF-Mitigated: challenge` + `<script src="https://challenges.cloudflare.com/turnstile/v0/api.js">` + `sessionStorage.setItem('cf_token','turnstile-session-ok')`）：(1) 403 挑战页完整渲染未报错，`acceptThirdPartyCookies=false` 时自动弹出 `此页面的人机验证可能需要开启第三方 Cookie。` 与 `开启第三方 Cookie 并刷新` 提示条；(2) 一键开启后提示条消失且 `browser_settings_v1.xml` 写入 `third_party_cookies=true`；(3) 点击 `Verify you are human` 触发同窗 JS 跳转 `/cf_verify?__cf_chl_tk=turnstile-session-ok` 写入 `Set-Cookie: cf_clearance=verified_ok_123` 并 `302` 跳至 `/cf_target`，页面成功展示 `Challenge Passed - Target Video`、`Cookie: cf_clearance=verified_ok_123`、`Referer: http://127.0.0.1:18081/cf_challenge`、`SessionStorage: turnstile-session-ok` 与 `<video>`（`0:08` 亮起 `发现视频元素`），无循环重弹；点击浏览器 `重新加载` 仍携带持久化 `cf_clearance` 停留目标页 | `p25_06_cf_challenge_cookie_banner.png`<br>`p25_07_cf_target_unlocked.png` | **PASS** |
| **(d)** | **模式 2 站内+友链流式扫描、隐藏源隔离与点击嗅探**：通过 `adb reverse` 部署主站 `127.0.0.1:18081`（含 `/robots.txt` Allow、`<form action="/search">`、2 个主站 `<video>` 页及 `友情链接` 指向 `http://localhost:18082/`）与外站 `localhost:18082`（含 JS 延时注入 `<video>` 的 `/play/partner-aurora`）。在 `模式 2：站内搜视频` 开启 `爬取友情链接` 并扫描 `http://127.0.0.1:18081/`：(1) 流式产出 `扫描完成（共找到 3 个视频）`（`5 / 24 页`），展示 `主站直出`（`已核验`）与 `来自友情链接：127.0.0.1`（`需进页嗅探`）卡片；(2) 点击友链卡片直接跳转内置浏览器打开 `http://localhost:18082/play/partner-aurora` 并实时嗅探亮起 `发现视频元素`；(3) 长按模式 2 卡片同样弹出 `将该网站加入黑名单？`（`127.0.0.1`）；(4) 打开 `设置 -> 发现与显示 -> 搜索来源`（`来源管理`），仅显示 `Wikimedia Commons` 与 `SearXNG 实例 (1 / 16)`，隐藏源（`esv_hidden_site_sources_v1.xml`）彻底不可见 | `p25_08_mode2_site_and_friend_links.png`<br>`p25_09_mode2_friend_card_browser_sniff.png`<br>`p25_11_provider_mgmt_hidden_isolated.png` | **PASS** |
| **(e)** | **模式 2 关键词搜索（`<form>` + 过滤）**：在模式 2 下方搜索框输入 `nebula` 点击 `搜站内`，服务端日志确认按首页 `<form>` 发起 `GET /search?q=nebula` 并解析 `/watch/nebula-special`，UI 展示 `扫描完成（共找到 1 个视频）`（`Nebula Deep Space 4K` · `已核验` · `主站直出` · `关键词命中`），不匹配视频（`Ocean Coral`、`Mountain Sunset`、`Partner Aurora`）严格过滤不显示 | `p25_10_mode2_keyword_search.png` | **PASS** |

### 真机截图归档清单

所有截图保存于 `/Users/lzfm/.gemini/antigravity/brain/353fc09e-d9b4-4c89-abbf-442dacfc468d/scratch/`：
1. `p25_01_pending_no_button.png` — 待验证网页卡片底部已去掉“打开候选原网页”按钮（仅保留验证/评估）
2. `p25_02_pending_card_opened_browser.png` — 点击待验证卡片主体直接跳转内置浏览器加载目标网页
3. `p25_03_blacklist_confirm_dialog.png` — 长按发现卡片弹出“将该网站加入黑名单？”确认弹窗
4. `p25_04_blacklist_removed_from_results.png` — 确认加入黑名单后该域名结果立即从列表消失（`20 -> 0`）
5. `p25_05_blacklist_options_manage.png` — 发现选项“网站黑名单”管理区查看已屏蔽域与移除/清空操作
6. `p25_06_cf_challenge_cookie_banner.png` — 403 `cf-mitigated: challenge` 挑战页完整渲染与第三方 Cookie 一键开启提示条
7. `p25_07_cf_target_unlocked.png` — 同窗点击人机验证后保留 `sessionStorage`、`Referer` 与 `cf_clearance` 成功进入视频页并感知 `<video>`
8. `p25_08_mode2_site_and_friend_links.png` — 模式 2 站内及友情链接视频流式展示（`主站直出` + `来自友情链接` + `需进页嗅探`）
9. `p25_09_mode2_friend_card_browser_sniff.png` — 点击模式 2 友链卡片直开内置浏览器完成动态视频嗅探
10. `p25_10_mode2_keyword_search.png` — 模式 2 关键词搜索命中 `<form>` 视频结果并排除无关条目
11. `p25_11_provider_mgmt_hidden_isolated.png` — 用户“来源管理”界面彻底隔离，不可见模式 2 隐藏站点源
