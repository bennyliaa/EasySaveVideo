# UI-E V5：媒体库与私密（2026-11-06）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V5 行；PPT 18–20。

## 改动

| PPT | 内容 | 位置 |
|---|---|---|
| 18 | 媒体库页头：标题 + 搜索 / 选择 / 更多（排序、倒序、网格与列表、新建文件夹、刷新、加载缩略图、私密保险箱）；“视频 / 文件夹”两个标签；视频页顶部横向文件夹条，下方网格（缩略图、时长角标、名称、大小与日期）；长按或“选择”进入多选，卡片右上角勾选；多选时底部操作栏“已选择 N 个视频”：移动、分享、导出、删除、更多（全选本页、清除、详情、重命名、退出） | `library/LibraryScreen.kt`、`library/LibraryV5Parts.kt` |
| 18 | 批量删除：对当前页的精确快照做一次明确确认（列出每个名称），再逐项走现有的单项确认删除接口；每项单独报告结果（已删除 / 待清理 / 已变化未删除 / 已不可用 / 无法确认 / 未开始）；待清理项沿用现有清理轮询，不提前宣称完成 | `library/LibraryBatchDelete.kt`、`AndroidLibraryRuntime.requestDeleteBatch / confirmDeleteBatch` |
| 20 | 详情（手机为对话框，平板为右侧面板）：预览区（点击播放）、名称 + 重命名、文件信息；“管理”：重命名、移动到文件夹、移入私密空间（Vault 停用时置灰并注明暂未开放）、编辑视频；“导出与分享”：导出到相册 / 保存到文件 / 系统分享，下方固定提示“导出会另建普通副本，原视频保留不变”；删除放在最后 | `LibraryScreen.kt DetailContent` |
| 20 | 导出：详情里的三个入口只打开导出确认框并预选目标，确认框说明该目标的风险后才“确认导出”，也可“选择其他方式”；导出仍由原有 `AndroidExportRuntime` 完成，媒体库原件不动 | `library/LibraryExportDialog.kt`、`MainActivity.kt` |
| 19 | 保险箱锁定画面（只做视觉，manager 决定方案 B）：预览只在 debug 源集，入口在“发现 → 开发者工具 → 保险箱锁定画面预览”；release 只有空桩，不编译画面和字符串，也不显示入口。画面不接收任何参数和媒体数据，被锁内容用中性占位；两个解锁按钮置灰，并写明“保险箱尚未开放，没有加密保护”（中英各一份，debug 资源）。release 媒体库保留原来置灰的“Vault unavailable”。`AndroidVaultRuntimeEntry.ENABLED` 仍为 `false`，真实 Vault 代码未改动 | `src/debug/.../library/VaultLockedPreview.kt`、`src/release/.../VaultLockedPreview.kt` |

英文界面残留中文：媒体库页面、详情、导出确认框、改名与删除对话框的文案全部改为 `values/` 与 `values-zh-rCN/` 成对资源（`library_v5.xml`）。媒体库运行时提示（保存、移动、删除、错误等）改为 `RuntimeMessageCopy` 有限键，按应用语言渲染（`runtime_messages.xml`），中文文案与原来一致。

## V4 附注

- 分段录制的成片在媒体库的名称由 `Edit <id>` 改为与基础录制一致的 `Video <id>`：只有当编辑请求的所有来源都是录制片段时才这样命名，普通编辑导出仍为 `Edit <id>`（`editOutputNamePrefix`）。
- 录制结束后，录制页先显示最终状态卡片（分段：“已验证并保存到媒体库”；基础录制：任务成功 / 失败 / 取消），录制方式选择收起，点“开始新的录制”才回到选模式（`recordingOutcomeIsFinal`）。

## 验证（2026-11-06）

- `:app:compileReleaseKotlin :app:testDebugUnitTest`（离线、strict、单 worker）：5016 个测试，失败 90 个，与 Windows 基线 90 个逐个一致，新增失败 0。新增 `LibraryV5ContractTest`（批量删除逐项结果、命名前缀、录制最终状态、导出确认、保险箱静态画面、资源成对与无硬编码中文）与 `LibraryRuntimeTest` 两条批量删除流程。
- `:app:assembleDebug`，debug versionCode **26**；emulator-5556 覆盖安装（同签名，保留数据）。
- 设备：新建文件夹、文件夹标签、多选 2 个 → 批量移动到文件夹（逐项“已移动”）、详情 → 导出到相册（确认框 → 导出完成，相册副本 28,831,276 字节，媒体库原件仍在且大小不变）、批量删除确认框（取消不删除；再对本轮新建的 2 个视频确认删除，逐项“已删除”）、保险箱锁定画面、最近任务缩略图、手机浅色 / 深色、平板（`wm size 2160x1600`、density 280，测完已 reset）。
- 回归：F1 直接下载完成（967 KiB）、预览“播放中”；基础录制（Debug 模拟权益、无声音）保存并发布。
- 截图：`test-workspace/ui-v5/`。

## 已知情况

- 分段录制在本轮设备上合成失败两次（会话 3 次尝试，均为 `INVALID_REQUEST`）：jdb 定位在 `EditPlanner.plan` 第 25 行，请求的片段结束时间大于探测到的片段文件时长。属于录制片段时长与文件时长的对齐问题，在 V5 改动范围之外（命名只在发布时生效）；失败时片段保留、提示正确，没有假成功。因此“分段成片命名为 Video”与“分段成功后先显示最终状态”只有单测，未能在设备上看到成功的分段成片。
- 导出运行时（`AndroidExportRuntime`）自身的结果提示与预览页仍是中文，属于 V7 范围。
- 最近任务里显示的是锁定预览画面本身：只有中性占位，没有标题或缩略图。普通媒体库页面本来就不加 FLAG_SECURE，未改动。
- 在最近任务界面里按返回键时出现过一次系统 ANR（“Application does not have a focused window”，输入分发超时）；当时主线程空闲在消息循环里，没有被阻塞，重新打开应用后一切正常。属于这台 2 GB 模拟器在应用切换时的焦点问题。
- 已有媒体库条目的名称不迁移（之前的分段成片仍叫 `Edit <id>`）。

## 未改动

领域行为、发现调度与后台停止、零 Provider、已看历史、FLAG_SECURE、签名、权限、TLS、依赖均未改；Vault 仍停用。日志未新增任何字段。
