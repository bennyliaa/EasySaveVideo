# B2 WebM 音频：“资源释放未确认”修复方案（2026-11-10）

状态：**经理已于 2026-11-10 批复接受（见第 7 节）。本文写成时只读分析，未改任何代码，未跑 Gradle，未启动模拟器。**

依据：
- ESV 源码（main，`ef5324a`）：`TransformerNativeFactories.kt`、`TransformerSession.kt`、`TransformerSessionExecution.kt`、`TransformerEngine.kt`、`TransformerSourceObserver.kt`、`OwnedDirectTranscodeAttempt.kt`、`WebmDirectCandidatePolicy.kt`、`NormalizationAttemptOwner.kt`、`AndroidSaveStorage.kt`。
- 已准入的 Media3 Transformer 1.11.1：本机没有源码包，用 `javap -p -c` 只读反汇编 Gradle 缓存里的 `media3-transformer-1.11.1-runtime.jar`（未复制、未改动、未引入任何东西）。下文凡写“字节码确定”的，都是从这里读到的调用顺序。
- 第四轮报告：`D:\CodexProjects\EasySaveVideo test-workspace\b2-opus-20261107\round4\report-short_audio_600ms.txt`、`report-nonaligned_1007ms.txt`、`report-synthetic.txt`。

## 0. 结论摘要

1. **“64×64 低于编码器最小尺寸”这个推测，现有证据不支持它是直接原因。** 视频编码器不是“创建失败”，而是“从未被请求创建”：Media3 在第一帧解码画面走完 GL 处理、得出输出尺寸之后才创建 H.264 编码器；这次运行在那之前就结束了。如果是尺寸被拒，ESV 工厂会记下 `CODEC_CREATE_FAILED|VIDEO_ENCODER`，报告里没有这条。
2. **CANCELLED 既不是停滞超时，也不是截止时间**（这两种在诊断里会显示成别的名字，见 1.3）。它只可能来自“取消令牌被取消”或“某个线程带着中断标志跑到了 ESV 的检查点”。测试工具从不取消令牌，所以更可能是后者，而且很可能是**运行已经在结束过程中产生的次生结果，掩盖了真正的第一原因**。真正的第一原因目前不知道。
3. **AAC 编码器没释放，漏在 Media3 一侧，ESV 这侧没有补位。** Media3 1.11.1 只释放“已登记进导出器列表”的编码器；AAC 编码器在登记完成之前就已经创建，中间有三个窗口会让它成为孤儿（见 2.2）。ESV 的工厂包装只负责计数，自己不持有“可以主动释放”的权力，所以孤儿编码器永远等不到释放，`finish()` 等满 10 秒后正确地返回“未确认”。
4. 修复建议：**(b) 为主**（ESV 对自己登记的编解码器做确定性补释放，只有真的释放成功才确认），**(a) 作为独立的预检加固**（它不能修好这次的问题，但能把“设备不支持的尺寸”挡在 Transformer 之前），再加 **(c1) 第一原因不被拆除阶段的中断覆盖** 和 **(c2) 补两个诊断点**，否则下一次窗口仍然看不到真正的第一原因。

## 1. 64×64 为什么没有创建 H.264 编码器

### 1.1 编码器在哪一步、按什么条件创建（确定）

ESV 一侧：
- 输出规格由 `WebmDirectCandidatePolicy.selectVideo` 直接取源视频的宽高（`WebmDirectCandidatePolicy.kt:71-76`），不缩放。允许范围只有“2..1920、偶数、像素数 ≤ 1920×1080”（同文件 38-42、50-51 行；`TransformerRunSpec.kt:20-21` 的 `TransformerOutputSpec` 也是同样下限 2）。**ESV 没有任何地方查询设备编码器支持的尺寸。** 64×64 因此被准入。
- `OwnedDirectTranscodeAttempt.runOwnedDirect`（139 行起）：探测 → 选候选 → 建 `TransformerSession`（停滞 60 秒、释放等待 10 秒、最多 4 个编解码器）→ `engine.executeOwnedDirect`。
- `TransformerEngine.executeOwnedDirect`（53 行起）把同一个 `TransformerNativeFactories` 同时交给资源加载器（解码器工厂）和 `Transformer.Builder.setEncoderFactory`（编码器工厂）。
- `TransformerNativeFactories.tracked`（65 行起）是四类编解码器的唯一创建入口：每次创建成功记 `CODEC_CREATED`，创建抛异常记 `CODEC_CREATE_FAILED`。

