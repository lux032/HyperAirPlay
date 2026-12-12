# Design

## Context

动机与业务目标见 [proposal.md](proposal.md)。本设计基于对目标真机与系统组件的实测分析：

- **目标设备与系统**：小米 15（`24129PN74C` / `dada`），澎湃OS 4.0（`OS4.0.5.0.XOCCNXM`），Android 17（API 37），已部署 **KernelSU + Zygisk Next + Vector（兼容 Xposed/LSPosed Hook 框架）**。
- **系统服务实测结构**：
  - `com.milink.service`（`/product/app/MiLinkOS4Cn/MiLinkOS4Cn.apk`，v`18.2.0.12`）是澎湃OS 音频流转的唯一服务端，控制中心媒体卡片与音量条妙播抽屉（`miui.systemui.plugin`，`volume_panel_support_miplay=1`）均通过无混淆 AIDL 接口 `IMiPlayAudioService` 与其通信。
  - `com.milink.service` 已由系统默认授予 `MODIFY_AUDIO_ROUTING`、`CAPTURE_AUDIO_OUTPUT`、`INTERNET`、`CHANGE_WIFI_MULTICAST_STATE` 与 `MEDIA_CONTENT_CONTROL`，且实测其内部（`classes2.dex` `Lge/u;`）自身亦使用 `AudioPolicy` + `AudioMixingRule$Builder` + `AudioMix$Builder` + `remote_submix` 捕获系统音频，验证了 Android 17 上该路径的原生可用性。
- **实测目标音箱（局域网）与视频 App**：
  - Sonos Five（示例端口 `7000`）：`protovers=1.1`、`srcvers=366.0`、`acl=0`、`flags=0x4`、`et=0,4`、`cn=0,1`（PCM & ALAC）、`ft=0x445F8A00,0x801C340`（`0x0801C340445F8A00`，已解码确认同时支持 `SupportsAirPlayAudio`、`SupportsPTP`、`SupportsBufferedAudio` 与 `SupportsCoreUtilsTransientPairing`）。
  - 手机已安装主流视频应用：`com.google.android.youtube`（YouTube）、`com.ss.android.ugc.trill`（TikTok）、`tv.danmaku.bili`（B站）、`com.android.chrome`（Chrome）。
- **本地构建工具链**：OpenJDK 17、Android SDK（API 34–36、build-tools 35.0.0）、NDK `26.1.10909125`、CMake `3.22.1`，目标 ABI 仅需 `arm64-v8a`。

## Goals / Non-Goals

**Goals:**
- 系统服务侧仅 Hook `com.milink.service` 单一进程，不修改系统分区、不 Hook `com.android.systemui` 或 `miui.systemui.plugin`，最大化跨版本稳定性。
- 通过 `AudioPolicy` Loopback 实现零录屏弹窗、本机扬声器自动静音的系统媒体音频捕获，并将本地链路缓冲压缩至 ≤ 30ms。
- 通过“AirPlay 2 Realtime 低延迟流优先 + 视频 App `AudioTrack` 延迟补偿”双层架构，让 YouTube 长视频与 TikTok 短视频均达到零感知音画同步，同时保持短视频上下划切流跟手（~0.2s，接近蓝牙耳机体验）。
- 实现可独立验证的 AirPlay 2 推流引擎与清晰的双进程 IPC 边界，支持先在伴侣 App 中独立跑通 Sonos Five 测试音，再联调小米妙播注入与视频音画同步。
- 保证异常断连或切换回本机/蓝牙时，音频路由、延迟补偿状态与系统状态 100% 干净恢复，不留死锁、永久静音或残留延迟。

**Non-Goals:**
- 不实现屏幕镜像（`VirtualDisplay` / H.264）或视频流转（`videoSelectStatus` 固定为未选中）。
- 不实现 AirPlay 2 多房间多目标同步播放（MVP 仅单活跃会话）。
- 不实现 HomeKit 家庭 PIN 码配对流程（仅支持开放免密 / HAP Transient 音箱）。
- 不做旧版 AirPlay 1（仅 RAOP 无 AirPlay 2 特性位）接收端适配。

## Decisions

