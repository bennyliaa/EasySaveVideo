# UI-E V1：外壳与发现页视觉对齐（2026-11-04）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V1 批次；效果图 PPT 第 1、4–8、25、28、34 页（第 34 页校正规则优先）。

## 范围与实现

| PPT 页 | 内容 | 实现位置 |
|---|---|---|
| 6 / 34 | 品牌标识：统一 ESV 波浪标识候选（原创矢量，SkinKit accent 着色），不使用概念图的播放三角 | `ui/EsvGlyphs.kt`（`EsvGlyphs.brand`、`EsvBrandMark`） |
| 6 / 28 / 34 | 外壳顶部栏：品牌（非发现页）+ 设置图标入口；四项底部导航带原创图标（发现/任务/录制/媒体库）；宽窗口侧边导航，顶部为品牌标识，设置仍在顶部栏 | `ui/shell/EsvAppShell.kt` |
| 6 | 新标签页：品牌头、“输入网址”地址栏（链接图标、打开箭头）、独立“搜索视频”输入框与按钮、提示语；历史/收藏/无痕快捷入口；最近本地搜索列表与清除 | `ui/DiscoveryScreen.kt`、`ui/DiscoveryVisualParts.kt`、`ui/DiscoveryRecentQueries.kt` |
| 7 | 两列视频卡片：缩略图（Crop、圆角）、右下角时长角标（未知时长明确显示“未知”）、来源、标题、简介；次要操作“来源与许可/打开网页”为紧凑文字按钮，仍在主点击区之外 | `ui/DiscoveryScreen.kt` |
| 7 | 数字分页：上一页 / 已物化页码（含省略号）/ 下一页；未知总量不显示假尾页；手机 3 槽、宽窗口 7 槽 | `discoveryPageWindow`、`DiscoveryPagerRow`、`AndroidDiscoveryController.showMaterializedPage` |
| 7 | 手机结果页筛选芯片：“来源：…”“策略名”，点击打开现有发现选项弹层 | `DiscoveryFilterChipRow` |
| 8 / 28 | 平板筛选侧栏：四种策略单选、来源单选（全部/各来源，改动后“应用并查找”）、每页数量、全部发现选项入口、点击卡片打开原网页说明；宽度不足（非 split）时收起，仅保留芯片 | `DiscoveryScreen.kt` 中 `filterSidebar` |
| 34 | 四策略准确名称：优先显示新视频 / 隐藏已看过的视频 / 隐藏所有已展示过的视频 / 显示全部视频（英文同步） | `values*/discovery_copy.xml` `discovery_copy_74..77` |
| 25 | 无结果/来源结束：品牌标识、原因、现有恢复按钮、“输入网址浏览”，以及“更换来源”“调整筛选”和三条小贴士 | `DiscoveryEmptyNextSteps`、`DISCOVERY_EMPTY_RESULT_STATES` |
| — | Debug 评估面板与 Commons 诊断面板收进默认收起的“开发者工具”入口；Release 源集为空实现、无字符串 | `src/debug/.../DeveloperToolsEntry.kt`、`src/release/.../DeveloperToolsEntry.kt`、`src/debug/res/values*/developer_tools.xml` |

技术状态文字（轮次状态、Commons 说明、来源准入、验证摘要）移入结果页“状态详情”折叠区；搜索中、草稿未应用、校验错误、演示、安全搜索、保存/录制占用、容量、打开失败、需显式搜索等真实状态提示保持直接可见。

## 真实/模拟接入

| 动作 | 状态 | 说明 |
|---|---|---|
| 输入网址打开 | REAL | 原有 `DiscoveryAddressInput` 门禁与 `openOrdinaryAddress` 不变 |
| 搜索视频 | REAL | 原有 `submitFilterDraft`；成功提交后记入最近本地搜索 |
| 最近本地搜索 | REAL（仅进程内存） | 不持久化、不记日志、不上传；点击只填入关键词，需再点搜索；清除不影响 Seen History、媒体或浏览历史 |
| 历史/收藏快捷入口 | REAL | 进入浏览器并一次性请求打开现有历史/收藏面板，走与面板按钮相同的门禁；门禁不满足时只停在浏览器 |
| 无痕快捷入口 | REAL | 进入浏览器，并在 `privateEntryAvailable` 与 `privateModeActionAllowed()` 均满足时调用现有 `enterPrivateMode()`；否则停在浏览器显示现有状态 |
| 数字页码 | REAL | 相邻页走原 `movePage(±1)`；跳到非相邻页只允许已物化页，取消在途下一页需求，不新建需求 |
| 筛选侧栏/芯片 | REAL | 复用同一草稿 claim、`SettingsEdit.DiscoveryRepeat`、`DiscoveryPagePresetStep` |

领域行为、发现调度/后台停止、零 Provider 可用、Seen History 语义均未改变。未新增依赖；图标为应用自有矢量，未引入 material-icons-extended。

## 已知差异（相对 PPT）