Media3 一侧（字节码确定）：
- **音频编码器是“急创建”**：`AudioSampleExporter` 的构造函数里直接调用 `EncoderFactory.createForAudioEncoding`。构造函数由 `SequenceAssetLoaderListener.onOutputFormat → createDecodedSampleExporter` 触发，也就是音频解码器给出第一个输出格式的时候。
- **视频编码器是“懒创建”**：`VideoSampleExporter` 的构造函数只创建 `VideoEncoderWrapper`，不创建编码器。真正的 `EncoderFactory.createForVideoEncoding` 在 `VideoEncoderWrapper.getSurfaceInfo(宽, 高)` 里才调用，而这个方法要等视频处理链报告输出尺寸时才会被调用，即**至少有一帧解码画面走完 GL 处理之后**。

第四轮两个出问题的样本，事件完全一样：

```
TRANSFORMER_SESSION_STARTED|64x64
CODEC_CREATED|AUDIO_DECODER|c2.android.opus.decoder
CODEC_CREATED|VIDEO_DECODER|c2.goldfish.vp8.decoder
CODEC_CREATED|AUDIO_ENCODER|c2.android.aac.encoder
CODEC_RELEASED|AUDIO_DECODER|c2.android.opus.decoder
CODEC_RELEASED|VIDEO_DECODER|c2.goldfish.vp8.decoder
WORKER_FINISH_NOT_RELEASED|SaveFailure:CANCELLED
TRANSFORMER_FAILED|SaveFailure:CANCELLED
TRANSFORMER_RELEASE_UNCONFIRMED
```

由此确定：
- 没有 `CODEC_CREATED|VIDEO_ENCODER`，也没有 `CODEC_CREATE_FAILED|VIDEO_ENCODER`。所以 ESV 工厂的 `createForVideoEncoding` **一次都没被调用**。运行在第一帧画面到达编码器之前就结束了。
- 没有 `WORKER_CLEANUP_FAILED`，说明 `closeFailed` 一直是 false：没有任何一次释放抛异常，GL 也没有报失败。

### 1.2 最小尺寸限制可能来自哪里

确定的部分：
- Media3 `DefaultEncoderFactory.createForVideoEncoding` 会调用 `EncoderUtil.getSupportedResolution(编码器信息, MIME, 宽, 高)`（字节码确定）。ESV 把回退全部关掉了（`setEnableFallback(false)`、`setEnableFormatFallback(false)`，`TransformerNativeFactories.kt:37-38`），所以尺寸不被支持时这里会抛“编码格式不支持”，不会悄悄换一个尺寸。
- 这个限制的数据来源是平台的 `MediaCodecInfo.VideoCapabilities`（支持的宽、高范围和对齐）。

推测的部分（都没有验证）：
- 模拟器上 H.264 编码器的最小宽高是多少。常见的软件编码器下限有 16、32、96、128 几种，不同镜像不一样。
- 64×64 是否真的低于它。**即使低于，这次运行也没走到那一步**，所以它最多是“修好当前问题之后会遇到的下一个问题”，不是这次的原因。

### 1.3 CANCELLED 可能来自哪个停止原因