### 1. Hook 边界：聚焦 `com.milink.service` 的 5 个无混淆方法

**决策**：在 `com.milink.service` 中 Hook 以下 5 个无混淆接口，而完全不 Hook `SystemUI` / `MIUISystemUIPlugin`：

1. `MiPlayAudioService.<init>(Context)`：缓存服务单例与特权 `Context`，初始化本地桥接客户端。
2. `MiPlayAudioService.queryDeviceList(boolean, int)`：所有 V1/V2 查询与回调刷新最终汇聚于此。Hook `after` 阶段将伴侣 App 同步过来的在线 AirPlay 2 设备构造成 `AudioDeviceTokenV2` 追加到返回列表；若当前有 AirPlay 2 设备处于选中/连接态，则将列表中 `DeviceInfo.isLocalSpeaker()`（`mType == 0`）对应条目的 `mDeviceSelectStatus` 置为未选中（`0`），防止控制中心出现双设备高亮。
3. `MiPlayAudioService.scanDevice()` / `scanDeviceV2(int)` / `stopScanDevice()`：转发扫描起停信号至伴侣 App；当伴侣 App 通知设备列表变化时，反射/直接调用 `MiPlayAudioService.onDeviceChange()` 主动刷新所有已注册的 `IMiPlayServiceCallback`（控制中心 + 音量条）。
4. `MiPlayAudioService.getCastState()`：当 AirPlay 2 活跃推流时返回 `1`（`CAST_CASTING`），否则走原逻辑。
5. `DeviceRecord$AudioDeviceControllerStub.selectDeviceWithType(int)` 与 `selectDeviceWithMetaData(int, MediaMetaData)`：在 `before` 阶段拦截原生设备（本机扬声器、蓝牙耳机、小米音箱）的选中动作；若当前 AirPlay 2 正在播放，立即同步停止 AirPlay 2 推流、注销 `AudioPolicy` 并向已注册的 `IDeviceChangeListener` 推送未选中状态，确保切走时零冲突。

**注入数据结构（实测字节码验证）**：
- `DeviceInfo(name, iconBitmap, mType = 1, extraBundle)`：`mType == 1` 使 `MiPlayExtentionsKt.isMiPlayDevice()` 为 `true`；`extraBundle` 写入：
  - `"miPlayDeviceType" = 4`（原生音箱图标 `ic_miplay_speaker`）
  - `"supportMpAbility" = "audio"`（`supportAudio() == true`）
  - `"supportAbsoluteVolume" = true`（启用控制中心与音量条独立滑块）
  - `"roomName" = <设备名或房间名>`（可选）
- `AudioDeviceTokenV2(deviceId, deviceInfo, airPlayControllerStub, audioSelectStatus, videoSelectStatus = 0)`：
  - `airPlayControllerStub` 继承 `IAudioDeviceController.Stub`（基于目标进程 `ClassLoader` 动态加载或编译期 stub 对齐 AIDL 事务码），响应 `selectDevice`、`selectDeviceWithType`、`selectDeviceWithMetaData`、`cancelSelectDevice`、`getDeviceConnectionState`、`getDeviceSelectStatus`、`getVolume`、`getVolumeMin`（`0`）、`getVolumeMax`（`100`）、`setStreamVolume` 及 `registerDeviceChangeListener` / `unregisterDeviceChangeListener`。

**备选方案与取舍**：
- *备选：Hook `MIUISystemUIPlugin` 的 `MiPlayDetailViewModel`* —— 需处理 `o0/g`、`o0/s` 等混淆类，且音量条抽屉与第三方 SDK 入口需要分别适配，系统小版本更新极易失效。因此放弃，选择 `com.milink.service` 的无混淆 AIDL 边界。

### 2. 进程架构：单 APK 三协作角色（薄系统 Hook + 伴侣 App + 轻量视频同步 Hook）与受保护 IPC

**决策**：单 APK 同时承担 Xposed 模块（必选作用域 `com.milink.service`，可选作用域为需要音画同步的视频 App）与独立伴侣 App（`HyperAirPlay`），三者职责严格解耦：

