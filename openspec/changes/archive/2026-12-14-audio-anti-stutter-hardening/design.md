# Design

## Context

参见 `proposal.md` 中的问题背景。当前系统通过 `com.milink.service` 中的 `AudioPolicy` 回环采集 44.1kHz 16-bit 立体声 PCM（经 `r_submix` 虚拟 HAL 约每 20–23ms 突发输出 ~1024 帧），经匿名管道送入伴侣应用原生引擎的 SPSC 环形缓冲，再由 `RaopLoop` 线程以 352 帧 / 7.98ms 节拍打包为未压缩 ALAC 并以 ChaCha20-Poly1305 加密通过 UDP 发送至 AirPlay 2 音箱（目标验证设备为小米 15 HyperOS 4.0 + Sonos Five AirPlay 2.7.1）。

必须严格维持以下已验证不变量：
- Sonos Five AirPlay 2 实时流握手顺序：依次发出 `GET /info -> SETUP (session, NTP) -> 异步发起 Event TCP 连接 -> SETUP (stream, type=0x60, ct=2 ALAC) -> SET_PARAMETER volume -> 单次 0x90 SYNC -> SET_PARAMETER progress -> SET_PARAMETER mlit -> RECORD -> POST /feedback`，在收到 `RECORD 200 OK` 后发送 `FLUSH`，并在收到 `FLUSH 200 OK` 后再启动 RTP pacer。
- 中途 `RTSP FLUSH`（含手动清尾与弱网自适应升档）必须暂停 RTP pacer 与周期性 SYNC 直到收到匹配 `CSeq` 的精确 `200 OK`，随后重新锚定 `startTs_`/`clockStart_` 并发送 `0x80` SYNC 恢复推流；若被拒、状态码/CSeq 异常或 3 秒超时则走 `fail_()` 终止会话并向上层传递真实失败原因，避免界面显示推流却永久无包。
- HyperOS / MIUI 14 `GreezeManager` 防冻结策略（`PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` + 零电平 `AudioTrack.MODE_STREAM`）。

## Goals / Non-Goals

**Goals:**
- 显著减少由本地缓冲窗口过窄、静默排空与硬跳零/硬裁剪引起的周期性爆音。
- 隔离 8ms 实时推流线程与 ART JVM / Binder IPC，并消除并发启停、切设备旧终态回流及阻塞管道读导致的停机卡死。
- 消除由次级音轨结束误触发 `RTSP FLUSH` 造成的播放中断。
- 提供更稳健的默认缓冲余量（350ms）与可观测的本地欠载/裁剪遥测指标，便于区分本地抖动与网络丢包。

**Non-Goals:**
- 不改变 AirPlay 2 HAP 配对、控制通道加密或 Sonos Five 握手状态机顺序，也暂不新增大缓冲模式（type `0x67`）重试路径（沿用既有实时流实现）。
- 不实现有损压缩或预测型 ALAC 编码器（保持未压缩 ALAC 帧以最低 CPU 延迟确保无损音质）。
- 不修改 `PrivilegedAudioCapturer` 的 `AudioPolicy` 回环路由策略或系统音量桥接逻辑。

## Decisions

### 1. 本地抖动缓冲窗口与无爆音平滑策略
- **选择**：采用「24ms（3 块）起播/冲洗预热与静默保留 + 进入 20/52ms（2.5/6.5 块）、退出 32/36ms（4.0/4.5 块）的滞回 1:1 死区 + ±0.15% 微速线性漂移校正（退出时按剩余小数相位 `1.0 ± rem/352` 单包精准归零）+ 112ms（14 块）硬上限 64 帧交叉淡变回 40ms（5 块）+ 全双声道检测的 32–64 帧欠载/全零前缀淡出与跨包连续的 64 帧起音淡入」。
- **理由**：`r_submix` 20–23ms 突发导致环形缓冲存在约 3 块锯齿波动，原先 4 块（32ms）上限几乎无余量。扩宽滞回死区可吸收正常 HAL 突发与系统调度抖动；微速漂移（~2.6 音分，人耳不可察）平滑收敛长期时钟微漂或短暂堆积，且单包归零步长（最坏 `0.5/352 = 0.142% < 0.15%`）杜绝退出相位振荡；全立体声逐帧检测避免漏判纯右声道或包内晚到起音。本地缓冲增量由 `localPipeLatencyMs` 实时上报 `AvSyncHook` 自动补偿音画同步。
- **替代方案**：固定大缓冲但不做漂移校正（长期时钟漂移最终仍会硬截断爆音）；全程重采样（增加无谓音染与 CPU）。

### 2. JNI 生命周期串行化、异步回调隔离与可唤醒管道读
- **选择**：
  - 在 `SessionContext` 中增加常驻 JVM 的异步 `callbackThread`（启动时同步等待 `AttachCurrentThread` 就绪，自然结束时由 `loopThread` 通知排空退出，批内先交付待发遥测再交付终态），以 `g_lifecycleMu` 与 Kotlin `lifecycleLock` 串行化启停/切换，并用单调 `sessionId` 在 Kotlin `stateLock` 及协调器单线程 `sessionEventExecutor` 入口双重过滤旧会话过时状态/遥测，避免跨代清理新设备保活与校准；自然终态通过独立 `reclaimExecutor` 异步调用 `nativeReclaimEndedSession(sessionId)` 立即回收退出线程、FD 与 JNI 全局引用；`RemoteCallbackList` 三路广播以 `bridgeBroadcastLock` 串行化保护。
  - `loopThread` 与 `producerThread` 仅在启动时一次性调用 `android.os.Process.setThreadPriority(-19)`（失败时回退 `setpriority` 并记录实际 nice）后立即 detach，避开 ART GC STW 停顿；线程创建异常纳入统一回滚。
  - 管道读端设为 `O_NONBLOCK` 并配合独立 `eventfd` 执行 `poll()`，停止时先唤醒并等待 `producerThread` 退出后再关闭 FD；内置 440Hz 测试音按 `steady_clock` 以 352/44100 s 节拍供数（精确 4 块 ~32ms 预填、追赶限幅、仅在成功入队时提交相位）。