确定的部分（全部来自 ESV 代码）：
- **不是停滞超时。** 停滞由 `TransformerSession.checkpoint`（`TransformerSession.kt:134-136`）抛 `TransformerStopped(DEADLINE_EXCEEDED)`。诊断的 `failureName` 对它只会输出类名 `TransformerStopped`，不会输出 `SaveFailure:CANCELLED`。
- **不是截止时间。** 截止时间由 `context.stopReason` 给出 `DEADLINE_EXCEEDED`，经 `checkNormalizationOperation`（`AndroidSaveStorage.kt:650-658`）变成 `SaveFailure(DEADLINE_EXCEEDED)`，名字也不同。测试工具给的截止时间是 120 秒。
- `SaveFailure(CANCELLED)` 在这条路径上只有一个出处：`checkNormalizationOperation`。它有两个触发条件：
  1. 当前线程带有中断标志（651 行）；
  2. `context.stopReason` 返回 CANCELLED，也就是取消令牌被取消。
- 测试工具（`OpusTechnicalValidation.kt:139`）新建了一个 `CancellationSource`，全程没有调用取消。
- `session.checkpoint()` 先调用方检查点（会走到上面的 `checkNormalizationOperation`），后才看会话自己的状态。所以**任何带中断标志的线程**只要进了 ESV 的包装（工厂 `tracked`、`requireEntered`、观察器 `active()`、输入读取 `operation()`），抛出来的都是 `SaveFailure(CANCELLED)`。
- 输入读取 `operation()`（`OwnedDirectTranscodeAttempt.kt:967` 起）在读失败且是 IO 异常时会再查一次停止状态，并把结果记成“第一原因”（`firstOriginalFailure`）。之后 `completeDirectNativeFailure`（325 行）选择最终原因的顺序是：已定的最终原因 → 第一原因 → Media3 报的错误码。**也就是说，一旦某个被中断的读取先把 CANCELLED 记成第一原因，Media3 随后报上来的真实错误码就被它盖住了。**

推测的部分：
- 最可能的情况：运行因为别的原因（未知）先进入结束流程，Media3 在拆除资源加载器时中断了加载线程（Media3 的加载器取消时会中断线程，这是它的已知行为，本次未在字节码里逐行核对），被中断的线程进到 ESV 检查点，产生了 CANCELLED。CANCELLED 是**次生**的。
- 反面证据：样本只有几十 KB，加载应该在毫秒级就结束，结束后线程空闲，中断不一定能落在一次读取上。所以“加载线程被中断”这条具体链路不确定，也可能是别的被中断的 Media3 线程进了 ESV 包装。
- 运行到底持续了多久，报告里没有记。这个时长能直接区分“立即失败”和“卡住后被结束”，下一次窗口要记（见第 4 节）。
- logcat 里有一行 `CCodecConfig: config failed => CORRUPTED`，出现在两个出问题的样本里，合成样本里没有。它属于哪个编解码器、是否有害，都不知道。

## 2. 取消之后已创建的 AAC 编码器为什么没有释放

### 2.1 两侧各自负责什么（确定）

ESV 工厂包装（`TransformerNativeFactories.tracked`）：
- 创建成功：`codecsCreated + 1`，把原始编解码器放进 `session.retainedObjects`（只为保持引用，不用于释放），返回一个包装对象给 Media3。
- 包装对象的 `release()`：检查 GL 释放顺序 → 调原始 `release()` → 成功才 `codecsReleased + 1`。
- **包装自己从不主动调用 `release()`**，唯一例外是包装过程（观察器装饰）失败、对象还没交给 Media3 的时候（117-122 行）。对象一旦交给 Media3，释放就完全指望 Media3 来调。

ESV 会话（`TransformerSession.finish`，195 行起）：
- 发取消（`transformer.cancel()`），然后在 10 秒内轮询 `nativeReleaseConfirmed()`，其中一条是 `codecsCreated == codecsReleased`。
- 等不到就返回 false → 运行器把围栏标成“未确认”→ 预留保持“未释放”→ 存储关闭时报 `RESOURCE_RELEASE_UNCONFIRMED`。**这一步的行为是对的**：AAC 编码器确实还活着。