- **`com.milink.service` 进程（薄 Hook 层）**：仅负责 5 个方法 Hook、`AudioDeviceTokenV2` 构造、`AudioPolicy` Loopback 音频采集，以及作为 IPC 客户端连接伴侣 App。不加载重型 C++ JNI 库、不做 mDNS 套接字管理，降低对系统核心服务稳定性的影响。
- **伴侣 App 进程（`HyperAirPlay`）**：运行前台保活服务（`foregroundServiceType="connectedDevice|mediaPlayback"`）、mDNS 设备发现、C++ AirPlay 2 JNI 推流引擎、只读延迟状态 `ContentProvider`、诊断日志缓冲与 UI 界面。
- **视频 App 进程（可选轻量 A/V Sync Hook）**：仅监听伴侣 App 的延迟状态变化并更新进程内 `@Volatile` 变量，在 `AudioTrack` / `AudioManager` 延迟查询点做纳秒级内存加法，无网络、无重型逻辑。

**IPC 设计与安全校验**：
- **控制通道**：伴侣 App 暴露一个独立 `Service`（AIDL 接口 `IAirPlayBridgeService`），或通过抽象命名空间 `LocalServerSocket`（如 `hyper_airplay_ctrl`）交互；优先采用 **Android Binder AIDL（伴侣 App 暴露 `AirPlayBridgeService`，`com.milink.service` 内绑定）**，天然支持双向异步回调（设备列表变更、会话状态变更、音箱主动断连通知），且连接断开时自动触发 `Binder.DeathRecipient` 做兜底清理。
- **音频数据通道**：每次开始推流时，伴侣 App 创建一对 `ParcelFileDescriptor.createPipe()`（或抽象命名空间 `LocalSocket`）并将写端句柄通过 AIDL 返回给 `com.milink.service`；捕获线程持续向管道写入 44.1kHz / 16-bit / 2ch 固定块（如 352 帧 = 1408 字节，与 AirPlay ALAC 帧大小对齐）的 PCM 数据。
- **调用方身份校验**：伴侣 App 服务端在 `onBind` / 每个关键控制调用中校验 `Binder.getCallingUid()`（或 `LocalSocket.getPeerCredentials().uid`）是否等于本机 `com.milink.service` 包的 UID（通过 `PackageManager.getPackageUid("com.milink.service", 0)` 获取）或本 App 自身 UID，拒绝任何其他应用的接入。

**备选方案与取舍**：
- *备选：将 C++ AirPlay 2 `.so` 直接 `dlopen` 进 `com.milink.service`* —— 虽省去一次本地管道拷贝，但 C++ 崩溃会直接拖垮小米互联服务，且调试必须频繁重启 `com.milink.service`、不方便与伴侣 App 共享状态和独立测试音。本地管道传输 1.4 Mbps PCM 的 CPU 开销极低（<1%），隔离收益远大于拷贝成本。

### 3. 系统音频捕获：特权 `AudioPolicy` Loopback

**决策**：在 `com.milink.service` 内复用其已有系统权限 `MODIFY_AUDIO_ROUTING` + `CAPTURE_AUDIO_OUTPUT`，通过反射构造隐藏 API `android.media.audiopolicy.AudioPolicy` 与 `AudioMix`：

- `AudioMixingRule`：匹配 `USAGE_MEDIA`、`USAGE_GAME`、`USAGE_UNKNOWN`（排除 `USAGE_VOICE_COMMUNICATION`、`USAGE_ALARM`、`USAGE_NOTIFICATION_RINGTONE` 以免影响通话与闹钟）。
- `AudioFormat`：`ENCODING_PCM_16BIT`、`44100 Hz`、`CHANNEL_IN_STEREO`。
- `AudioMix` 标志：`ROUTE_FLAG_LOOP_BACK`（**不加** `ROUTE_FLAG_RENDER`，从而使被匹配的媒体音频只进入回环捕获而不从手机扬声器外放）。
- 通过 `AudioManager.registerAudioPolicy(policy)` 注册后调用 `policy.createAudioRecordSink(mix)` 获取 `AudioRecord`，启动高优先级采集线程（`THREAD_PRIORITY_URGENT_AUDIO`）读取 PCM 并写入 IPC 管道。
- **Android 17（API 37）隐藏 API 访问**：由于在 `com.milink.service`（系统签名特权进程）中运行，可直接通过标准反射访问隐藏 API；如遇 greylist 限制，在模块初始化时通过 `VMRuntime.setHiddenApiExemptions` 放行 `Landroid/media/audiopolicy/`。

