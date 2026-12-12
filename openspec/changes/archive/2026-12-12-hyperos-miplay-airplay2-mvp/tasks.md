# Tasks

## 1. Android / NDK / Vector 模块工程脚手架

- [x] 1.1 初始化 Gradle Kotlin DSL Android 工程（`settings.gradle.kts`、`build.gradle.kts`、`app/build.gradle.kts`），配置 `compileSdk = 36`、`minSdk = 34`、NDK `26.1.10909125`、CMake `3.22.1`（`arm64-v8a`）及 Xposed API `compileOnly` 依赖，并运行 `./gradlew :app:assembleDebug` 验证空白 APK 与 JNI 占位库编译通过
- [x] 1.2 配置 `AndroidManifest.xml`（Xposed 模块元数据、默认推荐作用域 `com.milink.service` 与常见视频 App、只读延迟 `ContentProvider`、网络/多播/前台服务权限）与 `assets/xposed_init` 入口类，安装到小米 15 并在 Vector 勾选 `com.milink.service` 后通过 `adb logcat` 验证 Hook 入口日志正常打印

## 2. 局域网 AirPlay 2 mDNS 发现与过滤

- [x] 2.1 实现原生 UDP mDNS 客户端与 DNS-SD（PTR/SRV/TXT/A）报文解析器，绑定 `wlan0` 与 `WifiManager.MulticastLock`，支持主动查询 `_airplay._tcp.local` 与 `_raop._tcp.local` 并合并双服务记录；编写 JVM 单元测试验证对实测 Sonos Five 与 AppleTV3,2 报文的解析、合并与 AirPlay 2 过滤结果全部通过
- [x] 2.2 实现 `AirPlayDeviceRegistry` 在线设备生命周期管理（上线、更新、TTL 过期/离线清理与 Wi-Fi 断开清空）及变更订阅回调，编写单元测试覆盖设备去重、离线移除与网络断开清空场景

## 3. AirPlay 2 C++ JNI 音频发送引擎

- [x] 3.1 引入或集成开源 C++ AirPlay 2 发送核心（`airplay2-sender-cpp` 或等价 HAP Transient + RTSP + ALAC/PCM + PTP 实现）到 `app/src/main/cpp/` 并配置 `CMakeLists.txt`，实现 **Realtime Audio（`stream type = 96`）优先协商与 Buffered Audio（`stream type = 103`）自动回退**，运行 `./gradlew :app:externalNativeBuildDebug` 验证 `arm64-v8a` 的 `libhyperairplay.so` 编译零错误
- [x] 3.2 封装 JNI 桥接层 `AirPlayNativeEngine`（`nativeStartSession`、`nativeSetVolume`、`nativeStopSession`、流模式与估算端到端延迟上报回调及 0–100 至 AirPlay dB 的音量映射与 50ms 节流），编写单元测试验证音量映射边界（0 静音为 `-144.0`，1–100 落在 `[-30.0, 0.0]`）、有效总延迟计算（含下限 0 钳位）与状态机流转
- [x] 3.3 实现内置 440Hz 测试正弦波 PCM 生成器并接入伴侣 App「测试播放」动作，在小米 15 上对局域网 Sonos Five 实机验证握手、确认当前协商的流模式（`type=96` 或回退 `type=103`）与实测延迟、连续播放 10 秒无卡顿、音量调节生效及干净断开

## 4. 伴侣 App、前台保活与受保护 IPC 通道

- [x] 4.1 定义并实现伴侣 App 侧 `IAirPlayBridgeService` AIDL 服务端（提供设备快照查询、主动扫描触发、创建音频管道 `ParcelFileDescriptor.createPipe()` 启动/停止推流、音量下发及双向回调），在服务端强制校验调用方 UID 仅为 `com.milink.service` 或本 App UID；编写单元测试验证非法 UID 被拒绝
- [x] 4.2 实现伴侣 App 前台保活服务（`AirPlayForegroundService`，推流时显示当前目标音箱名与「断开」通知操作）以及简洁的 Jetpack Compose/XML 主界面（模块激活状态与作用域指引、已发现设备列表含不兼容原因标注、当前流模式与端到端延迟读数、持久化 A/V Sync 延迟微调滑块 `-150ms..+300ms`、「测试播放/断开」按钮、实时诊断日志查看与一键复制），安装真机验证锁屏状态下测试音持续播放且通知栏「断开」按钮可立即停止推流

## 5. `com.milink.service` 音频捕获与小米妙播原生注入