Media3（字节码确定）：
- 结束流程 `TransformerInternal.endInternal` 逐个释放 `sampleExporters` 列表里的导出器（每个都包在 try/catch 里，一个失败不影响下一个），再释放资源加载器，再释放混流器，最后通知监听器。`AudioSampleExporter.release()` 会调 `encoder.release()`。
- **`sampleExporters` 列表是异步登记的**：`onOutputFormat` 先构造导出器并放进输入跟踪器，再取输入、注册监听，最后在“这个轨道类型的所有输入都已关联”时才发一条“登记导出器”的内部消息；内部线程处理这条消息时才把导出器加进列表。
- 内部消息处理函数开头有一条规则：**已经进入释放状态后，除“结束”以外的消息一律丢弃。**

### 2.2 漏在哪一侧

漏在 Media3 一侧。AAC 编码器在“创建”和“进入 `sampleExporters` 列表”之间有三个窗口，任何一个出事，`endInternal` 都看不到它，它就没人释放：

- **窗口一**：`AudioSampleExporter` 构造函数在创建编码器之后还要做几件事（读编码器输入格式、重置并重新注册音频图输入、读编码器配置格式、通知回退监听器）。构造函数里没有任何异常处理。这些步骤里任何一步抛异常，导出器对象不存在，编码器成为孤儿。其中“读编码器输入格式”会进入 ESV 观察器包装（`TransformerSourceObserver.kt:194-198`，里面有 `active()` 检查点和 PCM 格式校验），所以 ESV 自己的检查点也可能是触发点。
- **窗口二**：构造成功，但 `onOutputFormat` 后续步骤（取输入等）抛异常，“登记”消息没发出去。
- **窗口三**：“登记”消息发出去了，但内部线程先处理了“结束”，之后这条消息被丢弃。

这次是哪个窗口：**不知道**。三个窗口和观察到的事件顺序都对得上。

ESV 这侧的不足：把“释放”完全托付给 Media3，对 Media3 丢下的孤儿没有补位手段。只计数、不兜底。

## 3. 修复选项

### (a) 预检阶段用 MediaCodecList 查 H.264 编码器支持的尺寸

- 做法：在 `WebmDirectCandidatePolicy` 选出候选之后、建会话之前，查询设备的 H.264 编码器是否支持“宽×高、帧率、码率”。不支持就失败关闭，返回“不在兼容范围内”（现有的 `UNSUPPORTED_MEDIA`），不进入 Transformer，不占原生资源。
- 改动范围：新增一个小的只读查询对象（app 层；`CodecProfileSelector.kt` 里已经有同类的 `MediaCodecList` 用法可参照）；`OwnedDirectTranscodeAttempt.runOwnedDirect` 在 155 行之后加一次调用；候选策略本身保持纯函数不变。不新增依赖、权限、存储或日志字段。
- 风险：
  - **它修不好这次的问题**（这次根本没走到创建视频编码器）。单做 (a) 可能让 64×64 样本“看起来好了”，实际是被提前拒掉，真正的泄漏路径还在。
  - 预检查到的编码器要和 Media3 实际选的一致。Media3 关掉回退后选的是 `EncoderUtil.getSupportedEncoders` 里的第一个可用编码器；预检的选择规则要写成同一口径，否则会出现“预检通过、创建仍被拒”。这种不一致不会造成错误结果（创建时仍会失败关闭），只是预检白做。
  - 查询本身是只读的系统调用，不创建编解码器实例。
- 测试办法：
  - JVM 单测：把“能力查询”做成接口，用假实现覆盖“支持 / 宽不支持 / 高不支持 / 没有 H.264 编码器 / 查询抛异常”，断言不支持时在建会话之前返回 `UNSUPPORTED_MEDIA`、预留正常释放、没有任何 `CODEC_CREATED`。
  - 源码约束测试：预检调用位于 `CANDIDATE_ADMITTED` 之后、`TransformerSession(` 之前。
  - 设备：见第 4 节第 1、3 项。

