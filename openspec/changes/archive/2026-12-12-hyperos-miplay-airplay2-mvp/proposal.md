# Proposal

## Why

小米澎湃OS（HyperOS）原生音频流转中心「小米妙播（MiPlay）」仅支持小米自家音箱/电视及标准蓝牙设备，无法直接将手机音频投射至局域网内的 Sonos、HomePod 等 AirPlay 2 音箱。当前第三方安卓 AirPlay 发送端普遍依赖独立 App 与 `MediaProjection` 录屏弹窗，不仅操作割裂，还存在本机静音不稳定与部分应用无法捕获音频的问题。利用已 Root（KernelSU + Zygisk Next + Vector）的小米 15 澎湃OS 4.0 环境，通过 Hook `com.milink.service` 的无混淆 AIDL 服务层，将 AirPlay 2 音箱原生注入小米妙播，可实现媲美 iOS 原生隔空播放的控制中心与音量条一键切换体验。

## What Changes

- 构建单 APK 项目 **HyperAirPlay**，同时作为 **Vector/LSPosed 模块**（必选作用域 `com.milink.service`，可选勾选需音画同步的视频 App 如 YouTube、TikTok、B站、Chrome）与 **伴侣管理 App**（承载 mDNS 发现、AirPlay 2 发送引擎、延迟校准与状态/日志界面）。
- 实现局域网 AirPlay 2 设备发现能力，自动识别 Sonos（如实测设备 Sonos Five）与 HomePod 等 `_airplay._tcp` / `_raop._tcp` 音箱并维护在线列表。
- 实现 `com.milink.service`（`MiPlayAudioService`）的轻量级 Hook 注入：将 AirPlay 2 音箱包装为原生 `AudioDeviceTokenV2` 与自定义 `IAudioDeviceController` Binder，使其同时出现在澎湃OS 下拉控制中心媒体卡片与音量条妙播抽屉中。
- 利用 `com.milink.service` 原生已授予的 `MODIFY_AUDIO_ROUTING` 与 `CAPTURE_AUDIO_OUTPUT` 权限，通过 `AudioPolicy` Loopback 无感截获系统媒体 PCM 音频流（无录屏弹窗、手机扬声器自动静音），通过低缓冲本地 IPC 管线送入伴侣 App 的 AirPlay 2 C++ JNI 引擎，**默认优先走低延迟 Realtime 音频流**（必要时自动回退 Buffered 模式）完成实时推流。
- 实现**双层音画同步方案**：在压低 AirPlay 2 传输与本地管道延迟的同时，向已勾选的视频 App（如 YouTube、TikTok）实时广播当前音频端到端延迟并注入媒体播放时钟/延迟补偿，复刻 iOS 原生“画面等声音”的零感知音画同步体验，确保刷油管长视频与 TikTok 连续上下划短视频均不出现音画错位。
- 实现单设备无缝切换与原生音量同步：控制中心滑块及侧边实体音量键直接同步调节音箱 AirPlay 音量；用户切回手机扬声器、蓝牙耳机或其他妙播设备时，自动停止 AirPlay 推流、释放音频路由并清零延迟补偿。
- 明确 MVP 边界：**本阶段聚焦单设备纯音频流转 + 视频 App 音画同步**；屏幕镜像、AirPlay 2 多房间同时同步播放、以及需要 HomeKit 家庭 PIN 码配对的受限音箱留待后续迭代。

## Capabilities

### New Capabilities

- `airplay-discovery`: 局域网 mDNS 服务发现（`_airplay._tcp` / `_raop._tcp`）、TXT 能力解析（AirPlay 2 特性位、编码与加密模式）、在线状态维护与设备列表变更通知。
- `miplay-device-injection`: 基于 Vector/Xposed 对 `com.milink.service` 的 `MiPlayAudioService` 与 `DeviceRecord$AudioDeviceControllerStub` 进行 Hook，将 AirPlay 2 设备注入澎湃OS 控制中心与音量条小米妙播列表，实现设备选中/取消、投射态上报、原生音量同步及与其他音频设备的切换互斥。
- `audio-capture-streaming`: 在 `com.milink.service` 特权进程内通过 `AudioPolicy` Loopback 捕获系统媒体音频 PCM（抑制本机外放），经由低缓冲本地 IPC 流式传输至 AirPlay 2 发送引擎（优先低延迟 Realtime 流、按需回退 Buffered 流，含 HAP Transient 配对 + ALAC/PCM + PTP 时钟 + RTSP 音量控制）并实时上报端到端延迟。
- `av-sync-compensation`: 在活跃 AirPlay 2 会话期间向视频应用零阻塞广播实时音频端到端延迟，并通过视频应用内媒体音频播放时钟与输出延迟补偿使 YouTube、TikTok 等视频播放器自动延后画面以实现音画同步。
- `companion-app`: 伴侣 App UI 与前台保活服务，提供模块激活检测、局域网 AirPlay 2 设备状态展示、当前流模式/延迟读数与 A/V Sync 微调滑块、手动测试推流/断开、以及用于排查连接与 Hook 问题的实时诊断日志。

### Modified Capabilities

<!-- 项目为新建仓库，尚无已有主规格需要变更。 -->

## Impact

- **目标运行环境**：小米 15（`dada`），澎湃OS 4.0（实测 `OS4.0.5.0.XOCCNXM`，Android 17 / API 37），KernelSU + Zygisk Next + Vector（Xposed/LSPosed API）。
- **受影响的系统组件与应用作用域**：核心服务 Hook 仅作用于 `com.milink.service`（`/product/app/MiLinkOS4Cn/MiLinkOS4Cn.apk`），不修改系统分区文件、不 Hook `com.android.systemui` 或 `miui.systemui.plugin`；A/V Sync 延迟补偿 Hook 仅按用户选择作用于视频类应用进程（实测手机已安装 `com.google.android.youtube`、`com.ss.android.ugc.trill`、`tv.danmaku.bili`、`com.android.chrome`）。
- **外部依赖与原生库**：Android NDK / CMake，复用或集成开源 C++ AirPlay 2 发送端核心（如 `airplay2-sender-cpp`，依赖 OpenSSL/BoringSSL 或 libsodium/ALAC 编码与 PTP 时钟模块），Xposed/LibXposed compileOnly API。
- **权限与安全边界**：复用 `com.milink.service` 已有系统签名权限（`MODIFY_AUDIO_ROUTING`、`CAPTURE_AUDIO_OUTPUT`、`CHANGE_WIFI_MULTICAST_STATE`）；伴侣 App 仅使用常规网络/前台服务权限，并确保本地 IPC 仅接受 `com.milink.service` 对应 UID 的连接。
