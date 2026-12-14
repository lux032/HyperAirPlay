# Proposal

## Why

当前 AirPlay 2 实时音频推流链路在日常使用中仍会较频繁出现爆音（咔哒声）与卡顿（短暂停顿）。根本原因集中在本地抖动缓冲过窄且欠载/溢出采用硬跳零与硬截断、8ms 实时 RTP 推流线程同步回调 JVM/Binder 易被 GC 阻塞、多音轨并发结束误触发中途 `RTSP FLUSH`、以及默认 280ms 协议延迟与 Wi-Fi `AC_VO` 队列余量偏紧。

## What Changes

- 重构本地环形缓冲与抖动吸收策略：增加起播/冲洗后 24ms 预热与静默保留余量、将稳态 1:1 透传区间扩展为进入 20/52ms（退出滞回 32/36ms）的滞回死区、引入人耳不可察的 ±0.15% 微速漂移校正（退出时单包精准收敛归零）、以及欠载/归零边界平滑淡出淡入与 112ms 溢出 64 帧交叉淡变，显著缓解阶跃爆音。
- 将 JNI 状态/遥测/日志回调从 8ms 实时推流线程解耦至独立常驻 JVM 回调线程，使用单调会话 ID 过滤过时终态、串行化启停生命周期、采用非阻塞管道 + `eventfd`/`poll` 保证停机即时唤醒、提升音频线程调度优先级与管道容量（16KB），并对内置 440Hz 测试音按单调时钟 7.98ms 限速供数。
- 优化音频热路径与网络传输：字节对齐 ALAC 打包写入栈缓冲、会话级预初始化 ChaCha20-Poly1305 音频加密（含密钥校验与显式失败上报）、起播预留重传槽与临时缓冲容量、栈数组 `poll`、音频 UDP 128KB 请求缓冲与 `AC_VI`（DSCP AF41）WMM QoS 标记、以及推流期间将 mDNS 周期轮询降至 25s（低于 30s 最小 TTL）。
- 收敛中途 `FLUSH` 触发与失败处理策略：移除 `AudioPlaybackCallback` 触发与次级并发音轨误触，新安装（无已保存偏好时）默认关闭 `RTSP FLUSH` 且关闭时不再排空本地缓冲；为所有中途 `FLUSH`（手动及弱网升档）增加 3s 超时与非 2xx 失败收敛，防止 RTP 永久停发。
- 将默认实时目标延迟提升至实测稳定的 `350ms`（自适应升档上限 `500ms`，独立于 UI 切视频清尾开关），并在伴侣应用提供 `低延迟 280ms / 均衡 350ms / 稳流 500ms` 缓冲预设（同步作用于手动测试入口缺省值）及 `重传 / 欠载 / 裁剪` 实时遥测计数。

## Capabilities

### New Capabilities

（无新增独立能力，全部作为既有能力的规格增量变更。）

### Modified Capabilities

- `audio-capture-streaming`: 用 24ms 预热 + 20–52ms 滞回弹性抖动缓冲与平滑淡变替换原有的 ≤30ms 窄缓冲要求；将默认实时协议目标延迟调整为 350ms（自适应上限 500ms）并明确推流线程解耦与中途 `FLUSH` 失败收敛；新增防误触的中途 `FLUSH` 抑制要求。
- `companion-app`: 在状态与校准界面增加持久化缓冲延迟档位选择（含无显式参数时的测试入口缺省）、无既有偏好时默认关闭的 `RTSP FLUSH` 开关以及网络重传与本地欠载/裁剪诊断遥测展示。
- `airplay-discovery`: 要求在音频推流活跃期间将周期性 mDNS 组播轮询收敛至低于设备最小 TTL（30s）的 25s 间隔，在减少 Wi-Fi 组播抖动的同时避免非固定设备列表空窗。

## Impact

- Native C++ 引擎：`app/src/main/cpp/hyperairplay_jni.cpp`、`app/src/main/cpp/airplay2-sender-cpp/src/{airplay_crypto.h,airplay_crypto.cpp,raop_loop.cpp,raop_sender.h,raop_sender.cpp}`
- Kotlin 引擎/服务/UI/Hook：`AirPlayMath.kt`、`AirPlayNativeEngine.kt`、`HyperAirPlayCoordinator.kt`、`MdnsDiscoveryClient.kt`、`AvSyncHook.kt`、`MainActivity.kt`、`activity_main.xml`
- 单元测试：`AirPlayMathTest.kt`
- 保持既有 Sonos Five AirPlay 2 握手请求顺序、中途 `FLUSH` 等待 `200 OK` 后再发 `0x80` SYNC 恢复 RTP、以及 HyperOS/MIUI GreezeManager 防冻结保活机制不变。