### (b) 对 ESV 工厂登记的编解码器做确定性补释放（推荐，主修复）

- 做法：
  1. `tracked()` 把自己创建的包装对象登记到会话的一张小表里（数量上限就是现有的 `maxCodecs`）。
  2. `TransformerSession.finish()` 的等待结束后，如果只差“编解码器计数不相等”，并且**下面的前置条件全部成立**，就对表里还没释放的包装对象逐个调用它自己的 `release()`：
     - `transformer.cancel()` 已经返回成功（`cancelReturned` 为 true）。Media3 的 `cancel()` 会等内部线程结束，返回之后不会再有 Media3 线程碰这些编解码器；
     - 所有登记的原生线程都已结束、所有执行器都已终止（现有条件）；
     - `closeFailed` 为 false；
     - GL 释放顺序允许（包装的 `release()` 里本来就有这条检查，不满足会拒绝并标记失败）。
  3. 补释放走的是**同一个包装的 `release()`**：原始释放真的返回了才 `codecsReleased + 1`；抛异常就 `closeFailed = true`。然后再判一次 `nativeReleaseConfirmed()`。
  4. 任何前置条件不满足、或者补释放抛异常：结果仍然是“未确认”，和现在一样。**不存在把预留直接标成已释放的路径。**
- **地基的依据（经理批复第 4 项要求补充，javap 所见）**：
  - `androidx.media3.transformer.TransformerInternal.cancel()`：在 `releaseLock` 内先看 `released`；**如果已经是 true 就直接返回，不等待**；否则向内部线程发“结束”消息（`what=4`），然后 `canceledConditionVariable.blockUninterruptible()` 阻塞。
  - `TransformerInternal.endInternal(int, ExportException)`：依次释放 `sampleExporters`、`sequenceAssetLoaders`、`muxerWrapper`，然后向 `internalHandler` 投递让 `internalHandlerThread` 退出的任务，之后才 `canceledConditionVariable.open()`。
  - `TransformerInternal` 构造函数：把 `internalHandlerThread.getLooper()` 传给 `SequenceAssetLoader` 的构造函数，也就是 ESV 的 `AssetLoader.Factory` 收到的那个 `looper`。ESV 在创建加载器时把 `looper.thread` 记进 `session.nativeThreads`（`TransformerEngine.kt:111`），在 `prepareSource` 里把播放线程也记进去（98 行）。
  - `AudioSampleExporter` 的构造在资源加载器的回调线程上（由 `onOutputFormat` 调用），取数据和编码在内部线程上（`drainExportersInternal`）。视频编码器同理，另外只多一个 ESV 自己拥有的 GL 执行器。
  - 结论：**“`cancel()` 返回”单独不够**。如果是出错引起的结束，`released` 已经是 true，`cancel()` 会立刻返回，而 `endInternal` 可能还在内部线程上跑。真正可靠的条件是**内部线程和播放线程都已经结束**（`nativeThreads` 里没有活着的线程）加上 **ESV 的执行器全部终止**。这两条现有的 `nativeReleaseConfirmed()` 里已经有，补释放必须同时要求它们，并且要求至少登记过一个原生线程（创建过编解码器却没有登记线程，视为状态不明，不补释放）。`cancel()` 已返回作为另一个必要条件保留。
  - 不采用“只对从未登记进导出器的孤儿补释放”的退路：ESV 无法从外部判断某个编码器是否登记进了 Media3 的导出器列表；而“相关线程全部结束”这个条件对登记过和没登记过的都成立。