- **理由**：彻底消除旧会话 `IDLE` 清空新设备保活、并发启停悬空引用、Linux 跨线程 `close(2)` 不唤醒阻塞 `read(2)` 以及测试音灌满缓冲自触发裁剪四类缺陷。

### 3. 音频热路径预留缓冲 + UDP QoS 标记
- **选择**：会话级预初始化 `ChaCha20Poly1305AudioCipher`（SETUP 阶段校验密钥，加密失败直接终止会话不发残包）、字节对齐快速 ALAC 写入栈缓冲、起播时预 `reserve` `backlog_`（1452B/槽，即 `12 + 1408 + 32`）、`inBuf_` 与 `xfadeTail_`、`RaopLoop::pump()` 使用栈 `std::array`；音频 UDP 请求 `SO_SNDBUF=128KB` 与 DSCP AF41 (`0x88` -> 典型 `AC_VI` 映射)，Timing/Control 小包维持 DSCP EF (`0xB8`)；每拍追赶突发上限由 16 降至 6。
- **理由**：消除每 8ms 音频包的常规堆分配与重复密钥初始化；1440B 音频流标记 AF41 更符合 Wi-Fi 媒体聚合队列特性（实际内核缓冲与 WMM 队列由厂商驱动/路由决定，需在真机复测确认）。

### 4. 中途 `FLUSH` 收敛、3s 看门狗与默认 350ms 缓冲档位
- **选择**：无既有用户偏好时默认关闭 `RTSP FLUSH`（`KEY_RTSP_FLUSH_ENABLED = false`），移除 `AudioPlaybackCallback` 的本地/网络 `FLUSH` 触发，并在 `AvSyncHook` 中仅当同进程无其他活跃播放音轨时才发送 `ACTION_AUDIO_FLUSH`；`nativeFlush(true)` 仅在 `loopThread` 确认 `sender.flushStream(true)` 接纳后才通知生产者排空管道，避免控制通道忙时误丢管道 PCM；手动 `FLUSH` 与弱网自适应升档共用 `awaitingMidStreamFlush_`、待确认期暂停周期 SYNC、`CSeq` + 精确 `200 OK` 校验及 3s `flushTimeout_`，异常均走 `fail_()` 并透传具体失败原因。默认目标延迟调至 `350ms`（三档 280/350/500ms 持久化，弱网自适应升档上限 `500ms` 且独立于 UI `RTSP FLUSH` 开关）。
- **理由**：350ms 为小米 15 + Sonos Five 已验证无卡顿甜点值；防止次级音效打断主媒体，也防止中途 `FLUSH` 无回包时静默死流。注：当用户显式开启 `RTSP FLUSH` 且跨两个不同进程同时播放（未 Hook 的音乐应用 + 已勾选 Hook 作用域的视频应用内超 500ms 预览音轨暂停）时，进程内 Hook 无法感知另一进程主媒体，建议仅在纯刷短视频场景开启该开关。

### 5. 推流期降频 mDNS（25s）与抑制无效通知/卡片刷新
- **选择**：进入 `STREAMING` 后通过单一调度锁将 `MdnsDiscoveryClient` 周期轮询由 10–15s 降频至 **25s**（低于设备注册表 30s 最小 TTL），并基于 `lastQueryUptimeMs` 计算切档后的剩余首发延迟、跳过无周期变化的重复重排；`HyperAirPlayCoordinator` 的 `stateKey` 以协议延迟而非 10ms 级本地管道波动触发通知与妙播广播，通知文本同步明确展示协议延迟；`MainActivity` 对设备卡片全部展示字段做键值去重。
- **理由**：降低推流期 Wi-Fi 组播频率与 Binder/UI 抖动，同时避免非固定在线设备因 30s TTL 周期性从列表消失。

## Risks / Trade-offs

- [本地稳态缓冲由 ~16ms 增至 ~32–40ms（替换原 ≤30ms 本地缓冲约束）] → `localPipeLatencyMs` 遥测包含 `ring + stagedInputFrames`，`AvSyncHook` 实时自动补偿音画同步。
- [默认协议延迟由 280ms 增至 350ms，短视频滑屏尾音略长 70ms] → 提供「低延迟 280ms」档位与「RTSP FLUSH」开关按需切换。
- [弱网自适应升档（独立于 UI `RTSP FLUSH` 开关）会触发一次中途 `FLUSH`] → 仅在 5 秒内收到 ≥4 次重传请求且距上次升档 ≥15 秒时按 +75ms 步进至最高 500ms，并带 3s 超时与非 2xx 失败收敛保护。
- [Android CMake 关闭了原生测试目标] → 当前通过 Gradle 单测与 arm64-v8a NDK 编译验证，需在小米 15 + Sonos Five 真机复测验证 WMM 队列、弱网升档、切设备与保活表现。
