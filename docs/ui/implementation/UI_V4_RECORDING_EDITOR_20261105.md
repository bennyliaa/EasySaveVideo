# UI-E V4：录制与编辑视觉对齐（2026-11-05）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V4 行；PPT 15–17。

## 改动

| PPT | 内容 | 位置 |
|---|---|---|
| 15 | 录制准备页：返回改为紧凑文字按钮；隐私与范围说明保持可见，长的限制说明收进“录制说明与限制”；录制方式改为可选芯片；音频改为单选（内部音频 / 无声音），并说明麦克风关闭、不会替代内部音频；开始按钮前新增“系统授权前请了解”卡片，在应用内先说明 Android 截屏授权框（每次重新授权、可选整屏或单个应用、只捕获可见内容），再由原有按钮弹出系统授权框 | `recording/RecordingScreen.kt`、`recording/ui/RecordingV4Parts.kt` |
| 16 | 有效录制时长大字显示，值来自会话状态（`effectiveDurationUs`），未确认首帧时显示原有“等待确认”文案；片段条：已关闭片段 + 录制中的当前片段（= 会话报告的有效总时长 − 已关闭片段之和，不外推）；用于高级（分段）录制卡片和录制会话卡片 | `RecordingEffectiveDuration`、`RecordingSegmentStrip`、`RecordingSegmentsCard.kt` |
| 17 | 平板编辑器三区：左侧上为预览、下为片段列表，右侧为检查器；启用条件改为预览列 ≥ 480dp 且检查器 360dp（随字号放大），平板去掉侧边导航后的约 1000dp 内容区即可启用 | `editor/ui/EditorPanelPolicy.kt`、`EditorScreen.kt` |

底部录制面板（`RecordingSessionControls`）、FLAG_SECURE、权限与依赖均未改。

## V3 附注

- 任务页三个入口改为 FlowRow 换行，不再被挤出屏幕。
- “已保存媒体与额外副本”默认折叠，入口与“能力与限制”同一行；有待处理通知时自动展开。
- 配置变化（任何页面）后标记一次，下次进入浏览页时重新打开当前普通地址（同一守卫，不检查不保存）。

## 验证（2026-11-05）

- `:app:compileReleaseKotlin :app:testDebugUnitTest`（离线、strict、单 worker）：4987 个测试，失败 90 个，与 Windows 基线 90 个完全一致，新增失败 0。
- `:app:assembleDebug` 通过；debug versionCode 为 **22**（不是计划里的 20）：为对照录制页行为，曾在同一模拟器覆盖安装 V1 之前的基线 af7aee7（versionCode 21），覆盖安装要求版本号递增。基线 worktree 已删除。
- emulator-5556 覆盖安装（同签名，保留数据）：
  - F1：测试 MP4 → 保存视频 → 开始直接下载 → 任务完成 967 KiB → 预览已验证成片“播放中” → 媒体库 `MP4 · 00:00:10 · 967.8 KiB`。
  - 基础录制（Debug 模拟权益、无声音）：准备页“系统授权前请了解”卡片 → 系统授权框 → 开始 → 通过系统通知“停止并保存” → “录制已保存” → 任务完成（16.6 MiB）。
- 截图：`test-workspace/ui-v1/v4/`。

## 已知情况（非本批引入）

- 录制进行中，录制页对 adb 点击无响应、截屏为 0 字节；基线 af7aee7 表现相同（截屏保护见 DEVICE_ACCEPTANCE 观察 3），因此录制中画面（有效时长、片段条）没有设备截图，只有 JVM/源码验证。
- 录制通知约每 250 ms 刷新一次，通知栏按钮偶尔需要重点。前台服务未改动。
- 平板三区编辑器只有策略单测（1000dp 启用、800dp 不启用），未做设备截图：上次 `wm size` 调整导致 SystemUI ANR。
- 预览页文案在英文环境显示中文，属既有问题。