- 改动范围：`TransformerNativeFactories.kt`（登记）、`TransformerSession.kt`（表、`finish()` 里的补释放）。两个调用方（编辑器 AVC/AAC 和 Direct VP8/Opus）共用这套机制，都会受益，也都要回归。`TransformerSessionExecution.kt`、存储层、预留和围栏的判定逻辑都不改。
- 风险：
  - **并发**：如果 Media3 还有线程在用这个编码器，补释放会和它竞争。靠第 2 步的前置条件挡住；前置条件不满足就不补释放。这是本方案最需要审的一点。
  - **重复释放**：包装里已有 `released` 标志，Media3 已经释放过的不会再放一次。但现在这个标志是“读了再写”，补释放和 Media3 的释放若同时发生会有竞争；需要改成原子的“只允许一次”。这是对包装的一处小改动。
  - **释放卡住**：原始 `release()` 可能阻塞。补释放在工作线程上做，外层仍有现成的 10 秒等待和“超时即未确认”的兜底（`stoppedTransformerOutcome`），最坏结果和今天一样。
  - **观察器包装**：音频编码器外面还套了观察器的装饰层，但补释放针对的是里面这层 `tracked` 对象，不经过装饰层，不会改动观察器的状态；这次运行本来就是失败的，观察结果不会被使用。
- 测试办法：
  - JVM 单测（用假的 `Codec` 和现有的假会话手法）：
    - 孤儿编码器 + 前置条件齐全 → 被释放一次，结果“已确认”；
    - 孤儿编码器 + `cancel` 未返回 → 不补释放，结果“未确认”；
    - 补释放抛异常 → `closeFailed`，结果“未确认”；
    - Media3 已释放 → 不重复释放；
    - 两个线程同时调包装的 `release()` → 原始释放只发生一次；
    - 成功路径（没有孤儿）行为与现在逐项相同。
  - `TransformerDiagnosticsNeutralityTest` 现有六个场景继续通过。
  - 设备：见第 4 节第 2 项，两个样本应从“释放未确认”变成“已确认 + 明确的失败原因”。

### (c) 其他建议

**(c1) 第一原因不被拆除阶段的中断覆盖（建议和 (b) 一起做）**
- 问题：见 1.3 末尾，拆除阶段产生的 CANCELLED 可以盖住 Media3 报的真实错误码，用户看到的是“已取消”，实际是别的失败。
- 做法：会话已经开始结束（已发取消或已放弃）之后，输入读取路径不再把“线程被中断”记成第一原因。只改“记不记”，不改检查点本身照常抛异常。
- 改动范围：`OwnedDirectTranscodeAttempt.kt` 的 `captureInputOperationFailure` 和 `rememberOriginalFailure` 一带。
- 风险：这是失败原因的选择顺序，属于行为变更，会影响用户看到的错误提示；真正由用户发起的取消必须仍然显示为“已取消”（用户取消走的是取消令牌，不受影响，要用测试钉住）。**需要经理单独批准。**
- 测试：JVM 单测覆盖“用户取消 → CANCELLED”“Media3 报错后拆除阶段中断 → 保留 Media3 的错误”“截止时间 → DEADLINE_EXCEEDED”。

**(c2) 补两个调试诊断点（建议先做，否则下次窗口仍然看不到第一原因）**
- 做法：在现有的调试专用事件里加：
  - Media3 监听器 `onError` 收到的错误码名（现在这个码在 `completeDirectNativeFailure` 里可能被覆盖，报告里看不到）；
  - 第一原因被记下时的类别（输入 / 输出 / 检查点）和当时所在线程的角色名（固定枚举，不是线程名字符串）；
  - 会话从开始到结束的毫秒数。
- 这些仍然只是调试版内存里的有界枚举和数字，正式版不产生，不含地址、标题、文件名或异常消息。但它们是**新的诊断事件**，规则是“不新增日志字段”，所以**需要经理明确批准**后才加。
- 测试：沿用 `TransformerDiagnosticsNeutralityTest` 的中立性和有界性断言。

**(c3) 给预检加一个保守的最小尺寸下限（不建议单独做）**
- 例如直接拒绝小于 96×96 的源。实现最简单，但会把真实设备上本来能转的小视频也拒掉，而且没有依据。(a) 做了之后不需要它。