**备选方案与取舍**：
- *备选：`MediaProjection` + `AudioPlaybackCapture`* —— 会弹系统录屏框、无法阻止本机外放、且受 `ALLOW_CAPTURE_BY_NONE` 限制。明显不如特权 `AudioPolicy` Loopback。

### 4. AirPlay 2 发送核心：C++ JNI 集成成熟协议栈

**决策**：基于 Android NDK（`26.1.10909125`）+ CMake（`3.22.1`），采用开源洁净室 C++ AirPlay 2 音频发送端核心（优先评估并集成 `airplay2-sender-cpp` 作为子模块/vendored 源码，或基于其协议栈精简封装为 `libhyperairplay.so`）：

- **握手与配对**：支持 HAP Transient 配对（`/pair-setup` SRP-6a + `/pair-verify` Curve25519/Ed25519 -> ChaCha20-Poly1305 加密 RTSP 通道），兼容免密 Sonos Five 与 HomePod。
- **音频编码与低延迟流模式优先**：支持 44.1kHz / 16-bit / 立体声 PCM 与 ALAC 封装（每包 352 帧 = 8ms）。**默认优先协商 AirPlay 2 Realtime Audio（`stream type = 96`，UDP RTP + PTP/NTP，目标协议缓冲压至 ~150–250ms）**，使刷 TikTok 切视频与听歌切歌响应接近蓝牙耳机；仅当目标音箱固件拒绝 `type = 96` 时自动回退至 Buffered Audio（`stream type = 103`，TCP，~2000ms），并在回调中如实上报 `streamMode`（`REALTIME_96` / `BUFFERED_103`）与当前估算端到端延迟 `estimatedLatencyMs`。
- **音量映射**：将 0–100 整数映射为 AirPlay 标准 dB 范围（`0` → `-144.0f` 静音；`1..100` → `-30.0f .. 0.0f` 线性/平滑曲线），通过 RTSP `SET_PARAMETER` 下发 `volume: <db>\r\n`，并做 50ms 节流合并防止拖动滑块时阻塞控制通道。
- **JNI 接口极简化**：仅暴露 `nativeStartSession(host, port, features, pfdFd, preferRealtime)`、`nativeSetVolume(percent)`、`nativeStopSession()` 与状态回调 `onStateChanged(state, streamMode, estimatedLatencyMs, errorCode, message)`。

### 5. mDNS 发现：双栈容错策略

**决策**：在伴侣 App 中实现轻量级原生 UDP mDNS 客户端（直接向 `224.0.0.251:5353` 发送 `_airplay._tcp.local` 与 `_raop._tcp.local` PTR/SRV/TXT/A 查询，绑定当前 Wi-Fi `wlan0` 接口并持有 `WifiManager.MulticastLock`），替代仅靠 Android `NsdManager` 的方案：

- **理由**：实测中多款国产 ROM 的 `NsdManager` 在解析长 TXT 记录（如 Sonos 的 15+ 个键值）时存在截断或延迟；原生 UDP mDNS 解析逻辑不足 250 行 Kotlin，可控性极高，且已通过本机 Python 原型在局域网验证能 100% 拿到 Sonos Five 的完整 TXT 记录。
- **过滤与合并规则**：
  - 使用 `deviceid`（`_airplay._tcp`）与 `@` 前的 MAC 前缀（`_raop._tcp`）归一化合并。
  - 判定为 MVP 兼容 AirPlay 2 音箱的条件：存在 `_airplay._tcp` 记录、特性位包含 AirPlay 2 音频/PTP 能力（或 `protovers >= 1.1` / `srcvers >= 360`）、且非强制密码锁定（`pw != true/1`，且开放接入 `acl == 0` 或未要求家庭受限）。不满足条件的设备（如旧版 `AppleTV3,2` AirPlay 1 接收端）在伴侣 App 列表中以“不兼容/仅 AirPlay 1”灰显并在诊断日志说明原因，不注入小米妙播。

