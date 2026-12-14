# Tasks

## 1. Native C++ 抖动缓冲、无爆音过渡与热路径优化

- [x] 1.1 在 `airplay_crypto.h/.cpp` 新增会话级复用 `ChaCha20Poly1305AudioCipher`，在 `raop_sender.cpp` 替换逐比特 ALAC 编码为字节对齐栈缓冲打包，起播预留 `backlog_`/`inBuf_`/`xfadeTail_` 容量，并在 SETUP 校验密钥及加密失败时安全终止会话；验证 `:app:buildCMakeDebug[arm64-v8a]` 编译通过
- [x] 1.2 重构 `raop_sender.h/.cpp` 的 `fillFrames_()`、`applyCrossfadeAndRamps_()`、`drainSilentRing_()` 与 `flushStream()`：实现 24ms 起播/静默预热、进入 20/52ms（退出 32/36ms）滞回 1:1 死区、±0.15% 微速漂移校正与退出单包精准归零、全双声道静音/起音检测与跨包连续 64 帧淡入及全零前缀淡出、112ms 硬上限 64 帧交叉淡变回 40ms，以及先判协议可发再清本地缓冲的 `flushStream(true)`；验证原生库编译通过
- [x] 1.3 在 `raop_sender.h/.cpp` 为手动与自适应升档中途 `FLUSH` 补齐 3 秒 `flushTimeout_` 看门狗、等待期暂停周期 SYNC、`CSeq` + 精确 `200 OK` 校验、非 200/超时失败收敛并透传 `lastError()`，将追赶突发上限调至 6 包、自适应延迟上限提至 500ms（+75ms 步进、15s 冷却）并收敛推流态高频控制帧日志；验证原生库编译通过

## 2. UDP QoS 与 JNI 生命周期/实时线程解耦

- [x] 2.1 在 `raop_loop.cpp` 将音频 UDP `SO_SNDBUF` 请求值提至 128KB、WMM QoS 标记调整为 DSCP AF41 (`0x88`)，并将 `pump()` 改用栈数组 `std::array`；验证 `:app:buildCMakeDebug[arm64-v8a]` 编译通过
- [x] 2.2 在 `hyperairplay_jni.cpp` 拆出独立常驻 JVM 的异步 `callbackThread`（带启动就绪等待与自然结束退出），以 `g_lifecycleMu` 串行化启停并补齐线程创建异常回滚与自然退出异步回收（`nativeReclaimEndedSession`），仅在 `sender.flushStream(true)` 接纳后才通知生产者排空管道，管道读端改用 `O_NONBLOCK` + `eventfd`/`poll()`，440Hz 测试音改为精确 4 块预填、追赶限幅且仅入队成功时提交相位，管道容量提至 16KB 并上报携带 `sessionId` 的状态（透传真实失败原因）与 6 参遥测；验证 JNI 编译与签名匹配 `AirPlayNativeEngine.kt`

## 3. 上层会话隔离、FLUSH 防误触、缓冲档位与流期降噪

- [x] 3.1 更新 `AirPlayMath.kt` 默认目标延迟为 `350ms` 及 `280/350/500ms` 预设常量，更新 `AirPlayNativeEngine.kt` 增加 `lifecycleLock` / `stateLock`、单调 `sessionId` 过滤与自然终态异步回收，更新 `AirPlayMathTest.kt` 并验证 `.\gradlew.bat testDebugUnitTest` 通过
- [x] 3.2 在 `HyperAirPlayCoordinator.kt` 引入单线程 `sessionEventExecutor` 串行化全部会话切换副作用（校准、固定设备、前台服务、妙播广播）并按 `sessionId` 过滤过时事件、以 `bridgeBroadcastLock` 串行化三路 `RemoteCallbackList` 广播；在 `HyperAirPlayCoordinator.kt` 与 `AvSyncHook.kt` 移除 `AudioPlaybackCallback` 的本地/网络 `FLUSH` 触发、同进程存在其他活跃音轨时抑制 Hook `FLUSH`、无既有偏好时默认关闭 `RTSP FLUSH`，并使前台通知文案与协议延迟 `stateKey` 口径一致
- [x] 3.3 在 `MdnsDiscoveryClient.kt` 以单锁串行管理周期任务、推流期降频至 25s 并按 `lastQueryUptimeMs` 剩余延迟安排切档首发（跳过无变化重排）；在 `MainActivity.kt` + `activity_main.xml` 新增缓冲策略预设按钮（并同步用于无显式参数的 `test_tone` Intent）、欠载/裁剪遥测展示与包含全部展示字段的设备列表渲染去重

## 4. 集成验证、审查与真机验收

- [x] 4.1 运行 `openspec validate "audio-anti-stutter-hardening" --strict` 与 `.\gradlew.bat testDebugUnitTest assembleDebug` 验证规格、全量单测、arm64-v8a NDK 编译与 Debug APK 打包成功
- [x] 4.2 通过 Codex 完成第三轮（终轮）只读复审并收口全部遗留项（同会话 `snapshotSeq` 保序、`stopPipeSessionIfActive` 防旧管道误杀新会话、严格 `FLUSH CSeq`、空管道唤醒清理、启动全量 RAII 回滚、跨包淡入重武装），随后在小米 15（HyperOS 4.0，实测 `nice=-19`、`underrun=0 trim=0 retx=0`）与小米平板 6 Pro（MIUI 14）+ Sonos Five 真机复测确认爆音卡顿显著改善

## Workflow follow-up

- 完成 Codex 复审与真机验证后执行 `openspec archive audio-anti-stutter-hardening` 归档变更并同步主规格。
