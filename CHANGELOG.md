# CHANGELOG

本文档记录 RobotControl（狼牙视觉）的版本变更。格式遵循
[Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循语义化版本。

## [0.9.3] — 2026-12-07（安全 / 精度 / 并发 / IP 漂移监视 / 上位机下行）

> 本版本合并了两路改动：① 本地修复的数据流中断（IP 漂移）；
> ② fork（JerryGriffin）的安全/精度/并发加固。

### 数据流中断诊断 + IP 漂移监视（本地）

> 用户反馈「电脑有时接收不到数据流，是不是刚启用了 Watt Toolkit」。

**诊断结论**：不是 Watt Toolkit 本身——进程未运行、hosts 干净、系统代理关闭。真正原因是：
1. **电脑 WiFi IP 变了**：`10.19.212.157 → 10.19.210.216`（DHCP 重分配）。
   手机 App 里填的还是旧 IP → UDP 包全发到空气，且无任何提示。
2. **虚拟网卡干扰**：Radmin VPN(26.114.14.3) + 多个 169.254 网卡，
   Watt Toolkit(Steam++) 也会装虚拟网卡，可能改变默认路由出口。
3. 端口本身正常：47000/48000/49000 都在 `0.0.0.0` 监听，上位机进程健康。

修复：新增 `host/netstack/ipwatch.py`（`effective_ip()` 排除回环/169.254/VPN 段，
`IpWatcher` 后台 2 秒采样）；`window.py` 启动 watcher，IP 变化弹 toast
「IP 已变更 → 按 0 重扫码」；`hud.py` 顶栏常驻显示「本机 IP」。
真机联调脚本 `test_usb.bat` 也改用可达 IP 检测，不再列出 VPN/APIPA 干扰项。

### 安全与构建

- **移除 release 签名口令的明文默认值**：`app/build.gradle.kts` 里
  `langya.storePassword / langya.keyPassword` 的 fallback 由原来的硬编码口令改成空串。
  仓库是公开的，把口令写进构建脚本等于公开私钥口令。
- `signingConfigs.release` 增加校验：只有 **keystore 文件存在 + 两个口令都非空**
  才绑定签名，否则跳过并打一行提示（未签名的 release 包在真机上装不上，失败要早暴露）。
- 移除 `lint { checkReleaseBuilds = false; abortOnError = false }` 整块豁免
  （当初是为 `bridge/DataBridge.kt` 上 AGP lint + K2 的误报开的，文件已删）。
  以后若仍有单条误报，只按规则号 `disable += "<RuleId>"`。

### 视觉精度

- **动态帧间隔 dt**：`KalmanFilterCV.predict(dtSec)` 按真实时间差重算 F 与 Q；
  `VisionPipeline` 用 `System.nanoTime()` 量帧间隔（钳位 0.01~0.5s）。
  改 `detectEveryNFrames` 或相机降帧时，速度/外推不再按错误时基换算（原来 15fps 时会
  低估速度 33%）。无参 `predict()` 保留兼容。
- **双目标追踪状态隔离**：新增 `track/TargetTrackRegistry.kt`，高地靶与基地靶各有
  `age` / `missedFrames` / 卡尔曼实例；某类目标连续 5 帧未命中即 `reset()` 该路，
  避免切回时带着陈旧协方差被 NIS 误判为离群。
- **高地靶旋转测距**：`detectHighland` 把组内面板角点投影到目标主轴/副轴取跨度，
  替代轴对齐外接框（45° 时外接框放大 √2 → 测距偏近 ~29%）。误差从 29~41% 降到 <5%。
- **面板聚类改为连通分量**：并查集传递聚类（两两距离 < 两面板平均尺寸×3 即连通），
  修复星形贪心把 2×2 / 线性排布的远端面板拆散导致整靶漏检。
- **标定参数配置化**：`VisionSettings` 新增并持久化 `hFovDeg`（65°）、
  `highlandPanelMm`（120）、`baseTargetMm`（150），透传给 `CameraParams` 与两个检测器；
  `snapshot()` 老键名全保留，只追加 `h_fov_deg / highland_panel_mm / base_target_mm`，
  远程设置 `applyRemote` 同步支持。

### 性能

- **单次 CLAHE**：高地靶 + 基地靶同开且开启 V 归一化时，只对同一帧跑一次 CLAHE
  （原来两个检测器各跑一遍，结果逐像素相同，纯浪费一倍 CPU）。
- **每帧大数组回收**：`VisionCamera.yuv420ToRgb(image, w, h, reuse)` 支持复用缓冲，
  `ConsoleViewModel` 持有 RGB 缓冲；`VisionPipeline` 的灰度/回填/归一化缓冲按 `w*h`
  懒分配复用。1080p 下每帧少分配 6MB。
- **连通域标记去装箱**：`Components.label` 的 flood fill 栈从 `ArrayDeque<Int>`
  换成 ThreadLocal 复用的原始 `IntArray` 栈，热循环零装箱。
- **CLAHE 双层循环**：`VNormalize.claheVInPlace` 单层 `while (i<n)` 里的 `i%w`、`i/w`
  改为 y/x 双层，行常量（ty/ty0/ty1/wy）外提，列块号预算一次。

### 并发与退出

- `UartLink.seq / fragGroup` 改 `AtomicInteger`：调用线程 `sendJson` 与 net-sender 线程
  并发取号会拿到重复 seq，接收端按 (seq, blockId, shardStart) 去重会把后一包当重放丢掉。
- `kaLoop / statLoop` 捕获 `InterruptedException` 正常退出，`stop()` 不再刷未捕获异常栈。
- `UartSlotFramer` 环形缓冲满时丢最旧字节并计入溢出/坏帧统计（原来会静默回绕清零缓冲）。
- `LaserBridge.superviseJob` 保存并在 `stop()` 取消，反复启停不再叠加监督协程。
- `CameraStreamer.boostBitrateForIdr` 改复用 `Runnable`：300ms 内连续抬码率时，
  旧的一次性回调不会提前把码率打回 base。
- 移除 `CameraStreamer` 里已废弃的 `bridge.TcpChannel` 依赖与 `controlChannel` 字段。

### 上位机（host/spaa）

- **补齐 4 处下行 TODO**：`window.py` 的装填 / 起落架 / 重启 / 断电现在真的下发主控
  下行帧 `AA 55 | 0x02 | seq | 16×i16 | crc16`（cmd bit2 / bit3·bit4 / bit5 / bit6），
  经非图传流 `FA 5B` 槽写进 CH343。**重启与断电的长按 3s 门槛保持不变**
  （抽成 `hold_gate.py` 纯状态机，自测覆盖"单按不触发/到点只触发一次/松开即取消"）。
- **AuxLink 日志透传**：去掉 `log=lambda msg: None`，最近 64 条链路日志进环形缓冲，
  `recent_logs()/log_text()` 可读、`on_log` 回调透传，断连/绑定失败不再静默。
- **VideoReceiver 优雅停机**：`stop()` 置 `running=False` 后先 `_need_idr.set()` 唤醒等待，
  再关 `_sock / _ctrl_srv / _ctrl_udp`，退出不再卡满 socket/event 超时。
- **关键帧请求通道对齐**：手机端 `GameStreamSender.runRxLoop` 是在**视频 UDP socket**
  上收 `00 00 03 01`，而 `rx_video.py` 原来只在 TCP 47000 上等连接（手机从不连它，
  K 键与丢包补帧实际 100% 失效）。现在 UDP 回发视频源地址为主路径，TCP 监听保留作
  Moonlight 兼容。

### 训练配置

- `training/data/yolo/dataset.yaml` 的 `path` 从硬编码绝对路径改为 `.`（相对 yaml 所在目录）；
  `prepare_dataset.py` 生成 yaml 时统一写相对路径。换机器 clone 即可训练。

### 清理

- 删除废弃 `bridge/` 模块（`TcpChannel.kt` / `SerialBridge.kt` / `DataBridge.kt`）、
  `BridgeActivity.kt`、`activity_bridge.xml` 及其 manifest 声明与控制台入口按钮；
  `Settings.serialPort / dataPort`（8765/8766）一并移除。
  LaserBridgeService / NetCore / VisionUdpLink 主链路未改动。

### 构建与 lint（Android Studio 实机验证）

- **lint 真正恢复**：`assembleDebug` / `lintDebug` / `test` / `assembleRelease`
  （含 `lintVitalRelease`）在 JDK 21 + SDK 36 上全部通过。AGP 8.7.3 自带的
  lint 31.7.x 与 Kotlin 2.2 的 K2 ABI 不兼容（`KaCallableMemberCall` 由 class 变
  interface），会连环崩掉 Compose/lifecycle 的 UAST 检测器；用官方
  `android.experimental.lint.version=8.9.2`（→ lint 31.9.2）覆盖，**没有关任何规则**。
- lint 恢复后暴露并修掉的 5 个真实问题（都不是误报）：
  1. `UsbSerialTransport` / `AutoRecoverAccessibilityService` 动态注册接收器缺少
     `RECEIVER_NOT_EXPORTED`（Android 14+ 直接抛 SecurityException）→ 改
     `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`；
  2. `MediaFormat#getInteger(String,int)` 是 API 29 重载，minSdk 24 → 加版本判断；
  3. `openCamera` 的 `MissingPermission` → 在 `openAndStream` 局部抑制并注明由调用方保证权限；
  4. `AndroidManifest` 的 CAMERA 权限缺 `uses-feature ... required="false"`
     （ChromeOS/无前摄设备会被过滤）→ 补 camera / autofocus 两条 uses-feature。
- **单元测试源码修复**：`SelftestMath.kt` / `SelftestDetect.kt` / `preprocess/Selftest.kt`
  原来都在默认包各自声明 `pass/fail/check`，Gradle 一起编译时重名冲突（以前只用
  kotlinc 单独编译过，从没跑过 `gradlew test`）→ 各自加上所属包名，`test` 通过。
- release 签名按 v0.9.3 的闸门工作：没有 keystore/口令时只跳过签名，产出
  `app-release-unsigned.apk` 并打印 `[signing] 跳过 release 签名…`。

### 健壮性加固（非法输入 / 脏数据 / 重复调用）

- **视觉链路入口全部加尺寸校验**：切分辨率/旋转/重连瞬间可能拿到上一路的短缓冲，
  原来第一个越界读就是 AIOOBE，会**打断整条视觉后台线程**（表现为"视觉再也不更新"）。
  `VisionPipeline.process` / `detectHighland` / `detectBase` / `Components.label` /
  `VNormalize.claheVCopy` 现在都在入口判定 `w>0 && h>0 && rgb.size >= w*h*3`，
  不合法就按"本帧未处理/空结果"返回，`claheVCopy` 遇到短缓冲原样返回（不制造半黑图）。
- **NaN 不再污染状态**：`TargetTrackRegistry.update` 遇到非有限观测按漏检处理并返回
  null（一条 NaN 会让该路卡尔曼协方差永久 NaN，且不会自愈）；`VisionPipeline`
  的 dt 计算也过滤非有限值；`FireController.compute` 对 NaN/Inf 距离或角度直接
  判"拒绝击发"并把角度清零（否则 `serialize()` 会把 NaN 编成 0° 的合法指令发出去）。
- **收包路径隔离**：`UartLink.dispatch` 增加槽长自检与 `runCatching` 包裹下游消费者
  （写串口/业务回调抛异常时，UDP 会丢后续包、TCP 会断连重连）；任何解析异常只计
  `rxBad`，不让收包线程退出。
- 上位机：`AuxLink.send_uart` 吞掉链路层异常（返回 False + 记日志，不冒到 UI 动作）；
  `VideoReceiver._ctrl_loop` 的 IDR 限流改成可被 `stop()` 打断的小步 sleep；
  `HoldGate.press` 忽略 NaN/Inf/None 时间戳，时钟回退时进度夹到 0。
- 自测：视觉修复项 38→**52**、网络 43→**52**、上位机 90→**102**，新增用例覆盖
  短缓冲、零尺寸、NaN 观测、NaN 开火、消费者抛异常、重复/未启动 `stop()`、脏时间戳。

### 性能与代码优化（Python 上位机，实测数据）

基准脚本：同一份合成数据分别喂旧/新实现（`_kt/bench/bench.py`，逐项断言新旧结果等价）。

| 热点 | 改动 | 实测 |
|---|---|---|
| `netstack/proto.py` 包编解码 | CRC16 改 256 项查表；预编译 `Struct`；encode 不再「pack→切片→再拼」 | encode **5.6→1.7µs（3.4x）**、decode **5.7→1.4µs（4.1x）** |
| `spaa/geometry.py` 测距环 | 角度 (sin,cos) 表 + `ring_segments` 按 (半径,步长) 缓存；`azimuth_ray` 常量外提 | 命中缓存 **56→0.1µs（约 550x）**，首次 48.7µs（比旧实现还快 15%） |
| `spaa/rx_video.py` 收包 | 去掉每包一次的多余 dict 构造（`setdefault` 默认值会被 eager 求值）、只解需要的 RTP/NV 字段、缺片单次扫描 | `_on_packet` **1.60→1.39µs/包（1.15x）**，并修掉「校验片占满槽位时 join KeyError」的隐患 |
| `spaa/rx_aux.py` | `crc16` 复用 `netstack.proto` 唯一实现（原先复制粘贴两份）；Struct 预编译 | 少一份重复实现，帧解析少一次格式串解析 |

> 说明：上位机的绝对瓶颈在 Qt 绘制与 ffmpeg 解码，这些是**尾部延迟/GC 抖动**层面的
> 收益（每秒上千包时少一次 dict 分配、FEC 突发时少一段线性扫描）。数字如实列出，不夸大。

### 数据与 lint 清理

- `prepare_dataset.py`：按 **sha256 去重 + 分组切分**，重新生成前清空旧产物（避免旧切分残留
  混入新 split）；新增 `training/scripts/check_dataset.py` 体检脚本（跨 split 同图 / 图缺标注 /
  标注缺图，退出码可直接进 CI）。实测当前数据集 **79 张、跨 split 同图 0 张**。
  （更正：此前"train/val 有同图泄漏"的结论是误判——那是**同名不同图**，内容哈希不同。）
- lint 警告 **111 → 15**（0 error）：删掉无引用的 `activity_main.xml`（主界面早已是 Compose，
  −17）、视觉设置页 18 条文案进 `strings.xml`、`Settings`/`VisionSettings` 改用 KTX `edit {}`
  （−38）、`JoystickView` 用 `toColorInt()`、补矢量应用图标（原来没有 `android:icon`）。
  剩余 15 条为 GradleDependency×4（依赖大版本）、Overdraw、SwitchIntDef、ImplicitSamInstance
  （`stopService` 传显式 Intent，行为正确）等，均不阻断。

## [0.9.2] — 2026-12-03（置信度 >100% 修复 + YOLO 训练框架）

### 修复

- **置信度显示超过 100%**：`detectBase` 用填充比 `area/(rect.length×rect.width)`
  当作 confidence，而亚像素 refine 会缩小矩形边长、旋转矩形面积只是近似，
  该比值实测可 >1（如 1.2），HUD 显示 `conf*100` 就成了「120%」。
  三处兜底：`TargetDetector` 源头 clamp 到 [0,1]；`VisionUdpLink` 发送时 clamp；
  上位机 HUD 与手机预览读取时再 clamp。置信度语义统一为 0-1 → 百分比。

### 新增 — YOLO 训练框架（双模式，传统检测仍默认）

- 用户决定引入 YOLO 提升检测准确度，确认方案：保留 HSV 传统检测默认，
  新增 YOLO 双模式可切换；两者共用 `Target` 结构与红框显示。
- 调研结论：开源 RM YOLO 模型都是「红蓝装甲板」，本项目是「绿色面板高地靶 +
  红色圆靶基地靶」的狼牙自定规则靶，**无现成模型可用**，必须自己训练。
- SolidWorks 视频（用户提供的两段 2560×1368 录屏）抽帧入库：
  高地靶 48 帧 / 基地靶 31 帧 → `training/data/solidworks/`。
- `training/scripts/auto_label.py`：纯色靶子用 HSV 阈值自动生成 YOLO 标注，
  177 个框 / 1 张空图；`prepare_dataset.py` 按 8:2 分 train/val。
- `training/scripts/train.py`：YOLOv8n 训练 + 导出 TFLite（FP16）。
  支持 `--init` 用阶段1权重微调；本地权重不可用时自动回退 `yolov8n.yaml` 从零训练
  （本机 GitHub 下载被 SSL 拦截）。
- `training/README.md`：两阶段策略（SolidWorks 预训练验链路 → 实景图微调上架）
  与实景采集清单。**诚实说明**：SolidWorks 渲染图域差异大，训出的模型仅验证链路，
  实景必须重标注 + 微调才能真正提升准确度。
- 版本 0.9.1 → 0.9.2（versionCode 17），脚本与上位机版本号同步。

## [0.9.1] — 2026-12-03（YOLO 风格红框标注识别到的靶子）

### 变更

- **上位机 HUD 目标框改为 YOLO 风格**：旧实现只画四角、且基地靶是黄色，识别到了也不醒目。
  现在统一为**完整红框 + 中心十字 + 顶部红底白字标签**（类别/置信度/距离），
  高地靶亮红、基地靶在手机端为橙红区分；框线加粗到 2.2px，远处小靶也看得见。
  位置：`host/spaa/hud.py` 的 `_paint_targets()`。
- **手机端本地预览叠加同样的红框**：检测框按预览位图坐标（480×270）缓存，
  Compose 用 Canvas 叠层按 Image 实际尺寸等比绘制完整红框 + 中心十字 + 类别/置信度标签条。
  - `ConsoleViewModel` 新增 `PreviewBox` 数据类与 `previewBoxes` 状态，
    `toPreviewCoord()` 复用预览的旋转 + 居中裁 16:9 变换，保证框与画面对齐。
  - `ConsoleScreen` 把预览 Image 包进 16:9 Box，加 Canvas 叠层；最多画 16 个框。
  - 停流时清空框，避免残留。
- 注：目标检测开关（高地靶/基地靶）默认关闭，需在视觉设置里打开才会出框。
- 版本 0.9.0 → 0.9.1（versionCode 16），脚本与上位机版本号同步。

## [0.9.0] — 2026-12-03（画质与流畅度优化）

> 用户反馈「还是有些模糊和卡顿」。调研 Sunshine/Moonlight、SRT、WebRTC、
> MediaCodec 低延迟实践后，结论是**不引入重依赖**（保持零构建零依赖），
> 落地可解决的编码参数 + 显示链路优化。

### 变更 — 画质（手机端）

- **自动码率 1/10 → 1/4**：旧公式 720p30 只给 2.76Mbps，拍屏幕/文字/网格这类
  高频细节会被量化抹平（用户实测「模糊」主因）。新公式 720p30≈6.9Mbps、
  1080p30≈15.5Mbps，对齐 Moonlight/Sunshine 的量级；上限 40M→60M 与手输一致。
- **H.264 profile Baseline → High**：High 才有 CABAC，同等码率比 Baseline 的
  CAVLC 省 20~30% 码率。未开 B 帧 + KEY_LATENCY=1，不会引入重排延迟。
  上位机 ffmpeg 原生支持 High，无 Moonlight 兼容问题；保留 withProfile=false
  重试兜底老设备。
- **GOP 2s → 1s**：丢帧/花屏后最多 1 秒即可由下一个 IDR 恢复清晰，而非 2 秒。
- **FEC 默认 30% → 10%**：30% 冗余白吃掉 30% 带宽，在码率吃紧时直接导致模糊；
  赛事 WiFi 丢包通常远低于 10%，高丢包场景仍可在界面手动调 20%/30%/40%。

### 变更 — 流畅度（上位机）

- **纹理上传节流**：paintGL 以 60fps 重绘，旧实现每次都上传 2.76MB RGB 纹理，
  实际只有 30fps 新帧 → 165MB/s 无谓拷贝。现在仅在新帧序列号变化时上传，
  其余帧复用 GPU 已有纹理，CPU/PCIe 带宽减半。
- **解码 pipe 免缓冲**：ffmpeg 加 `-fflags +nobuffer`，收到字节立刻解码，避免
  攒段吐帧叠加传输造成的卡顿。
- 分辨率变化时显式失效纹理，防止新尺寸帧被误判为已上传。

### 变更

- 版本 0.8.5 → 0.9.0（versionCode 15），脚本与上位机版本号同步。

## [0.8.5] — 2026-12-03（手机预览恢复 + 前台服务闪退修复）

### 修复

- **手机有画面但无法预览**（根因 + 架构改造）：v0.8.3 为修"图传定格"，在检测到双路抢占时
  永久关掉了视觉第二路——而手机预览的 YUV 帧正是来自这条第二路，于是保住图传却没了预览。
  现在**彻底取消第二路 CaptureSession**：视觉/预览用的 ImageReader 作为**图传 session 的第二个
  target**（一条 session 同时输出编码器 + YUV reader），从根上消除同 device 双 session 抢占。
  - `CameraStreamer.Config` 新增 `visionSurface`，`buildSession` 与 API33+ 的
    `createCaptureSessionByOutputConfigurations` 两条路径都把它加进 targets。
  - `ConsoleViewModel` 在 startStream 时创建 ImageReader（预览或视觉开启才建），帧处理
    （预览 / 视觉分析 / 扫码）统一走 `processVisionFrame`，视觉分析节流到 ~15fps。
  - 删掉 `VisionCamera` 第二路 session 及 `visionUnavailable` / `visionWatchdog` 等抢占补丁。
  - 扫码复用改判断 `visionReader`；图传没跑仍用 `QrScanSession` 临时开相机。
- **启动激光桥前台服务闪退**（Android 16 / targetSDK 36）：崩溃栈显示
  `SecurityException: Starting FGS with type connectedDevice ... requires FOREGROUND_SERVICE_CONNECTED_DEVICE
  + 任一连接设备权限`。清单已有前者和 BLUETOOTH_CONNECT/SCAN，但那是危险权限需运行时授权，
  用户没授权就崩。新增 `CHANGE_NETWORK_STATE` / `CHANGE_WIFI_STATE`（普通权限安装即授予，
  在系统 anyOf 白名单内，切 IP 本就需要）；`startForeground` 加 try-catch 兜底防定制 ROM 闪退。

### 变更

- 版本 0.8.4 → 0.8.5（versionCode 14），脚本与上位机版本号同步。

## [0.8.4] — 2026-12-03（全面排查：20+ 处鲁棒性修复）

> 手机端 + 上位机双端代码全面排查，修掉崩溃/竞态/资源泄漏/边界条件。

### 手机端修复

- **图传"定格"残留盲区**（CameraStreamer）：`setRepeatingRequest` 抛 IllegalStateException 时原来直接 return，
  session 已配置但无 repeating request、`onClosed` 可能永远不来 → 编码永久无输入帧。现在统一走
  `recoverLostSession()`（关视觉第二路 + 重建，最多 2 次）。
- **过期相机回调**（CameraStreamer）：实例内 `gen` 代次，stop() 后迟到的 `onOpened` 立刻 close device；
  `onDisconnected/onError` 也走恢复流程，代次不符的旧 device 回调不再污染新一轮。
- **重建竞态**（CameraStreamer）：`recoverLostSession` 闭包只快照 device/cfg/gen 并三重校验，
  避免 400ms 延迟内 stop→start 时在新 device 上重复建会话。
- **pendingCsd NPE**（CameraStreamer）：编码回调线程与 stop() 主线程对 pendingCsd 的 check-then-act 竞态，
  改用局部快照。
- **视觉看门狗误杀**（ConsoleViewModel）：onReady 可能早于 watchdog 赋值执行，cancel 掉旧的 →
  新 watchdog 4s 后误杀健康会话。改用会话实例令牌（camRef）+ 代次校验。
- **双路抢占循环**（ConsoleViewModel）：startVisionSession / restartVisionSession 复查 `visionUnavailable`。
- **扫码取消后仍改 IP**（ConsoleViewModel）：`onScanHit` 加 `if (!scanning) return`。
- **粘贴码后临时扫码会话残留**（ConsoleScreen + ConsoleViewModel）：应用按钮先 stopScan；startStream 开头防御性关闭。
- **码率 Int 溢出**（ConsoleViewModel）：用 Long 计算 + coerce，输入限 1..40000 kbps。
- **二维码采样越界**（QrFromVision）：数组按 floor 分配、循环按 ceil 写，非整除分辨率越界被 catch 吞掉导致
  扫码静默失败。改用 ceil 分配与写入。

### 上位机修复

- **录制竞态打死 rx 线程**（rx_video）：主线程 stop_record 与 rx 线程 _tap_record 无锁，
  close 后 write 抛 ValueError 逃逸出接收循环。加 `_rec_lock` 保护并捕获 ValueError。
- **HUD 数值类型崩溃**（hud）：手机 JSON 字段为字符串/null 时主线程 float() 抛异常中断 paintGL。
  新增 `_safe_float()` 包裹所有来自手机的数值转换。
- **收包线程崩溃**（link.py）：json.loads 顶层非 dict 时 `.get` 抛 AttributeError，整条非图传流失效。
  加 isinstance 校验。
- **配置损坏启动崩溃**（config.py）：config.json 非 dict / config_version 非法时回落默认值。
- **F2 设置崩溃**（settings_dialog.py）：ip_mode 非法值不再让对话框打不开。
- **FEC 越界打死 rx 线程**（rx_video + fec.py）：异常包 pkt_idx>=255 时 Cauchy GF_LOG 越界抛 IndexError。
  接收端丢弃异常分片，gf_inv 对非法输入返回 0。
- **组帧截尾**（rx_video）：end 越界/空帧不再静默送半帧给解码器，改为丢弃并请求 IDR。
- **decoder 进程竞态**（decoder.py）：_on_exit 用退出进程快照，避免误读/误杀新 spawn 的 ffmpeg。

### 变更

- 版本 0.8.3 → 0.8.4（versionCode 13），桌面/联调脚本同步指向新 APK。

## [0.8.3] — 2026-12-02（图传稳定性：画面定格自恢复 + 重连闪退 + 关掉随机提示）

> 面向真机联调：三个"看着像玄学"的问题一次堵掉。

### 修复

- **图传画面启动几秒后定格**（`video/CameraStreamer.kt`、`ui/console/ConsoleViewModel.kt`）：
  根因是**视觉第二路 session 抢占了图传 session**。两路共用同一 `CameraDevice`，
  不支持并发会话的设备在建第二路时会把先建的图传 session 关掉——编码没有输入帧，
  画面永远停在最后一帧，但 App 主线程、日志、网络都还活着，极具迷惑性。
  - `CameraStreamer` 新增 `onSessionLost` 回调与 `onClosed` 处理：检测到非主动关闭
    就自动重建会话（最多 2 次），并通知上层关掉视觉第二路。
  - `ConsoleViewModel` 加 `visionUnavailable` 标志：一旦发生抢占，永久关闭本地预览/
    视觉第二路，图传独占相机；`restartVisionSession`（预览旋转切换）也遵守该标志。
- **点「重新连接」App 闪退**（`ConsoleViewModel.kt`、`CameraStreamer.kt`）：
  根因是重连时过期的相机回调用已关闭的旧 `CameraDevice` 建 session。
  - `CameraStreamer.stop()` 取消在途的 `openCamera`/建会话协程（`openJob`），
    `start()` 重新计时。
  - `ConsoleViewModel` 加 `streamGen` 代次令牌：相机就绪回调、`onSessionLost`、
    预览旋转重启、reconnect 延迟任务都校验代次，过期的直接丢弃。
- **上位机随机弹「命中高地靶」等假提示**（`host/spaa/window.py`、`config.py`）：
  `MockSource` 原本无条件启用，每 4~9 秒随机生成命中/罚时 toast，实战中是纯噪声。
  新增 `config.json` 的 `mock_events` 开关，**默认关闭**；需要验证界面时设为 `true`。
- **扫码死循环 + 二维码 IP 错误**（承 0.8.2）：图传没跑也能扫码（临时会话扫完即释放）；
  二维码 IP 从赛事静态 `192.168.1.13` 改为电脑真实可达地址，弹窗可切换网卡 IP。

### 变更

- 版本 0.8.1 → 0.8.3（0.8.2 未单独发 CHANGELOG）。

## [0.8.1] — 2026-11-19（端口按规格固定 + 恢复 DHCP + 从视觉码流扫码）

> 面向多机联调：把"手机偷偷开端口"和"扫码要枪相机"两个坑一并堵掉。

### 修复 / 变更

- **端口常量对齐**（`net/NetProto.kt`）：原来写的是 32768/32769/32770，与
  `NETSTACK.md`、`host/netstack/proto.py`、`host/spaa/config.py` 的
  **47000 / 48000 / 49000** 不一致 —— 两侧各按自己的常量跑必然不通。
  现在固定为：图传 47000（视频 UDP 与图传控制 TCP 同号，UDP/TCP 端口空间独立）、
  非图传 48000（UDP 好网）/ 49000（TCP 差网）。`PORT_BASE` 保留为视频端口别名。
- **手机零监听复核**：全仓库已无 `ServerSocket`、无固定端口 `bind`；非图传链路只在
  临时端口上 `bind(0)` 收回包（客户端行为，不是监听服务）。
- **新增「恢复DHCP」按钮**（`ConsoleViewModel.restoreDhcp` + 控制台 IP 行）：
  清掉 `Settings.robotIp` 的静态地址记忆，并广播 `switch_ip dhcp` 给
  `scripts/switch_ip.sh --listen`，由电脑端 adb 摘掉静态地址、重新走 DHCP。
- **`scripts/switch_ip.sh` 支持 dhcp**：新增 `set_dhcp()`（`dhcptool` → 回退
  「关/开 WiFi」触发系统重新 DHCP → 复查 `ip -4 addr`），CLI 参数与监听分支都认 `dhcp`。
- **手机端扫码改为复用视觉码流**（`net/QrFromVision.kt`）：
  相机被图传会话占着，另开扫码页必然抢不到 camera。改为把视觉第二会话的
  YUV `planes[0]`（亮度）降采样到最长边 720 后直接喂 ZXing `QRCodeReader`，
  15fps 流里每 6 帧解一次（≈2.5 次/秒），图传与视觉都不受影响。
  识别成功 → `Pairing.parse` → 落盘 → 自动关窗；粘贴通道保留为后备。
- 依赖：新增 `com.google.zxing:core:3.5.3`（纯 Java，无 NDK）。

### 联调前必读

- 电脑先起上位机（占 47000/48000/49000），手机再点「启动图传」；手机全程只出站。
- 扫码需要视觉码流在跑（图传已启动），因为扫码不另开相机。

## [0.8.0] — 2026-11-18（主控制台重做：Jetpack Compose + M3 浅色）

> 目标：把第一屏从「XML 表单堆叠」换成横屏平板（1280×800dp 基准）的控制台，
> 每个控件都必须连到真实模块，而不是摆着好看。

### 新增（UI 层，`ui/console` + `ui/theme`）

- `ui/theme/LangyaTheme.kt`：Purple 浅色配色方案（角色名集中定义，界面代码零硬编码
  色值）、收紧的形状档位、Roboto 排版、`ConsoleMotion`（等价 MotionScheme.standard：
  300/200/150ms tween，不用 spring，不回弹）。
- `ui/console/Controls.kt`：按规格调过的标准组件 —— 56dp 中号按钮（外侧圆角 = 半高）、
  相连按钮组（3dp 间距、内侧圆角 8dp）、56dp 描边输入框（16dp 圆角）、
  exposed dropdown（菜单 surfaceContainer / 4dp / 项高 48dp）、18dp 复选框、
  粗轨道滑块（轨道 16dp、手柄 4×44dp、左 primary 右 secondaryContainer）、
  容器框（surfaceContainerHigh / 28dp）与 1dp 分割线。
- `ui/console/ConsoleScreen.kt`：屏幕分两层 —— **折叠态**（顶栏 44dp + 日志/预览面板撑满 +
  底部四键：扫码连接 / 锁定屏幕 / 重新连接 / 展开项目，一屏不滚动）与 **展开态**
  （面板压到 42% 高，设置行可滚动，第四键变「收起项目」）。
- `ui/console/ConsoleViewModel.kt`：界面所有动作的落点（见下表）。
- `MainActivity` 改为 `ComponentActivity` + Compose；旧的 XML 页面
  （`BridgeActivity` / `VisionSettingsActivity`）保留为二级页。

### 真机验证与修正（ALI-AN00，1200×2652@520dpi → 816×369dp 横屏）

- **布局改成按比例**：宽度一律 weight（日志:预览 = 640:588）、面板高度 = 可用高 × 0.42〜0.46、
  断点 `maxWidth ≥ 1000dp` 时才用规格的一行排布；手机上 5 个下拉拆 3+2、槽位组独占一行。
  固定 640dp 会把预览挤成竖排字（真机实测）。
- **日志面板去掉标题栏**（一眼能看出是日志，省 28dp），清空改为长按日志区。
- **顶栏压到 44dp**（标题 titleSmall、状态胶囊 labelSmall、图传按钮 38dp）。
- **预览方向修正**：真机上相机画面转了 90°（圆柱横躺）。TextureView 用 Camera2 官方
  `configureTransform`（setRectToRect → 等比放大 → 按 displayRotation 旋转 ±90°），
  现在画面铺满 16:9、内容正立。
- **预览改挂图传会话**：该机型不支持「720p 编码会话 + 第二路 YUV 会话」并发
  （第二路卡在 createCaptureSession 无回调），预览改由 `CameraStreamer.Config.previewSurface`
  承载；第二路只在有视觉开关时启动，并加 4s 看门狗，配不上就关掉。
- 预览控件从 SurfaceView 换 **TextureView**：SurfaceView 在 Compose 里拿不到
  `surfaceCreated`（黑屏死框），TextureView 走普通 View 绘制稳定。
- 预览 buffer 显式 `setDefaultBufferSize(1280, 720)`：直接用 view 尺寸会让 HAL 静默丢流。
- 有预览时才用 `TEMPLATE_PREVIEW` 请求；无预览仍走原来的 `TEMPLATE_RECORD` 低延迟管线。
- `Settings.videoPort` 默认值 46000 → **47000**（PROTOCOL.md v0.7 已改端口，代码默认值忘了跟）。
- IP 输入自动规范化：中文输入法常把 `.` 打成全角「。」，现在全角点/顿号/逗号一律转半角点，
  并过滤非数字字符。
- 日志同时镜像到 logcat（`logcat -s LangyaConsole`），现场只连 adb 时不用盯 4 行高的面板。
- **崩溃修复**：折叠/展开切换会重建 TextureView → 预览 Surface 变化 → 图传 stop/start
  竞态，`CameraStreamer.onConfigured` 在 device 已关闭时抛
  `IllegalStateException: CameraDevice was already closed` 直接崩进程。三处一起改：
  面板放到固定 composition 位置（切换只改高度、不重建视图）；`onConfigured` 先查
  `running` 并 try/catch 兜住迟到回调；预览 Surface 变化改成 250ms 防抖重启。

### 控件 → 真实对象

| 界面对象 | 接到哪里 |
|---|---|
| 日志容器 | 编码器 / USB / 网络 / 视觉日志聚合（300 行，自动贴底，可清空） |
| 预览容器 | 图传会话的预览 Surface（`Config.previewSurface`），TextureView 输出 |
| 底部「扫码连接」 | `Pairing.parse` + `Pairing.apply`（对话框贴码，相机被图传占用） |
| RED_R1… 按钮组 | `RobotSlots` + `Settings.robotId/Ip` + `switch_ip` 广播（8769） |
| 雷达分包滑块 | `Settings.netBatch`（1/10/20，40% 落在 10 槽） |
| 串口波特率 / VID / PID | `Settings.laserBaud`、新增 `serialVid`/`serialPid`（`UsbSerialTransport` 按此匹配设备） |
| 视频分辨率 / 帧率 | `CameraStreamer.caps()` 真实能力 → `Config.width/height/fps` |
| 传输编码 / 编码器 | `Settings.codecIndex` / `encoderMode` → `EncoderMode` |
| 纠错模式 | `Settings.fec`（FEC 百分比） |
| 码率 / 空闲补关键帧 / 画面预览 | `Config.bitrate` / `adaptiveKeyframe` / 预览 Surface |
| 网络协议层模式 | `Settings.netMode` → `UartLink.Mode`；未选过显示"未选择" |
| 强制接管串口 | `Settings.serialForceTakeover` + 串口桥重启 |
| 上行 / 下行 / 延迟 | 编码器 `onStats` + 新增 `UartLink.addStatsListener`（不抢激光桥的 `onStats`） |
| 电池 / CPU 温度 / 电量 | BatteryManager + `/sys/class/thermal` |
| 无障碍 / ADB 状态 | AccessibilityManager + `Settings.Global.ADB_ENABLED` |
| 锁定屏幕 | 新增 `ScreenLockAdmin`（DeviceAdmin，只申请 force-lock） |
| 重新连接 | 停图传 → 重启串口桥/非图传流 → 再起图传 |

### 变更（后端小改动）

- `VisionUdpLink` 重新接回控制台：视觉结果与设置快照仍走非图传流长帧 JSON
  （init 时建链路，启动图传/应用连接码后幂等 `start()`），改 UI 不会把视觉上行弄断。
- `NetCore.configure(udp, tcp)` 由控制台按 `Settings.netUdpPort/netTcpPort` 注入，
  避免链路先按默认 48000/49000 建起来、改端口只能重启。
- `UartLink`：新增 `addStatsListener` / `removeStatsListener`（1Hz 并行分发），
  控制台不再和激光桥抢唯一的 `onStats`。
- `VisionCamera`：新增 `previewSurface`，预览并入视觉会话，不开第三条会话、
  不影响图传码流。
- `UsbSerialTransport`：`vidFilter` / `pidFilter` 可配（0 = 通配），prober 同步登记。
- `Settings`：新增 `serialVid` / `serialPid` / `serialForceTakeover` / `previewOn` /
  `netModeChosen`；`adaptiveKf` 默认改为 `true`（界面初始勾选）。
- 构建：Kotlin 2.2.10 + Compose Compiler 2.2.10、Compose 1.10.4、
  Material3 1.4.0；`lint.checkReleaseBuilds = false`（AGP 8.7.3 lint 与 K2 前端冲突）。

### 预览改走视觉链路（v0.8 真机迭代）

- **图传会话只保留编码器**：不再把预览 Surface 塞进编码 session（双 target 时 HAL 会走另一条
  输出路径，推流画面方向变歪）。`TEMPLATE_RECORD` 与项目原低延迟参数不变。
- **预览改为视觉帧**：`VisionCamera` 的 YUV 帧降采样成 480×270 位图（旋转 90° + 居中裁 16:9），
  每 3 帧更新一次（≈9fps），只按目标像素采样，CPU 约 0.4ms/帧；界面用 `Image` 直接贴。
- **两路 session 串行化**：图传 session 稳定后延迟 900ms 再建视觉 session，重建视觉有 400ms 延迟；
  `setRepeatingRequest` 增加 `IllegalStateException` 兜底（另一条 session 建立时 HAL 会关掉本条，
  之前会崩进程）。
- `Settings` 增加一次性端口迁移：老设备 prefs 里残留的 46000 自动改 47000（手填过的端口不动）。
- **预览方向可调**：预览面板标题行加 ⟳ 角度按钮（0/90/180/270 循环，存 `Settings.previewRotation`）。
  真机实测本机 **0°** 就是正的（之前误判为需要旋转 90°，是因为早先 TextureView 的变换算错导致的）。
  换机型或换摄像头安装方向时点按钮即可，不必改代码重装。

### 文档

- 新增 `JOINT_DEBUG.md`：上下位机联调指南 —— 端口表、启动顺序、手机/电脑两侧准备、
  S1~S6 分步联调（串口 → 图传 → 非图传流 → 视觉上行 → 开火 → 弱网）、验收清单、
  排障 FAQ（黑屏/方向/收不到流/端口占用/USB 识别）、抓日志与协议速查。

### 已知限制

- material3 **1.4.0** 的 `MaterialExpressiveTheme` / `MotionScheme` 是 `internal`，
  1.5.0 又要求 compileSdk 37（本机 AGP 8.7.3 上限 35/36），因此按
  MotionScheme.standard 的数值用 `ConsoleMotion` 落地；组件尺寸/形状按 expressive
  规格手工装配（ButtonGroup 在 1.4.0 里也没有公开 API）。
- **推流画面的方向仍是 sensor 原始方向**（侧躺 90°）：本地预览已经旋转修正，
  但 H.264 码流是编码器直接吃相机 Surface，Camera2 不支持旋转输出。要正过来需要
  在编码前插一层 GL 旋转，或由上位机（pc_hud / spaa）解码后旋转 90° 显示。
- 扫码入口仍是"贴码"：相机被图传占用，接 ZXing/CameraX 需要先做相机复用。
- 该机型不支持双相机会话并发，视觉分析（第二路 YUV）与图传同时开时会自动降级。

## [0.7.1] — 2026-11-19（图传端口对齐 + 上位机解码改为探测）

> 症状：手机上把「图传端口」改成 48000，控制通道却一直往 47000 连，且没有画面。

### 修复

- **控制端口跟随图传端口**：`ConsoleViewModel` 原来 `controlPort = settings.controlPort`
  （固定 47000，输入框改不到），导致视频发 48000、控制连 47000。现在两者同号。
- **端口自愈**：`Settings` 启动时把 46000 迁移到 47000；视频/控制不一致自动同步；
  图传端口撞上非图传端口（48000/49000）退回 47000。
- **UI 校验**：端口等于非图传端口时输入框标红，启动时直接拒绝并提示，不再“假装在跑”。

### 上位机（SPAA）

- `decoder.py` 改为**先探测码流再解码**：用 `ffprobe` 从 SPS 读出 `codec/width/height/fps`，
  再按真实参数起 ffmpeg。配置里的 H.264/HEVC 选错、分辨率写错都不再导致黑屏，
  也不再白做一次缩放。
- 探测失败（一直没等到 SPS）4 秒后按配置兜底；老版 ffmpeg 不认 `-fps_mode` 自动退 `-vsync 0`。
- 视图/HUD 跟随探测结果：`video_rect`、纹理上传、`CameraModel`（测距环）都按真实分辨率重建。
- 3 秒收不到视频包时打印明确提示（端口/推流状态），避免只看到 `SS_RFI_REQUEST` 却无从排查。
- `--check` 增加 ffprobe 检查。

## [0.7.0] — 2026-11-18（非图传网络栈重构：只剩两条信号）

> 目标：把「图传」之外的所有通道收成**一条流**。旧版同时跑 TCP 8765 / 8766 / 8767、
> UDP 8768 / 31001 / 31002、WLAN 8888 共八条，四套 socket 生命周期各写一遍，
> 端口常量散在六个文件、文档与实现已经漂移（文档写 31000，代码 46000）。
> 协议细节见 `NETSTACK.md`。

### 新增 `net/` 包

- `NetProto`：端口、槽帧头、flags、CRC16 统一到一处
- `PacketCodec`：16B 包头（magic/ver/flags/seq/blockId/shardStart/count/ts/payloadLen/crc16）
- `FecBlock`：5 数据槽 + 1 校验槽（20%），单擦除恢复；校验槽强制单独成包
- `UartSlot`：60B 槽构造与解析、KEEP_ALIVE、本机操作、原始字节分片
- `UartSlotFramer`：USB 字节流 → 60B 槽；主控帧 39B 补零，**兼容固件改成 60B**
- `UartLink`：单流复用（攒包滑杆 1/10/20、控制重放 0/1/2、KA、UDP⇄TCP 自适应、统计）
- `NetCore`：进程级单例 + 引用计数 + JSON 分发 + USB 写入入口
- `Pairing`：扫码配对编解码（HOST / IP / PORT / 槽位），**扫描入口未接**

### 变更

- `LaserBridge` 只保留 USB 读写与断线重连，网络部分交给 `UartLink`；
  下行不再有独立「主控下行」通道，PC 直接发 `FA 5B` 原始字节槽
- `VisionUdpLink` 改为长帧 JSON 走非图传流，JSON 字段不变（上位机解析代码可沿用）；
  不再 bind 31002、不再广播 31001
- 图传端口 46000 → **47000**，图传控制继续用 TCP 47000（UDP/TCP 端口空间独立）
- `Settings` 新增 `netBatch` / `netReplay` / `netMode` / `netUdpPort` / `netTcpPort`
- 视觉开火优先走 `NetCore.uartWriter`（USB 持有者），避免再开 Transport 抢设备
- 停图传不再关闭视觉同步链路（旧实现 `stopVideo()` 里 stop 之后再也不重启）

### 删除 / 废弃

- UDP 8768、TCP 8767：并入非图传流；`LaserFecEncoder` 仅保留给自测
- TCP 8766（数据流 2）：删除
- 视觉 UDP 31001 / 31002：不再使用
- `SerialBridge` / `DataBridge` / `TcpChannel`：保留编译，**不要与新链路同时启动**，UI 更新后移除

### 待办

- 上位机按 `NETSTACK.md` §10 补齐：解包 / FEC 解码 / **KA 回显** / 去重 / 长帧重组
- UI：攒包滑杆、重放滑杆、UDP/TCP 模式开关、扫码入口
- USB 所有权统一到 `NetCore`（`MainViewModel` 仍会开机抢 CH343）

## [0.6.0] — 2026-11-08（数学基础驱动的视觉改进）

> 依据《传统视觉与深度学习视觉的数学基础》讲义（62 页）逐节落实：
> 每条改进都能指到对应章节，且都配了可量化的自测指标。
> 只改 APP 视觉链路，图传/HUD/协议不变。

### 新增模块

- `preprocess/Gaussian.kt`：可分离高斯（a = ⌈3σ⌉，核缓存，1D 剖面平滑）。
  依据 §4.2「可分离 / 3σ 截断 / 自卷积方差相加」。自测：自卷积与
  √(σ₁²+σ₂²) 相对误差 **0.03%**（要求 <5%）
- `preprocess/GuidedFilter.kt`：导向滤波，**O(1)/像素、与半径无关**。
  依据 §4.4/§4.5「双边非线性非移变、有梯度反转光晕，导向滤波用局部
  线性模型替代」。自测：平坦区 σ 12.2→5.9、边缘差 145 灰阶保留、
  输出无过冲、r=2 与 r=12 都保边
- `detect/SubpixelRect.kt`：最小外接矩形**亚像素**长/宽/中心。
  依据 §10.4 亚像素边缘 + §4.7.1 先平滑再差分。自测：真值 40.40×25.30
  的旋转矩形测得 **40.33×25.26**（误差 0.07/0.04px），轴对齐
  40.26×25.34（整数外接矩形误差 0.40px）
- `detect/Nms.kt`：IoU 贪心 NMS。依据 §11.2。自测：重叠双框只留高分、
  分离双框都保留
- `detect/StructureTensor.kt`：结构张量（λ1/λ2、相干度、主方向、
  双角平均）。依据 §7.4/§7.5。自测：单边缘相干度 1.000、平坦区判 FLAT、
  双角平均把 {1°,179°} 平均成 0°（算术平均会给 90°）

### 改进

- **亚像素尺寸接入检测**：面板/圆靶尺寸改由亚像素精定位给出。
  8m 处 120mm 面板只有 7.5px，整数矩形 ±0.5~1px 就是 7~13% 测距误差，
  现在降到 ~2%。开火链路因此首次可以判断"这一炮的测距够不够准"
- **测距不确定度传播**（`Pinhole.distanceSigma`，§1.2 一阶近似）：
  σ_d = (d/p)·σ_p，即**相对测距误差 = 相对像素尺寸误差**；
  8m 处 σ≈530mm、2m 处 σ≈33mm，绝对误差随 d² 增长
- **视觉/雷达逆方差加权融合**（`Pinhole.fuse`，§1.7）：取代原来写死的
  `0.7·雷达 + 0.3·视觉`。谁准听谁的，融合后 σ 必小于任一路
  （自测：8000±800mm 视觉 + 7600±76mm 雷达 → 7604±76mm，雷达权重 0.99）
- **开火决策引入置信度**（`FireController`）：σ_d/d > 25% 直接拒绝击发并
  给出原因；`FireCommand` 新增 `distSigmaMm` / `radarWeight`
- **开火角度容差修正**：原来拿"含弹道补偿的绝对俯仰角"去比 1.5° 容差，
  远距离补偿本身就有 3°，导致永远超差判不出发射。改为判目标偏角，
  补偿量归入前馈
- **色相环形运算**（`Hsv`，§2.6）：掩码判定改为环形距离，新增
  `hueMean`（向量平均）/`hueDistance`/`hueConcentration`。
  自测：{359°,1°} 平均得 0°（算术平均会得 180° 青绿）
- **卡尔曼 NIS 软门控**（`KalmanFilterCV`，§1.7/§9）：马氏距离² 超过
  χ²₂ 99% 分位 9.21 时按 d²/9.21 膨胀 R。自测：注入 400px 离群观测，
  轨迹只移动 **3.3px**（无门控时约 150px），且门控后仍能跟住正常目标
- **组朝向双角平均**（§7.5.3）：4 面板朝向不再算术平均（会在 ±90° 跳变），
  改为 (cos2θ, sin2θ) 平均
- **双侧 LUT 加速**：双边滤波值域权重改成 256 项查表（§2.7 8 位量化），
  内层 exp 调用归零
- **叠加显示**：检测框标注改为 `距离±1σ 偏航角`，高地靶画出朝向线，
  追踪标注带 `σ` 与 NIS 门控 `!` 标记

### 自测

| 套件 | 结果 |
|---|---|
| `SelftestMath.kt`（新增） | **49 / 49** |
| `SelftestDetect.kt`（回归） | 36 / 36 |
| `preprocess/Selftest.kt`（回归） | 7 / 7 |

### 已知限制

- 亚像素精定位依赖边缘对比度（`MIN_CONTRAST=20`），强逆光/严重失焦时
  自动回退整数矩形（不会变差，也不会变准）
- 雷达仍未接入，`radarDistanceMm` 传 -1 时融合自动退化为纯视觉
- 视觉结果 UDP 31001 发送端仍未实现（APP 侧待办）

## [0.5.1] — 2026-10-24（笔记本 HUD：USB 手柄操控）

> 仅改电脑 HUD 侧（pc_hud/），APP 无改动、APK 不变。操控输入从键鼠
> FPS 云台改为 **USB 游戏手柄**（用户提供有线手柄，PS/XInput 布局）。

### 变更（pc_hud/）

- 新增 `warhud/gamepad.py`：pygame/SDL 手柄轮询（100Hz），
  死区 0.12 + 指数响应曲线、USB 热插拔退避重连、无手柄静默降级键鼠；
  扳机支持按钮/模拟轴两种硬件形态；`gamepad_map` 覆盖序号
- 映射：左摇杆/十字键 → 底盘平移（800mm/s 满格）；右摇杆 → 云台
  角速度积分（90°/s 满格，LT 微瞄 ×0.35）；RT → 开火边沿 + 准星闪光；
  A → 自动开火开关；B → 切换追踪目标（高地/基地）；X → 检测叠加显隐；
  Y → 设置面板；START → 计时暂停；SELECT → 状态面板显隐
- `main_window.py`：`_tick` 接入手柄（连续量积分 + 边沿动作队列），
  顶栏手柄状态标签，掉线自动清底盘指令；键鼠保留为后备
- `overlay.py`：连接状态条加「手柄」灯，开火闪光，暂停指示，
  按键提示更新；`show_detect`/`show_panel` 显隐开关
- `config.py`：7 项手柄默认参数 + `gamepad_map`
- 自测：gamepad 19/19（MockSource）、smoke 20/20（含手柄注入、
  掉线降级）、protocol 13/13 不变
- 文档：pc_hud/README.md 补手柄映射表 + 「手机画面传到电脑」
  操作步骤（组网/查 IP/端口对齐 31000/编码 H.264/防火墙/排障）；
  PROTOCOL.md 输入源改手柄映射

### 已知问题

- 视觉结果 UDP 31001 发送端仍未实现（APP 侧待办），视频链路可用、
  检测框叠加待手机端补齐

## [0.5.0] — 2026-10-22（60fps 整合 + 笔记本操控 HUD）

> 本版汇集 10-20 ~ 10-22 三条线的全部工作：图传线（合作者延迟优化 + RTP 修复 +
> 60fps 解锁整合）、视觉线（数据集驱动的检测改进 + 第二码流 + 开火下发 + 叠加 UI）、
> 新增电脑端（笔记本操控 HUD + MC mod 任务书）。

### 新增（60fps 实验档，整合合作者高帧率研究）

合作者逆向荣耀相机 dex 解锁 1080p60/720p120 并以 Camera60Test 实测：
**HAL 超表接受 `[60,60]`**（设备 AE 表通常只报到 [30,30]）。整合为：

- `CameraStreamer.caps()`：帧率档 15/24/30 → **15/24/30/60**；60 档准入放宽为
  「最高显式固定档 ≥30 即列出」（超表尝试）
- **小米适配**（本机载体为小米，非荣耀）：
  - 厂商私有 tag 分支：仅荣耀下发 `com.hihonor.capture.metadata.hw-video-fps=60`；
    小米/HyperOS 对第三方 Camera2 的 fps 限制更宽松，超表请求通常直接被 HAL 接受，
    其余厂商无公开记录 tag 一律跳过（反射失败无害）
  - `onConfigureFailed` 兜底：60fps 被 HAL 拒绝时自动回退 30fps 重试
    （重建 sender 帧率参数，编码器/surface 不动，秒级恢复；`fpsFallbackTried` 防死循环）
  - HAL 实际 fps range 回读日志（CaptureResult.CONTROL_AE_TARGET_FPS_RANGE）：
    请求 60 实际给多少一看便知
- 720p120 高速会话（`createConstrainedHighSpeedCaptureSession`）**未整合**：
  与图传三 surface（编码器+预览+视觉）架构冲突且 API 30 起 deprecated，
  参考 Camera60Test `startHighSpeedRecording` 留待办

### 改进（端到端延迟诊断与低延迟优化，合作者线）

实测设备 HAL 在途 8 帧（≈264ms @30fps）是延迟大头：

- App 侧（CameraStreamer）：
  - **Stream Use Case**（API 33+）：VIDEO_CALL/PREVIEW 替代 TEMPLATE_RECORD 的
    VIDEO_RECORD 语义（官方明示 substantial lag）
  - 低延迟 ISP：NR/EDGE/TONEMAP=FAST + 视频防抖关（HIGH_QUALITY 多帧融合每项多背 1~2 帧）
  - HAL 管线深度量化：REQUEST_PIPELINE_MAX_DEPTH 上限 + CaptureResult 实际值（Byte 键）
  - 真实 applat：`nanoTime - ptsUs×1000`（旧值只测编码回调内部耗时）
  - 编码器延迟验证：KEY_LATENCY output format 实际值
- PC 侧（video_host.py）：
  - SO_RCVBUF 4MB（Win 默认 64KB，一帧 ~100KB 突发装不下→gap 丢包）
  - 写队列 `--write-q 3`（丢帧保延迟）
  - 事件驱动关键帧（组装超时/解码错误/突发丢包 → SS_RFI_REQUEST，Moonlight 同款，
    IDR 丢失恢复 2s → 约 1 帧）
  - 净积压速率判据（>0.3 帧/s 才判漂移，避免起播探测期误判）+ 退出延迟拆解报告

### 新增（笔记本操控 HUD，pc_hud/）

PyQt5 桌面程序（用户选定方案：PyQt 桌面 + 电脑本地叠加 + 设置双向同步 + WLAN 直连 ESP32）：

- `pc_hud/warhud/stream.py`：ffmpeg 子进程解码裸流（`-flags low_delay` +
  `udp://...?fifo_size=8388608&overrun_nonfatal=1`）→ RGB 帧管道
- `pc_hud/warhud/overlay.py`：War Thunder 风格 HUD——中央准星 + 弹道下坠刻度 +
  提前量标记（跟随卡尔曼速度）、检测框（绿高地/红基地）、追踪框 + 速度矢量、
  状态面板（电压/电流/温度/轮速）、弹药/计时/连接状态条
- `pc_hud/warhud/phonesync.py`：视觉结果 UDP 接收（31001）+ 设置双向同步
  （31002；手机 SharedPreferences 为权威源，电脑改→发手机→广播快照确认）
- `pc_hud/warhud/esp32.py`：WLAN 直连 ESP32-S3（TCP 31010 输入帧 10Hz /
  31011 遥测帧；fire 边沿触发，仅状态变化发包）
- `pc_hud/warhud/main_window.py`：鼠标捕获 FPS 云台控制（0.12°/px）+ Tab 设置面板
- 自测：`protocol.py` 13/13 + `smoke_test.py`（offscreen）13/13
- 帧格式见 `PROTOCOL.md`「电脑 HUD 协议」节；电控待办：ESP32 WLAN TCP server

### 改进（公开数据集驱动的检测管线）

基于 rmcv/armor 公开数据集（9123 张真实赛场图 / 15751 装甲板，CC-BY-4.0）
的评测结论：真实暗光下红/蓝目标 V 掉到 0.1-0.3、色相偏橙，原 HSV 阈值在
真实图上覆盖率仅 2.4%。

- **`vision/preprocess/VNormalize.kt`（新）**：V 通道 CLAHE 归一化
  （8×8 分块、clip=2.0×均值、CDF 映射表、块间双线性插值、RGB 按 V 等比例缩放）。
  单一 object 无 native 依赖，实测 V 提升 17.2%、H 漂移 0.4°。设置项
  `v_normalize`（默认开）经 `VisionPipeline` 传入两个检测器
- **`vision/detect/Hsv.kt`**：红色掩码 345-15/S≥0.40/V≥0.30 →
  **345-40 回绕/S≥0.45/V≥0.12**（与公开数据基准配置逐项一致）；
  新增蓝色掩码预置（195-270/S≥0.40/V≥0.15，狼牙暂无蓝目标，备用）
- **`vision/detect/TargetDetector.kt`**：
  - 基地靶检测增加闭运算（open → open+close）：公开数据集上断裂/带孔洞的
    红色掩码会被圆形度判据误拒（合成断裂圆 5 碎片 → 合并为 1 圆检出）
  - 几何分析改用 `MinAreaRect`（旋转卡壳）：轴对齐外接框把倾斜目标长边
    估大 8-15%（实测 30° 旋转面板 60px 目标，bbox 65px vs minRect 60px）
  - `scaledMinArea()`：最小连通域面积随分辨率缩放（640×480→30，
    1440×1080→103），修复大图漏检远处小目标
  - `detectHighland/detectBase` 新增 `normalizeV` 参数（默认 true）
- **`vision/detect/Components.kt`**：Blob 增加像素列表（供最小外接矩形），
  共享 scratch 缓冲 + ThreadLocal 复用，PIXEL_CAP=20000 防巨型连通域
- **自测**：`SelftestDetect.kt` 11/11 → **36/36**（新增暗红圆旧阈值漏检
  复现、阈值边缘暗红圆 CLAHE 救回、断裂圆合并、旋转面板 minAreaRect 精度、
  minArea 缩放、CLAHE 单元、红圆场景不误检高地靶）；预处理自测 7/7 保持
- 构建：修复仓库缺失的 gradle wrapper jar（清单补 Main-Class）

### 修复（整合合作者更新）

- **RTP 时间戳 1000 倍 bug**（`GameStream.rtpTimestamp`）：`×90/1e6` 应为
  `×90000/1e6`（RTP 时钟 90kHz）。旧值 30fps 帧间隔只得 2 tick（应 3000），
  上位机反推帧率会算出 30000fps；任何按 RTP ts 做时钟同步的客户端
  （Moonlight 等）都会被带崩
- **video_host.py 四项修复**（电脑端，APK 不动）：
  1. `vq=302KBKB` 显示残留：`\r` 覆盖时新行短于旧行会留尾巴，
     改为按终端实际宽度补齐（CJK 全角按 2 列），不用 ANSI `\x1b[K`
     （conhost 无 VT 模式会原样打出转义序列）
  2. vq 从累计峰值改当前值（每秒刷新看趋势），峰值单独进退出报告
     并换算毫秒（302KB @5742kbps ≈ 431ms），注明不代表播放延迟
  3. 新增 `dec=`（解码器每秒实际解出帧数，showinfo 累计差值）与
     「净积压 = 累计送出 − 累计解码」退出报告；结论行自适应
     （积压建议加大 --fps-boost，fd>0 建议调小，正常才说节奏匹配）
  4. ffplay 猝死检测：每秒检查进程状态，死了立刻停并打印退出码
     （原来主循环会傻傻继续收包计数）

### 新增（视觉独立第二码流）

- **视觉分析走独立第二条 Camera2 会话**（`VisionCamera`）：
  - 图传 session 只含编码器 + 预览 Surface，**码流完全不受视觉影响**
  - 视觉 session 在同一 CameraDevice 上自建 CaptureSession，独立
    ImageReader（YUV_420_888）+ 独立帧率（默认 15fps，可低于图传）
  - 传感器输出帧按两 session 各自请求节奏分发，互不阻塞
  - 帧回调暴露原始 YUV Image：纯 Kotlin 管线经 `yuv420ToRgb` 转 RGB；
    OpenCV 接入时可直接用 YUV 平面构造 Mat
- 移除旧的共享会话方案（VisionFrameSource / Config.visionSurface）
- 停止顺序：先停视觉会话（依赖 device），再停图传（close device）

### 新增（开火下发 + 检测叠加 UI）

- **开火指令串口下发**：`MainViewModel.sendVisionCommand()` 经 USB
  （OTG-CH343）直连下位机发送 FireController 序列化帧；WLAN 降级时不发
  （开火延迟敏感不走网络）
- **本地预览 + 检测叠加**：主界面新增预览区（SurfaceView），
  `VisionOverlayView` 绘制检测框（绿=高地靶/红=基地靶）、追踪框（黄，
  含速度矢量）、准星 + 开火容差圈、开火状态文本
- 图传启动时自动接入预览 Surface（surface 有效时）

### 已知限制

- 目标物理尺寸（高地靶面板 120mm、基地靶 150mm）为估值，需实机标定
- 相机内参按典型广角 hFov=65° 估算，精确值需棋盘格标定
- 红外雷达数据未接入，FireController 的雷达融合分支待启用
- 开火指令帧格式（0xFA 0xAF）为视觉专用子协议，需与电控核对后
  并入主协议（0xA5 0x5A + CRC16）

## [0.4.0] — 2026-10-19（车载视觉决策转型）

### 新增（车载视觉决策转型）

**APP 定位转变**：从「机器人遥控 HMI」改为**放置在机器人上的车载视觉决策 APP**
（输入手机摄像头画面，做图像识别、视觉处理、系统决策）。显示名改为「狼牙视觉」。

**设置界面（需求 1）**
- 新增第三屏「视觉功能设置」：图像预处理（去模糊/平滑/去辉光）、目标检测
  （高地靶/基地靶）、目标追踪（卡尔曼）、自动开火、导航（占位）全部可开关
- 检测频率可调（每 N 帧处理一次，1-30）
- 状态栏遮挡防护：ScrollView + `applySystemBarsInsets()` 按实测系统栏 inset
  加 padding，所有按钮可点；开关行整行可点击

**图像预处理管线（需求 2，核心）**
- `vision/preprocess/Deblur.kt`：维纳非盲反卷积去模糊（radix-2 FFT，
  运动模糊核参数化，核中心对齐 (0,0) 修复了频域相位偏移 bug）
- `vision/preprocess/Smoothing.kt`：双边滤波保边平滑（可分离两遍近似）
- `vision/preprocess/Deglare.kt`：去辉光/抗强光干扰（过曝检测 + 邻域修复 +
  大光斑全局均值兜底）
- 自测 7/7 通过：维纳 MAE=5.65、边缘梯度 50→126 恢复；双边方差 35.4→1.7
  且边缘保留；去辉光光斑修复/非过曝区不变/全过曝兜底全过

**目标检测框架（需求 3）**
- `vision/detect/Hsv.kt`：RGB→HSV + 颜色掩码（绿=高地靶、红=基地靶，支持跨 0 回绕）
- `vision/detect/Morphology.kt`：3×3 腐蚀/膨胀/开/闭运算
- `vision/detect/Components.kt`：8 邻接连通域标记（扫描线 flood fill）
- `vision/detect/MinAreaRect.kt`：旋转卡壳最小外接矩形（凸包 + 卡壳）
- `vision/detect/TargetDetector.kt`：高地靶（绿色面板几何过滤 + 空间聚类）/
  基地靶（红色圆形度过滤）检测，含针孔测距测角
- `vision/track/KalmanFilterCV.kt`：CV 模型卡尔曼滤波（移植 rm_selection
  kf_core.py，Joseph 形式更新）
- `vision/solve/Pinhole.kt`：针孔测距（distance = focal×real/pixel）、
  测角、FOV 焦距估算、弹道俯仰补偿

**自动开火框架（需求 4）**
- `vision/decide/FireController.kt`：弹道解算（距离→初速→摩擦轮 RPM）、
  角度容差开火决策、冷却控制、红外雷达融合接口预留、串口帧序列化
- `vision/nav/Navigation.kt`：导航占位（等机械组完成机器人框架后开工）

**主管线**
- `vision/VisionPipeline.kt`：串联 预处理→检测→追踪→决策，按设置开关
  选择性启用，按 detectEveryNFrames 节流，性能预算 640×480 约 10fps

### 变更

- `strings.xml`：app_name → 「狼牙视觉」
- `activity_main.xml`：标题改「狼牙视觉」，新增「视觉设置」入口按钮
- `MainActivity.kt`：新增视觉设置界面跳转
- `AndroidManifest.xml`：注册 VisionSettingsActivity

### 修复

- 维纳反卷积核对齐：模糊核原先画在图像中心导致频域半幅相位偏移，
  反卷积结果全错（MAE=138）；改为以 (0,0) 为中心绘制后 MAE=5.65

### 已知限制

- 目标物理尺寸（高地靶面板 120mm、基地靶 150mm）为估值，需实机标定
- 相机内参按典型广角 hFov=65° 估算，精确值需棋盘格标定
- 红外雷达数据未接入，FireController 的雷达融合分支待启用
- 视觉管线尚未接入 CameraStreamer 帧源（ImageReader Surface 预留），
  需在 CameraStreamer.Config 加预览 Surface 后接线

## [0.3.0] — 2026-10（合作者版本，已合并）

### 新增

- 网络方向统一为「电脑监听、手机主动连接」（TcpChannel 自动重连）
- GameStreamSender 线程模型：MediaCodec 回调线程只做 buffer 拷贝+入队，
  独立 gs-sender 线程做组包+RS+pacing
- 帧级 pacing、丢帧策略（队列容量 2，IDR 保关键帧）
- EOF 只标最后一个数据分片（对齐 Sunshine）
- HEVC 参数集每个 IDR 重拼（repeatCsd 三档）
- 丢帧后补关键帧（节流 300ms）+ IDR 前临时抬码率 60%
- 固定帧率档 15/24/30
- 设置记忆（Settings.kt，SharedPreferences）
- 状态栏适配（UiExt.kt applySystemBarsInsets）

### 修复

- GameStream FEC：Cauchy MDS 矩阵、多块分片序号、短帧头偏移修正
  （22/22 自测 + Kotlin/Python 交叉验证逐字节一致）