### 6. 双层音画同步机制：Realtime `type=96` + 视频 App `AudioTrack` 延迟注入

**决策**：复刻 iOS `AVPlayer` “画面等声音”的同步原理，同时避免 2 秒大缓冲拖慢 TikTok 划视频体验：

1. **第一层（压缩真实延迟）**：
   - `AudioPolicy` 的 `AudioRecord` 最小缓冲与 `ParcelFileDescriptor` 管道读写对齐 352 帧（8ms / 1408 字节），本地采集与 IPC 缓冲控制在 **≤ 30ms**；
   - AirPlay 2 引擎默认优先使用 **Realtime Audio（`type=96`，~150–250ms）**，使未补偿前的真实物理延迟已接近蓝牙耳机（~200ms），保证 TikTok 上下划切换短视频时不会出现 2 秒定格；
   - 总有效延迟公式：`effectiveLatencyMs = max(0, protocolLatencyMs + localPipeLatencyMs + userCalibrationOffsetMs)`；未推流或断开时强制为 `0`。
2. **第二层（视频 App 零阻塞时钟/延迟补偿）**：
   - **零阻塞跨进程分发**：伴侣 App 暴露一个轻量级只读 `ContentProvider`（`content://com.hyperairplay.sync/latency`，无需额外系统权限，全沙箱可读）。每当会话启停、流模式切换或用户拖动校准滑块（`-150ms .. +300ms`，步进 `10ms`）时，伴侣 App 更新值并调用 `notifyChange`。视频 App 启动时由 Hook 层注册 `ContentObserver` 异步同步到本地 `@Volatile var activeLatencyMs: Long`；高频音频时钟读取只读内存变量，**零 IPC、零阻塞**。
   - **双保险 Hook 点（覆盖 ExoPlayer/YouTube、TTVideoEngine/TikTok、ijkplayer/B站）**：
     - 仅在 `activeLatencyMs > 0` 且目标 `AudioTrack` 的 `AudioAttributes.usage` 属于 `USAGE_MEDIA` / `USAGE_GAME` / `USAGE_UNKNOWN`（或 `streamType == STREAM_MUSIC`）时生效，绝不干预通话/闹钟/系统音。
     - **Hook A — `android.media.AudioTrack.getTimestamp(AudioTimestamp)`**：当原方法返回 `true` 时，将 `timestamp.nanoTime += activeLatencyMs * 1_000_000L`。按 ExoPlayer / Media3 的主时钟插值公式 `playhead = framePosition + (now - nanoTime) * sr / 1e9`，`nanoTime` 增加 `L` 使播放器感知到音频实际出声落后 `L` ms，从而自动延后视频帧呈现 `L` ms 实现口型完全对齐。
     - **Hook B — `android.media.AudioTrack.getLatency()` 与 `android.media.AudioManager.getOutputLatency(int)`**：当 `remote_submix` 导致 `getTimestamp()` 返回 `false` 或处于起播初期时，播放器会回退依赖 `getLatency()` / `getOutputLatency(STREAM_MUSIC)` 计算同步偏移；Hook 在原返回值上叠加 `+activeLatencyMs`，确保双路径兜底生效。

**备选方案与取舍**：
- *备选：直接用 Zygisk C++ Hook `audioserver`（`AudioFlinger` / `remote_submix` HAL）* —— 虽理论上可免勾选视频 App，但 `audioserver` 是强版本耦合的原生系统音频守护进程，Hook 崩溃会导致全机无声/通话失效，且 Android 17 符号维护成本极高。相比之下，在 Vector 中勾选常用的 2–4 个视频 App 做标准 Java `AudioTrack` Hook 安全得多、零系统崩溃风险。

## Risks / Trade-offs

