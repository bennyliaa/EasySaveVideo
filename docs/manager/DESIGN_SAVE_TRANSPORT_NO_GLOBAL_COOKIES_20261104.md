# 设计：保存传输不受进程级 CookieHandler 影响（方案 A）

日期 2026-11-04。前置：[设备验收 §2.1 根因](DEVICE_ACCEPTANCE_20261102.md)。方案 C（准确提示 + 重启指引）先行落地。

## 问题

WebView 经系统 `MediaPlayer` 播放 HLS 时，`MediaHTTPService` 在 ESV 进程内安装 `java.net.CookieManager`。Android `HttpURLConnection` 在请求时会读取并写入这个全局 handler，因此保存链路对它失败关闭（5 处检查：`SystemHttpsConnectionFactory.kt:33`、`SystemHttpsDirectTransfer.kt:65/109`、`SystemHttpsHlsFetcher.kt:136/178`），导致此后同进程所有 Direct/HLS 保存失败，直到重启。

## 目标与不变量

- 全局 handler 存在与否，保存请求都**不读取、不写入**任何隐式 Cookie；Cookie 只来自显式租约（`RequestContextLeaseStore`）。
- 保留：仅 HTTPS、公网对端检查（DNS 结果与实际 TCP 对端均校验）、系统信任与主机名校验、网络绑定（Wi-Fi only 等）、不自动跟随重定向、无代理、无缓存、无认证器、取消/超时/资源释放语义。
- 不新增依赖：使用已准入运行时的 OkHttp 4.12.0（`app/build.gradle.kts` 已声明，95 项准入内）。

## 方案

在连接工厂层替换底层传输，下载器与其脚本化测试不变：

1. `OkHttpsURLConnection : HttpsURLConnection`（新增，`save/network/`）：把下载器实际使用的 API（`requestMethod`、`setRequestProperty`、超时、`instanceFollowRedirects`、`useCaches`、`responseCode`、`headerFields`/`getHeaderField`、`inputStream`、`contentLengthLong`、`disconnect`）映射到一次 OkHttp `Call`；`disconnect()` → `call.cancel()` 并关闭响应体。
2. 每个连接使用从共享基础 client 派生的 `OkHttpClient`：`cookieJar(NO_COOKIES)`、`cache(null)`、`followRedirects(false)`、`followSslRedirects(false)`、`retryOnConnectionFailure(false)`、`proxy(Proxy.NO_PROXY)`、`authenticator(NONE)`、`protocols([HTTP_1_1])`、空闲连接池为 0；`dns` = `network.resolve` + `HttpsRequestPolicy.requirePublic`；`socketFactory` = 由 `network.createSocket()` 生成；`sslSocketFactory` = 现有 `PublicPeerTlsSocketFactory`（再次校验实际对端）+ 系统 `X509TrustManager`。
3. `SystemHttpsConnectionFactory.open` 返回该适配器；5 处全局 CookieHandler 检查改为只拦截“仍使用平台 URLConnection 的路径”（届时为零），并保留对未知连接类型的失败关闭。
4. 方案 C 的提示在 A 落地后不再触发，但保留作为防御。

## 验证

- JVM：适配器单测（状态码/头/流/取消/超时/重定向不跟随/无 Cookie 头）；在测试中安装全局 `CookieManager` 并预置 Cookie，断言请求不带 Cookie、响应的 Set-Cookie 不写入全局 store；现有 Direct/HLS 脚本化测试全部保持。
- 回归：完整离线严格基线（7122 / 229 已知失败 ID 不变 + 新增用例）。
- 设备：同进程“先 HLS 页面、再 Direct 与 HLS 保存”均成功；Wi-Fi only 网络绑定仍生效。

## 风险

- `HttpsURLConnection` 子类需实现若干与 TLS 会话相关的方法（证书、密码套件），只读返回或失败关闭。
- OkHttp 的超时与现有 `HlsTransferGuard` 看门狗需对齐：看门狗仍以 `disconnect()` 中止，映射为 `call.cancel()`。
