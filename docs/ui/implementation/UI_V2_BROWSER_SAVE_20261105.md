# UI-E V2：浏览与保存视觉对齐（2026-11-05）

依据：`docs/manager/UI_DEVELOPMENT_PLAN_20261104.md` V2 行；PPT 9–11、26。

## 改动

| PPT | 内容 | 位置 |
|---|---|---|
| 9 | 紧凑浏览器栏：后退、（宽屏）前进、地址栏（链接/无痕图标）、刷新或停止（编辑时为“前往”）、标签数按钮、菜单按钮；加载时显示线性进度。原来的标题、无痕按钮、Discover/浏览器选项/任务/媒体库/More 行全部收进内嵌菜单（不弹窗口，无痕模式下不会产生新 Popup） | `ui/BrowserScreen.kt` |
| 9 | 菜单项：手动检查、收藏本页、收藏、历史、（手机）前进、发现、任务、媒体库、浏览器选项、进入/返回无痕、结束无痕会话；无痕未就绪原因显示在菜单下 | 同上 |
| 9/11 | 标签条：宽屏常显，手机由标签数按钮展开 | 同上 |
| 9 | 底部操作条：“保存视频”（沿用 `browserInspectEnabled` 与 `rootActionAllowed`，仍由用户触发检查）+ “录制选项”（仍仅在检测到视频元素时出现，只做导航）；检测提示放在操作条上方 | 同上 |
| 10 | 保存选择弹层：每个候选一张卡片（图标、编号标签、来源/分辨率/时长、“大小未知”、免费 / Save Pro 标记、原有方法按钮与门控文案）；“保存到”说明（开始后由现有目的地选择器选择）；“保存方式”三行（① 直接下载 免费、② 流媒体保存 Save Pro、③ 录制保存 Save Pro；每行显示当前可用/方法已关闭/需要权益）；③ 只打开现有录制流程，不从这里启动 | `save/SaveTaskScreen.kt`（`SaveSelectionPanel`、`SaveTierBadge`） |
| 11 | 平板：网页与保存侧栏并排（同一 `SaveSelectionPanel`、同一选择状态） | 既有 `inspectorPanel` 移动内容，未改 |
| 26 | 失败指引改为带标题的停止卡片：存储空间不足 / 内容受保护 / 内部音频不可用 / 需要重启应用（RESTART_REQUIRED）/ 连接被拦截（POLICY_BLOCKED 映射）/ 保存已停止；正文与按钮沿用原有 advice 与“回到浏览器”命令，不自动重试、不切换方式 | `save/SaveFailureGuidanceUi.kt`（`saveFailureIssueTitle`） |
| V1 遗留 | 发现选项面板：常用项（显示策略、每页数量、来源与时长草稿、安全搜索、应用/放弃）在前；排序、列数、强度、电源、已应用摘要、来源能力、来源管理、本地历史收进“显示高级选项”；应用草稿查找成功后自动关闭（V1 已实现） | `ui/DiscoveryScreen.kt` |

新增资源 `values*/browser_v2.xml`（中英成对 26 条）；新增原创图标 more/reload/close/download。未加依赖；Vault、签名、TLS、权限未改；无新增日志。

## 验证

- `:app:compileDebugKotlin :app:compileReleaseKotlin :app:testDebugUnitTest`：4977 项，90 项失败 = Windows 基线，新增 0。两个源码契约测试的 `EsvText(pageSaveCandidateLabel(...))` 精确断言放宽为调用前缀（标签多了 style/modifier 参数，意图不变）。
- emulator-5556，Debug versionCode 17，同签名覆盖安装：截图 `D:\CodexProjects\EasySaveVideo test-workspace\ui-v1\v2\`（P09 手机浏览器/菜单，P10 保存弹层，P11 平板浏览 + 保存侧栏）。
- F1：公开测试 MP4 → 保存视频 → 开始直接下载 → 完成并验证（967 KiB · 640×360 · 10 秒）→ 预览播放中 → 媒体库出现条目。

## 未完成 / 已知差异

- PPT 26 三种异常卡片未在设备上触发截图（需要真实满盘、DRM 页面或录制音频失败）；只验证了编译与资源。
- 保存弹层未做 PPT 中的缩略图与清晰度单选（现有检测不提供候选缩略图/大小；HLS 清晰度仍在原有 HLS 选择对话框中）。
- 手机浏览页仍有外壳顶栏（品牌 + 齿轮）+ 浏览器栏两行。
- 预览页在英文界面下仍为中文（V7）。

## 第 1 轮验收修复（2026-11-05，3ae0d48 有条件通过后）

- **P1-1 返回浏览**：任务页“返回浏览”原来调用 `backTo()`（popBackStack），但切到任务根目的地时浏览器辅助路由已被丢弃，所以落回发现页。现在 `browsingReturnTarget(openTabs)`：只要有打开的标签就导航到浏览器，否则回发现。配置变化本身保存的是 `activeDestination.route`（含 browser），设备上在浏览页切平板尺寸再切回均停留在浏览器标签。测试：`BrowsingReturnTargetTest`。
- **P1-2 PPT 26 卡片可见**：卡片外框抽成 `SaveStopCard(advice, actions)`；Debug 源集 `SaveStopCardPreview` 在开发者工具对话框中渲染存储空间不足、内容受保护、内部音频不可用、需要重启应用四张卡（真实文案、无操作、不创建任务/错误/提示）；Release 源集为空实现、无字符串。
- **P2-3**：检测提示改为“点击‘保存视频’后才分析是否支持保存”（中英）。
- **P2-4**：保存面板两段说明收成一行 + “了解更多 / 收起”。
- **P2-5**：手机浏览页不再显示外壳品牌行，设置并入浏览器菜单（`PAGE_HOSTED_SETTINGS` = 发现、浏览器）；手机地址栏去掉前置图标，标签数改为 48dp 图标按钮，地址栏更宽。
- **P2-6**：标签数无障碍文字改为 plurals（`browser_v2_tabs`）。
- **P2-7**：平板发现空状态：页脚“当前来源暂无更多”只在有结果时显示（空状态正文已说明原因）；空状态图标缩小、两个按钮并为一行，小贴士在首屏完整可见。

验证：app 单元测试 4979 项，90 项失败 = Windows 基线，新增 0；Release 编译通过。emulator-5556 versionCode 18：F1（保存 → 验证 967 KiB → 预览播放 → 媒体库）、返回浏览、配置变化均通过。截图 `test-workspace\ui-v1\v2r\`。
