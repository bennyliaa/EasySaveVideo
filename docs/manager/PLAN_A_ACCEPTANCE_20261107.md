# 方案 A 验收记录：保存传输不使用进程级 Cookie

## 结论：通过（c040a47、c04bccc，versionCode 34）

- 设计：`docs/manager/DESIGN_SAVE_TRANSPORT_NO_GLOBAL_COOKIES_20261104.md`
- coder 报告：
  - 共 5065 个测试，失败 90 个，与基线逐个一致，新增 0；
  - 两次构建的 verifyRuntimeAdmission 都通过，95 项准入，没有新增依赖；
  - 使用已准入的 OkHttp 4.12.0；
  - 不改 TLS 信任和证书设置，不改签名，不加权限，不加日志，Vault 保持停用。
- 设备：emulator-5556，截图在 `D:\CodexProjects\EasySaveVideo test-workspace\planA-20261107\`（A01–A04）。

| 项目 | 结果 | 说明 |
|---|---|---|
| 复现原故障前提 | 通过 | 先打开 Mux HLS 页面，MediaHTTPService 安装了全局 CookieManager（A01） |
| 同一进程内直接下载 | 通过 | 任务 9515cee1 完成：967 KiB、640×360、10 秒，可以预览播放（A02、A03）。上次同样场景失败（任务 cb85ad85，POLICY_BLOCKED） |
| 同一进程内 HLS 检查 | 网络层通过 | 不再出现 POLICY_BLOCKED；检查停在现有兼容范围（只支持 AVC Baseline 加 AAC-LC），所以**没有完成 HLS 保存的设备验证**，HLS 只有 JVM 测试证据（A04） |
| 不带 Cookie | 通过 | 单测和真实 OkHttp 本机服务器测试都验证：全局 Cookie 不会被带上，Set-Cookie 不会写入全局存储，不跟随重定向，显式租约是唯一的 Cookie 来源 |
| 安全检查不放宽 | 通过 | 源码契约测试：main 里没有允许回环或私网的旁路，没有明文、JavaNetCookieJar、日志拦截器或 EventListener；DNS 对每个地址调用 requirePublic；TLS 用 PublicPeerTlsSocketFactory 加系统信任 |
| 日志 | 通过 | 经理核对：logcat 中没有测试主机名，crash buffer 中没有 FATAL；OkHttp 内部可能打出 URL 的日志路径逐条说明了不会触发的原因 |

待办：
- 需要一个经批准的、在兼容范围内（AVC Baseline 加 AAC-LC）的自有静态 HLS 测试样本，才能做 HLS 保存的设备验证（差距核查 §4.C 第 2 项）。

结论：通过。下一项：B2，WebM 音频（Opus 转 AAC）与输出验证（差距核查 §4.B）。
