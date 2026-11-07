# UI-E V6：设置与权益（2026-11-06）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V6 行；PPT 21–24；manager 批复的方案及其 3 点调整。

## 改动

| PPT | 内容 | 位置 |
|---|---|---|
| 21 | 设置页由 11 个平铺分类改为 9 个分组行，每行包含图标、标题、一行说明和右箭头。顺序：发现与显示、浏览器与网页（manager 要求单独一行，放在发现之后）、保存设置、录制与编辑、私密空间、隐私与诊断、功能权益、外观与语言、关于与许可。每组里显示的都是原有分类的控件，配置仍通过 `onChange` / `SettingsEdit` 写入。原有 11 个分类的 key 不变 | `ui/shell/SettingsNavigation.kt SettingsGroup`、`EsvSettingsScreen.kt` |
| 21 | “私密空间”显示保险箱自动锁定（Vault 停用期间选项置灰）。“隐私与诊断”分别清理历史、缓存、发现历史和来源进度，并写明“错误日志默认不上传，本版本没有上传通道”。“录制与编辑”写明“录制质量与格式设置：本版本不可用” | `MainActivity.kt privacy = { section -> … }`（`PrivacySection`） |
| 22 | 来源管理页新增“检查更新”“更新全部”两个按钮，都置灰，并注明“不可用：本版本不联网检查或下载来源更新”；写明“单个来源不可用，不影响其他来源、输入网址或普通保存”。原有的启停、版本与恢复、隔离记录不变 | `ui/ProviderManagementScreen.kt` |
| 23 | 平板宽度足够时显示三栏：分组 \| 详情 \| 发现侧栏。侧栏放来源详情和“搜索来源”入口、“清理发现历史或来源进度”入口（跳到隐私与诊断，仍要确认）、“清理不会删除视频文件”、“没有可用来源时仍可输入网址” | `EsvSettingsScreen.kt DiscoverySidePanel` |
| 24 | 功能权益：免费能力卡片（浏览器、①直接下载、媒体库、私密保险箱“永久免费 · 暂未开放”），以及 3 个付费模块卡片。卡片内容按代码里的 `PlannedEntitlementModule` / `FeatureGate` 映射显示。“恢复购买”置灰，注明“本构建未配置商店”；“未来总包 · 规划中”只是文字；不显示价格 | `ui/shell/EntitlementSettingsDetail.kt` |
| 24 | 状态文字：release 只会显示“状态未知”或“不可用”。debug 用模拟权益时显示模拟结果，并带“Debug 模拟：”前缀 | `entitlementCardStatus` |
| — | 关于与许可：显示版本号（`BuildConfig.VERSION_NAME`）。许可页除了 `third-party-notices.txt`，也列出 `skinkit-1.0.0-license.txt`：通知文件只引用了这份 SkinKit 条款，没有包含它的正文。任何一份读取失败时整页显示不可用，不会只显示一部分 | `licenses/ThirdPartyNotices.kt BUNDLED_NOTICE_ASSETS` |
| — | 录制授权按钮置灰时，在按钮下方写明当前缺少的条件：没有选声音来源 / 没有确认区域 / 缺少权益或资源未就绪 | `recording/RecordingScreen.kt recordingStartBlockers` |

## 与 PPT 不一致的地方（按代码显示，待 manager 决定）

- **高级录制**：PPT 24 写成一项。代码里分成“暂停、继续与分段录制”（`SEGMENT_RECORDING`）和“区域录制”（`REGION_RECORDING`）两项，都属于 Video Tools Pro，另外都需要 Save Pro 的录制保存权益（`RECORD_SAVE`）。页面上保留了原有说明“高级录制还需要 Save Pro 的录制权益”。
- **私密保险箱**：PPT 写成免费可用。代码里 `VAULT` 不需要任何权益（免费），但本构建 Vault 停用，所以显示“永久免费 · 暂未开放”。
- **其余各项**（Provider Plus = 搜索来源增强；Save Pro = 流媒体保存、录制保存；Video Tools Pro = 裁剪、拼接、压缩）与 PPT 一致，压缩在代码里也是付费项（`VIDEO_COMPRESS`）。

## 保留片段提示（manager 附带要求）

先在 emulator-5556 上确认：有 6 组保留片段时，基础模式选好声音来源后授权按钮可用；高级模式也没有出现“恢复检查未完成”，按钮只等区域确认。**保留片段从来不会让按钮置灰**。按钮置灰的真实原因是：

- 没有选声音来源；
- 权益缺失：Debug 模拟权益重装后会重置；
- 高级模式没有确认区域。

所以没有写“先处理 N 组保留片段”，因为这句话会误导用户。改为在按钮下方逐条写明实际原因。录制卡片里原有的“共有 N 组待查看的私有片段”和“下一组保留片段”按钮保持不变。

## 验证（2026-11-06）

- `:app:compileReleaseKotlin :app:testDebugUnitTest`（离线、strict、单 worker）：5024 个测试，失败 90 个，与 Windows 基线 90 个逐个一致，新增失败 0。新增 `SettingsV6ContractTest`，覆盖：
  - 分组顺序，以及每个分类只出现一次；
  - release 状态只会是“未知”或“不可用”，debug 状态带“Debug”前缀；
  - “恢复购买”“检查更新”“更新全部”都置灰；
  - release 源集里没有购买或模拟权益；
  - 模块内容与 `FeatureGate` 一致，免费项不需要权益；
  - assets 里的每份 `.txt` 声明都被列出；
  - 录制置灰原因不包含保留片段；
  - 资源中英成对。
- debug versionCode **28**；emulator-5556 覆盖安装（同签名，保留数据）。
- 截图：`test-workspace/ui-v6/`。
  - 手机浅色：分组、发现、来源管理、私密空间、隐私与诊断、权益、恢复购买、Debug 模拟已满足、关于；
  - 手机深色：分组、权益；
  - 平板三栏：`wm size 2160x1600`、density 280，测完已 reset；
  - 录制置灰原因；
  - F1、基础录制。
- 回归：F1 直接下载完成（967 KiB），预览“播放中”；基础录制（Debug 模拟权益、无声音）保存并发布，任务完成（5.2 MiB）。
- 许可页的 SkinKit 段落位于约 21,000 行通知的末尾，设备上没有滚到底截图。是否列出由单测保证，并按代码核对过。

## 未改动

没有接真实支付或商店；release 权益来源保持现状；模拟权益和开发面板仍只在 debug。没有新增依赖、权限或日志字段；签名、TLS 未改；Vault 仍停用。