- 海景插画、设备边框、宣传文字未实现（PPT 2/29 与第 34 页：页面装饰需归档可分发资产与许可）；空状态用品牌波浪标识代替灯塔插画。
- 手机结果页未做 PPT 中的“返回”箭头；顶部仍有地址栏（“地址栏常驻”约束），视觉上比 PPT 多一行。
- 最近本地搜索仅进程内存，未显示 PPT 中的时间（今天 10:24）；持久化需另行设计（隐私清理、无痕隔离）。
- 卡片仍保留许可摘要与“来源与许可/打开网页”两个文字按钮（Commons 许可信息必须可达）。
- “每页显示”为 ±10 步进按钮，不是下拉框。
- 分页下方保留“第 N 页 · 已加载 M 页”与“重试 / 补充”。
- 平板网格列数跟随现有“列数”设置（默认 2），PPT 8 示例为 3 列；未改默认值。
- 搜索框内“清除”仍是公共 `InputClearButton`（填充按钮，契约测试固定），比 PPT 的 × 图标重。
- 历史/收藏面板内部文案在中文界面仍为英文（既有问题，归 V7 语言收口）。

## 附带修复

- 演示数据页 revision 为 0，进入缩略图视口会触发 `DiscoveryThumbnailSession.updatePage` 的 `require(pageRevision > 0)` 导致崩溃（改动前即存在，模拟器自查时复现）。演示本来不取缩略图（控制器 `allowed` 已要求 `!demo`），发现页的 `thumbnailVisible` 增加 `!state.demo`，不再上报演示页视口。领域层断言未改。
- Debug 输出 versionCode 13→14（emulator-5556 递增安装）。

## 自测

截图：`D:\CodexProjects\EasySaveVideo test-workspace\ui-v1\`（emulator-5556，API31，Debug versionCode 14）

| 文件 | PPT | 条件 |
|---|---|---|
| P06_newtab_compact_light_en / _dark_zh | 6 | 手机新标签页 |
| P06_newtab_expanded_light_zh | 6/28 | 平板（wm size 2560x1600, 320dpi，已复原）侧边导航 |
| P06_quick_history / _bookmarks / _incognito_compact_dark_zh | 6 | 快捷入口：历史、收藏面板打开；无痕在该 WebView 不支持隔离，请求被门禁拒绝并显示现有说明 |
| P07_results_compact_light_en / _zh_DEMO | 7 | 手机结果（演示数据，非真实搜索） |
| P08_discovery_expanded_light / _dark_zh_DEMO | 8 | 平板网格 + 筛选侧栏 |
| P23_settings_expanded_dark_zh、P34_settings_topbar_light_en | 34 | 设置顶部入口 |

未截：PPT 25 空状态（需真实来源耗尽或无结果）、200% 字号、TalkBack、低高度窗口；真实来源搜索与真实缩略图未在本批运行。

## 验收修复（2026-11-05，PM 复验 0616be3 不通过后）

- **P0 真实结果崩溃/循环崩溃**：根因是 `ResultPool` 首次物化的页 revision 为 0（`PoolState.viewRevision` 初值），而 `DiscoveryThumbnailBinding.of` 与 `DiscoveryThumbnailSession.updatePage` 要求 `> 0`；V1 让缩略图视口在真实结果上可见后触发。根修：两处契约改为 `>= 0`（0 为合法初始视图 revision）。防护：`AndroidDiscoveryController.updateThumbnailViewport` 先经 `DiscoveryThumbnailViewportPolicy.acceptable` 预检（revision ≥ 0、≤100 条、ID 不重复），不满足即收起视口，不再在主线程抛出。新 JVM 测试：`DiscoveryThumbnailSessionTest.realPoolPagesAtInitialRevisionZeroAreAcceptedForEveryNumberedPage`（真实池页 0..2 逐页投递）、`DiscoveryThumbnailViewportPolicyTest`（新搜索首页、数字分页各页、revise 后、检查点编解码恢复后的页、违规输入撤回、控制器先检查后调用）。emulator-5556 覆盖安装 versionCode 15 后从崩溃状态冷启动恢复，真实 Commons 结果与缩略图正常显示，切页与再次冷启动无崩溃。
- **P1-1**：安全搜索导致无查询时，空状态直接给出“关闭安全搜索…”（走现有确认对话框，只改草稿），确认后出现“应用并查找”。
- **P1-2**：无结果且无已物化页时隐藏分页条与“重试/补充”；空状态改为紧凑布局，原因与下一步按钮在首屏。
- **P1-3**：选项面板“应用草稿查找”被接受后自动关闭面板。
- **P1-4**：`InputClearButton` 改为标准 TextButton（保留可见本地化文字、48dp、语义标签），不再压住输入框边框；来源芯片默认显示“全部来源”，芯片行横向滚动、不截断。
- **P1-5**：底部导航每项是 `clickable/focusable` 的合并节点（发现项 `selected=true`），uiautomator 中标签子节点 `[0,0][0,0]` 是其按 app 区域高度 2072（`dumpsys window displays: app=1080x2072`）裁剪所致，桌面启动器节点同样止于 2072；未改语义。TalkBack 实机聚焦仍待 PM 验收。
- **P2**：开发者工具入口移到发现页底部（页脚），展开内容在对话框中。