### 建议的顺序

1. (c2) 诊断点（若批准）→ 2. (b) 补释放 → 3. (c1) 第一原因保护（若批准）→ 4. (a) 尺寸预检。
每一步一个提交，提交前先跑单元测试，新增失败必须为 0。正式版 `conversionExecutionEnabled` 保持 false，Vault 保持停用，不新增依赖和权限。

## 4. 下一次设备窗口的验证清单（合并为一个窗口）

只用 `emulator-5556`，保留数据，覆盖安装，不卸载、不清数据。开窗前后各通知一次；结束后关模拟器并执行 `gradlew --stop`。

1. **只读查询 avc 编码器能力**：在测量工具里用 `MediaCodecList` 列出 `video/avc` 的每个编码器，记录名字、是否软件实现、支持的宽范围、高范围、宽高对齐，以及 64×64、320×240、640×360 三个尺寸各自是否支持。只查询，不创建编解码器实例。
2. **修复后重跑两个样本**：`short_audio_600ms`、`nonaligned_1007ms`，每个样本一个进程。预期：
   - 不再出现 `RESOURCE_RELEASE_UNCONFIRMED`；`claim_released=true`、`storage_closed=true`；
   - 事件里每个 `CODEC_CREATED` 都有对应的 `CODEC_RELEASED`；
   - 失败原因是明确的一个（如果 (a) 生效且 64×64 不被支持，应是预检阶段的 `UNSUPPORTED_MEDIA`，并且没有任何 `CODEC_CREATED`）；
   - 若 (c2) 已批准：记录 Media3 的错误码名和运行时长，回答第 1.3 节留下的“第一原因是什么”。
3. **支持范围内的合成样本跑通完整转换**：用测量工具现有的合成能力生成 320×240、2 秒、VP8 + Opus 的样本走完整管线。预期：四个编解码器都创建并释放、`TRANSFORMER_RELEASE_CONFIRMED`、到达 `SOURCE_EOS_OBSERVED` 和 `RESOURCES_RELEASED`。
   - 注意：现在的合成管线在预检阶段就被判 `UNSUPPORTED_MEDIA`（报告里 `stages` 只有 `PREFLIGHT_STARTED`），没有进入 Transformer。开窗前要先只读查清它被拒的原因（很可能是合成文件缺少候选策略要求的声明，如容器时长或默认帧时长），并在测量工具里补齐，否则这一项跑不起来。这属于测量工具改动，提交前照例先跑单元测试。
   - B2 提交 2 完成前，映射校验仍会按现有规则拒绝；这一项验证的是“释放已确认”和“编码器全部创建”，不是“转换成功发布”。
4. **F1 直接下载回归**：和第四轮同样的步骤（下载、验证、入库、预览播放），确认无回退。

## 5. B2 提交 2 的实施要点（映射以 CodecDelay 为准，末尾按已知帧数截掉）

已证实的事实（第四轮，`report-synthetic.txt`）：
- 同一个扫频样本，只改 OpusHead 的 pre_skip（0 → 312）、不写 CodecDelay：解码输出不变，偏移仍是 312 帧。**平台解码器不看 OpusHead 的 pre_skip。**
- 写入 CodecDelay = 6.5 ms（不论 pre_skip 是 0 还是 312）：偏移变成 0，输出 96648 帧。平台解码器收到的延迟是 6,500,000 ns，ESV 的 Media3 路径读到的也是 6,500,000 ns。**两条路径都以 CodecDelay 为准去掉开头延迟。**
- 送入 96000 帧，输出多 648 帧：**末尾填充没有被去掉**，需要自己按已知帧数截掉。

