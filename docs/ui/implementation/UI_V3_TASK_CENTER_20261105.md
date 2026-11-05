# UI-E V3：任务中心视觉对齐（2026-11-05）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V3 行；PPT 12–14。

## 改动

| PPT | 内容 | 位置 |
|---|---|---|
| 12 | 顶部精简：标题 + 一行紧凑入口（返回浏览 / 打开媒体库 / 录制），免费与限制说明收进“能力与限制”展开 | `save/SaveTaskScreen.kt` |
| 12 | “进行中 / 已结束”分页签，计数来自任务仓库记录；首次进入时有进行中的任务就默认显示进行中 | 同上 |
| 12 | 任务卡片：方法图标与名称、仓库状态、任务号；已完成卡片显示仓库验证证据（大小 · 分辨率 · 时长 · 音轨）；进度只在仓库同时给出 offset 与 total 时显示百分比和字节，运行中但未知时显示不确定进度条，不估算百分比 | `save/TaskCenterParts.kt`（`TaskListCard`、`TaskProgressBlock`） |
| 13 | 手机：点卡片进入详情页（“全部任务”返回，系统返回键同样返回列表）；详情显示 下载 → 验证视频 → 加入媒体库 三阶段，每阶段状态来自 `TaskState` + `SavePhase` + 是否已有准备好的输出；只有 SUCCEEDED 才会把“加入媒体库”标为已完成 | `save/TaskStagePresentation.kt`（`taskStages`）、`TaskStageList` |
| 14 | 平板：左侧列表、右侧详情（同一个 `SaveTaskDetail`）；恢复工单归在“发现未完成的任务”标题下，操作不变 | `SaveTaskScreen.kt` |
| — | 失败卡片沿用 V2 的 `SaveStopCard`（经 `SaveFailureGuidance`） | 未改 |

所有点击仍通过 `CapturedPrivateActions.run`（契约测试从 10 处更新为 12 处 onClick + 1 处 onSelect，计数必须全部受控）。

## V2 遗留修复

- **尺寸变化后网页内容丢失**：Activity 因配置变化重建时 WebView 会随之重建。`onSaveInstanceState` 只在 `isChangingConfigurations && activeDestination == BROWSER` 时记录一次性标记；重建后的浏览页在最新一次组合的 `rootActionAllowed()` 通过后，对当前普通标签调用一次 `browser.reload()`（与“打开或重试地址”相同）。无痕标签、空地址或已有 WebView 时不操作；不会检查或开始保存。测试：`BrowserConfigurationResumeContractTest`。
- **返回浏览后“录制选项”消失**：视频检测每次重新显示都会重置为未知，并消耗该文档的检测预算（每个文档 2 次），保存流程中反复隐藏/显示后预算用尽。现在同一文档视图（owner、epoch、navigation 相同）已经送达的 PRESENT 结果会在回到该视图时直接沿用，不再发起新的检测；迟到回调仍作废，新导航仍需重新检测。测试：`BrowserVideoPresenceControllerTest.returningToTheSameObservedDocumentKeepsPresentWithoutANewEvaluation`。

## 验证

- `:app:compileReleaseKotlin :app:testDebugUnitTest`：4987 项，90 项失败 = Windows 基线，新增 0。新增 `TaskStagePresentationTest`（仅 SUCCEEDED 全部完成、阶段跟随 SavePhase、等待/失败/取消停在当前阶段、进度仅在两值齐全时已知）。
- emulator-5556，Debug versionCode 19：截图 `D:\CodexProjects\EasySaveVideo test-workspace\ui-v1\v3\`。F1：保存 → 完成并验证（967 KiB · 640×360 · 10 秒）→ 预览播放中 → 媒体库条目。返回浏览后“录制选项”可见；在浏览页切换窗口尺寸后网页自动重新打开。

## 未完成 / 已知差异

- 进行中任务的截图未取到：测试 MP4 约 1 秒内完成；进度条与不确定进度只经单元测试与代码审阅验证。
- 卡片没有缩略图（任务记录不含预览图）；没有 PPT 中的下载速度与剩余时间（仓库未提供）。
- 手机进入任务页时若上次选中过任务，会直接显示该任务详情（选择状态按原设计保存）。
- “已保存媒体与额外副本”历史区块仍在任务页头部，较长。