- [x] 5.1 核对 `MiLinkOS4Cn.apk` 中 `IAudioDeviceController$Stub` 的事务码与 Android 17 上 `AudioPolicy`/`AudioMix` 隐藏 API 反射签名，在 `com.milink.service` Hook 侧实现 `PrivilegedAudioCapturer`（`ROUTE_FLAG_LOOP_BACK` 匹配媒体/游戏音频、44.1kHz 立体声 16-bit PCM、352 帧/8ms 低缓冲对齐写入 IPC 管道，本地总缓冲 ≤ 30ms），实机验证启动捕获时无录屏弹窗、手机扬声器静音且停止后恢复外放
- [x] 5.2 实现 `MiPlayAudioService` 的 5 个无混淆方法 Hook（`<init>`、`queryDeviceList(boolean, int)`、`scanDevice`/`scanDeviceV2`/`stopScanDevice`、`getCastState`、`DeviceRecord$AudioDeviceControllerStub.selectDeviceWithType`/`selectDeviceWithMetaData`），构造 `DeviceInfo`（`mType = 1`、`miPlayDeviceType = 4`、`supportMpAbility = "audio"`、`supportAbsoluteVolume = true`）与自定义 `IAudioDeviceController` Binder 注入在线 AirPlay 2 设备
- [x] 5.3 实现 Hook 侧与伴侣 App 之间的异常自愈机制（`Binder.DeathRecipient`、管道写入异常监听、推流失败回退），确保伴侣 App 被强杀或音箱断网后 100ms 内自动注销 `AudioPolicy` 并复位控制中心选中态与投射状态；通过 `am force-stop` 伴侣 App 实机验证手机声音自动恢复不残留静音

## 6. 视频 App 音画同步延迟补偿（A/V Sync）

- [x] 6.1 在伴侣 App 中实现只读 `LatencySyncProvider`（`ContentProvider`，暴露当前总有效补偿延迟 `effectiveLatencyMs` 与流模式，在会话启停、断连与用户调整微调滑块时调用 `notifyChange`，并在推流结束时立即清零），编写单元测试验证活跃/断开/负偏置钳位下的输出值正确
- [x] 6.2 实现视频 App 侧轻量 Xposed Hook（`AvSyncHook`）：进程初始化时通过 `ContentObserver` 异步同步 `activeLatencyMs` 至 `@Volatile` 内存变量（零 IPC 阻塞读取），仅针对媒体/游戏用途 Hook `AudioTrack.getTimestamp(AudioTimestamp)`（`nanoTime += L * 1_000_000L`）、`AudioTrack.getLatency()`（`+L`）与 `AudioManager.getOutputLatency(STREAM_MUSIC)`（`+L`），编写单元测试验证时间戳偏移计算与非媒体流（通话/闹钟）过滤逻辑
- [x] 6.3 在小米 15 上为 `com.google.android.youtube` 与 `com.ss.android.ugc.trill` 勾选模块作用域并重启两款应用，通过 `adb logcat` 验证 AirPlay 2 启停及拖动伴侣 App 校准滑块时视频 App 内存延迟变量在 1 秒内实时同步更新且断开后归零

## 7. 澎湃OS 4.0 端到端真机集成验收

- [x] 7.1 在小米 15（`OS4.0.5.0.XOCCNXM`）上使用 Spotify / 系统音乐播放音频，验证下拉控制中心媒体卡片与侧边音量条妙播抽屉均显示目标 AirPlay 2 音箱（Sonos Five）且点击后 3 秒内无弹窗切至音箱流畅播放、手机本机静音、控制中心高亮投射态
- [x] 7.2 在投射播放期间验证控制中心设备音量滑块与侧边实体音量键均可实时调节 Sonos Five 音量；验证点击「本机」扬声器、连接蓝牙耳机或再次取消选中目标音箱后，AirPlay 2 立即断开、延迟补偿清零且音频无缝恢复
- [x] 7.3 使用 YouTube（`com.google.android.youtube`）播放标准音画同步测试视频（打板/闪光滴声视频）并配合伴侣 App A/V Sync 滑块验证口型与声画零感知错位；使用 TikTok（`com.ss.android.ugc.trill`）连续上下划切换 5 条以上短视频验证切流响应迅速且不出现音画不同步或卡死
- [x] 7.4 补充 `README.md`（构建命令、Vector 作用域配置含 `com.milink.service` 与推荐视频 App、`com.milink.service` 重启命令、A/V Sync 校准指南与回滚步骤）并验证文档中的全部构建与部署命令可按字面执行成功