实施要点：
1. **开头**：以容器的 CodecDelay 作为唯一的开头延迟依据；OpusHead 的 pre_skip 只做一致性校验。两者不一致（包括 CodecDelay 缺失而 pre_skip 非 0）时失败关闭，返回“不在兼容范围内”，不猜测。
2. **末尾**：有效帧数以容器声明为准（最后一个音频块的时间加上它的帧数，减去 DiscardPadding；`TransformerAudioObservation` 里已经有这几个量）。送进 AAC 编码器的 PCM 截到这个帧数，多出来的不送。没有可靠的帧数声明时失败关闭。
3. **改动位置**：`TransformerOpusPcm.kt`、`TransformerSourceObserver.kt` 的 PCM 适配和编码器输入计数、`OwnedDirectTranscodeAttempt.requireVerifiedDirectOpusMapping`（892 行起，现在对未证实的映射一律拒绝，要改成按上面的规则接受已证实的那一种）。`headMapping` 的枚举要新增“按 CodecDelay 去头”的已证实取值，原有的“未证实”取值继续拒绝。
4. **已知限制（经理批复第 5 项）**：CodecDelay 缺失且 OpusHead 的 pre_skip 为 0 的文件（平台 MediaMuxer 生成的就是这样）会被当作延迟为 0 接受。这类文件的音频实际会晚约 6.5 ms（312 帧），但文件本身没有任何声明，我们检测不出来。**不为它猜延迟**；这一条要写进验收记录。
5. **不变的东西**：正式版 `conversionExecutionEnabled` 继续为 false；不在编码端另外补偿 AAC 自身的起始延迟（那是下一个独立问题，本提交只保证送进编码器的 PCM 与源逐帧对齐）；不新增依赖、权限、存储或日志字段。
6. **测试**：
   - JVM 单测：CodecDelay 与 pre_skip 一致 / 不一致 / 缺失；末尾截断的帧数边界（恰好、多一帧、少一帧、没有声明）；单声道和立体声。
   - 设备（并入第 4 节的窗口，放在第 3 项之后）：带 CodecDelay 的合成扫频样本走完整管线，核对送进编码器的帧数等于已知的 96000、相关偏移为 0。
7. **顺序**：排在释放修复之后。释放没修好之前，任何一次失败都会把进程留在“需要恢复”状态，映射的设备验证做不干净。

## 6. 需要经理决定的事项

1. 是否按“(c2) → (b) → (c1) → (a)”的顺序实施，每步一个提交。
2. (c2) 新增调试诊断事件是否批准（规则是不新增日志字段；这些只在调试版内存里，正式版不产生）。
3. (c1) 调整失败原因的选择顺序是否批准（属于行为变更，影响错误提示）。
4. (b) 的补释放前置条件是否足够，是否需要更保守（例如只对音频编码器补释放）。
5. B2 提交 2 是否排在释放修复之后，并入同一个设备窗口验证。

## 7. 经理批复（2026-11-10）

1. 顺序按 (c2) → (b) → (c1) → (a)，每步一个提交，提交前先跑单元测试，新增失败为 0。
2. (c2) 批准。只在调试版内存里，有上限；只记枚举、错误码名和毫秒数；不记 message、路径、地址或线程名字符串；正式版不产生；不被任何判断读取。
3. (c1) 批准。用测试钉住三种情况：用户取消仍是 CANCELLED；截止时间仍是 DEADLINE_EXCEEDED；Media3 先报错、拆除阶段后中断时保留 Media3 的错误。不允许出现“原来显示失败、现在显示成功”的路径。
4. (b) 批准，附加：补上 `cancel()` 的字节码依据（见 3(b)）；单测“cancel 没返回时绝不补释放”；包装的 released 标志改成原子的只允许一次；补释放结果记一条调试事件（尝试几个、成功几个）。不限制成只对音频编码器。
5. B2 提交 2 排在释放修复之后，并入同一个设备窗口；补充已知限制（见第 5 节第 4 条）。
6. 设备窗口前先做完不需要设备的部分：四步的代码和单测，以及合成样本被预检拒绝的原因分析。
