# UI V4 验收记录（录制与编辑，PPT 15–17）

## 第 1 轮：不通过（df4be37）

- 设备：emulator-5556（DeviceA12，API31，1080×2340），已安装 versionCode 22，签名不变，数据保留。
- 截图与证据：`D:\CodexProjects\EasySaveVideo test-workspace\ui-v4-acceptance\`
- 录制中 `adb screencap` 为 0 字节，改用模拟器宿主截图 `adb emu screenrecord screenshot <无空格目录>`。

| 项目 | 结果 | 说明 |
|---|---|---|
| 录制准备与授权说明 | 通过 | 授权说明卡、录制模式、声音来源、“Before Android asks”卡片显示正常（A02–A05） |
| 底部按钮与导航栏 | 通过 | “Request system recording consent”没被遮挡；录制中面板在导航栏下方 |
| 基础录制保存 | **不通过（B1）** | 无声音录制约 10 分钟后停止，显示“could not be saved”，任务 39dc1f96 停在 Waiting for you。MPEG4Writer 报 track not started，编码器没收到帧 |
| 录制中和结束后的交互 | **不通过（B1）** | 应用收不到点击（返回键可用），重启后才恢复。录制中卡顿帧 99%，save-control 与 destination-copy 之间有锁竞争 |
| 通知“停止并保存” | 有问题 | 需要点第 2 次才生效 |
| 有效时长与片段条 | 未验证 | 录制失败，无法观察 |
| 平板裁切编辑器三栏 | **不通过（B2）** | 详情页显示“Editing storage is unavailable”（INIT stage=EDIT_STAGING_CANONICAL kind=IO），进不了编辑器 |
| 录制任务步骤名 | 有问题 | 录制任务显示“Download / Paused, needs attention” |
| V3 附注 1 任务页标题按钮 | 通过 | 换行后都能看到（A16） |
| V3 附注 2 已保存媒体区块 | 通过 | 收成一行链接（A16） |
| V3 附注 3 改屏幕尺寸后返回浏览器 | 未验证 | 留到下一轮平板测试 |
| 崩溃 | 通过 | crash buffer 中没有 FATAL |

结论：不通过。B1、B2 已交 coder 修复，要求交付 V4.1（versionCode 23）。

## 第 2 轮：有条件通过（15eb206，V4.1）

- 设备：emulator-5556，已安装 versionCode 23，数据保留。截图在 `D:\CodexProjects\EasySaveVideo test-workspace\ui-v41-acceptance\`。

| 项目 | 结果 | 说明 |
|---|---|---|
| B1 录制可见、可点 | 通过 | 录制中截图正常（B01）；录制中切到任务页、任务详情都正常（B02、B03） |
| 有效时长 | 通过 | 录制页实时计时，相隔约 8 秒从 00:01:36 走到 00:01:44（B05、B06） |
| 应用内停止并保存 | 通过 | 点一次就生效，显示“Recording saved”。任务完成：24.3 MiB、113 秒、876×1898，有效时长 00:01:53（B08） |
| 录制任务步骤名 | 通过 | 显示 Record screen / Verify video / Add to library |
| 录制结束后的交互 | 通过 | 关闭面板、切换标签都正常 |
| B2 编辑器进入（手机） | 通过 | 单栏：预览、片段顺序、编辑和删除（C01） |
| 平板编辑器（2560×1600、320dpi） | 通过 | 左侧是只读预览和片段顺序，右侧是“编辑片段 1”检查器（C02）。顶部说明文字的最后一行被下方卡片遮住，留待 V7 处理 |
| V3 附注 3 | 通过 | 平板尺寸下停在任务页，改回手机尺寸后点“返回浏览”，原网页恢复（D03） |
| 片段条（高级分段录制） | **未通过（B3）** | 高级比例区域录制：区域 1080×1356 确认后，一请求授权就弹出“普通媒体保存位置未就绪”（E02）。基础录制在同一台设备上能正常保存 |
| 录制页会话卡片 | 有问题 | 保存成功后仍显示“Capture ended; saving is unconfirmed”（E00），原有问题 |
| 中英混排 | 留待 V7 | 录制和编辑页有“实际编码画布”“有效录制时长”“片段顺序”“编辑片段”“Library record时长”等中文文案 |
| 崩溃 | 通过 | crash buffer 中没有 FATAL；wm 已恢复 |

结论：有条件通过。基础录制和编辑器已经可用；片段条要等 B3 修好、在设备上验证后，V4 才能关闭。B3 和“保存未确认”卡片交 V4.2 处理。