- **[Risk] Android 17（API 37）中 `AudioPolicy` / `AudioMix` 隐藏 API 签名可能微调** → Mitigation：实现阶段第一步先在真机上通过反射探测 `AudioPolicy.Builder`、`AudioMixingRule.Builder`、`AudioMix.Builder` 与 `AudioManager.registerAudioPolicy` 的实际签名并编写单元化自检日志，避免盲写导致 `NoSuchMethodError`。
- **[Risk] `IAudioDeviceController` AIDL 事务码（transaction code）或 `DeviceInfo` Parcel 格式必须与 `MiLinkOS4Cn.apk` 完全一致** → Mitigation：直接从已提取的 `MiLinkOS4Cn.apk` 核对 `IAudioDeviceController$Stub` 的每个 `TRANSACTION_*` 常量，且在 `com.milink.service` 内优先使用 `Proxy.newProxyInstance` 或通过 `dexmaker`/动态类加载继承目标进程的 `IAudioDeviceController$Stub`，确保 100% 二进制兼容。
- **[Risk] 伴侣 App 崩溃或被澎湃OS 后台杀掉导致 `com.milink.service` 的 `AudioPolicy` 未释放、手机持续静音** → Mitigation：在 `com.milink.service` 的 Hook 层注册 `IBinder.DeathRecipient` 及管道写入 `IOException` 捕获；一旦伴侣 App 进程死亡或管道断开，100ms 内自动注销 `AudioPolicy` 并复位设备选中态与 `getCastState()`。
- **[Risk] HomePod 实机尚未在当前局域网响应，与 Sonos Five 在 HAP/PTP 细节上可能存在轻微差异** → Mitigation：优先以局域网在线的 Sonos Five 作为 MVP 端到端验收基线，同时选用已验证兼容 HomePod 的 `airplay2-sender-cpp` 协议栈，待 HomePod 在线后直接复用同一路径回归验证。
- **[Risk] 部分视频 App 或游戏可能通过 C++ AAudio / OpenSL ES 绕过 Java `AudioTrack`，导致 Java 层补偿不生效** → Mitigation：实测主流目标 YouTube（ExoPlayer `DefaultAudioSink`）与 TikTok（`TTVideoEngine`）在 Android 上默认均走 Java `AudioTrack`；即使遇到走原生 AAudio 的小众播放器，由于第一层默认走 `type=96`（~150–250ms），仍可维持接近蓝牙耳机的可用同步度，后续按需再扩展原生层补偿。
- **[Risk] 伴侣 App 被杀或推流意外断开时，视频 App 内存中的 `activeLatencyMs` 若未及时清零会导致后续本机播放出现延迟** → Mitigation：视频 App 中 `ContentObserver` 监听 `ContentProvider` 变更，同时每次新起播 `AudioTrack` 或 `AudioManager.getDevices()` 变化时做轻量超时/活跃态校验；伴侣 App 正常停止和 `com.milink.service` `DeathRecipient` 均触发延迟归零通知。
- **[Risk] 澎湃OS 后续升级可能改变 `MiPlayAudioService` 私有方法签名** → Mitigation：Hook 层对全部 5 个方法名与参数做容错查找与结构化错误上报（反映到伴侣 App 的模块状态页），失败时安全降级为空操作，绝不影响原生小米妙播正常使用。

## Migration Plan

- **部署流程**：
  1. 使用本地 Android SDK + NDK 构建 `app-debug.apk`（`arm64-v8a`）并通过 ADB 安装到小米 15。
  2. 在 Vector（LSPosed）管理器中启用 HyperAirPlay 模块：**必选勾选 `com.milink.service`**；按需勾选需要音画同步的视频 App（推荐勾选 `com.google.android.youtube`、`com.ss.android.ugc.trill`、`tv.danmaku.bili`、`com.android.chrome`）。
  3. 执行 `adb shell su -c "am force-stop com.milink.service"` 使小米妙播注入立即生效（勾选的视频 App 划掉重开即可生效，无需重启整机）。
  4. 打开伴侣 App 验证模块激活状态与 Sonos Five 发现结果，先执行「测试播放」验证纯协议通路与流模式延迟，再下拉控制中心打开小米妙播并打开 YouTube / TikTok 完成全链路音画同步验收。
- **回滚策略**：
  - 在 Vector 管理器中取消勾选 HyperAirPlay 并 `force-stop com.milink.service`（或直接卸载 APK），所有系统与视频 App 行为即刻恢复 100% 原厂状态，无任何系统分区改动。
