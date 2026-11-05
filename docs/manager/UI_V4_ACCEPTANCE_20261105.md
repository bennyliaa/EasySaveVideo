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
