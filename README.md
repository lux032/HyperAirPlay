# HyperAirPlay

[![GitHub Release](https://img.shields.io/github/v/release/lux032/HyperAirPlay?style=flat-square&label=Release)](https://github.com/lux032/HyperAirPlay/releases/latest)
[![GitHub Downloads](https://img.shields.io/github/downloads/lux032/HyperAirPlay/total?style=flat-square&label=Downloads)](https://github.com/lux032/HyperAirPlay/releases/latest)
[![Android 13+](https://img.shields.io/badge/Android-13%2B%20(arm64--v8a)-3DDC84?style=flat-square)](https://github.com/lux032/HyperAirPlay/releases/latest)
[![License](https://img.shields.io/github/license/lux032/HyperAirPlay?style=flat-square)](LICENSE)

将局域网内的 **AirPlay 2 音箱（Sonos / HomePod 等）** 原生注入 **小米澎湃OS（HyperOS）与 MIUI 14 控制中心「小米妙播（MiPlay）」及音量条抽屉**，实现零录屏弹窗本机静音捕获、原生音量滑块与侧边实体音量键同步、后台切换零断流、以及针对 **YouTube / TikTok / 抖音 / B站** 的低延迟音画同步（A/V Sync）。

> **直接下载安装**：前往 [**GitHub Releases**](https://github.com/lux032/HyperAirPlay/releases/latest) 下载最新的 `HyperAirPlay-*-arm64-v8a.apk`（已签名，Android 13+ 可直接安装）。

![HyperAirPlay in Xiaomi MiPlay](docs/screenshot.jpg)

## 核心特性

- **原生小米妙播融合**：仅 Hook `com.milink.service`（`MiPlayAudioService`），不改动系统分区、不 Hook `SystemUI`，同时兼容 **HyperOS（`AudioDeviceTokenV2`）** 与 **MIUI 14（`AudioDeviceToken`）**。
- **零弹窗无感音频捕获**：复用 `com.milink.service` 系统权限（`MODIFY_AUDIO_ROUTING` + `CAPTURE_AUDIO_OUTPUT`）通过 `AudioPolicy` Loopback 捕获 44.1kHz 立体声 PCM 并自动静音本机扬声器，无 `MediaProjection` 录屏弹窗，切回本机或蓝牙时自动释放恢复。
- **低延迟抗卡顿 AirPlay 2 发送引擎**：内嵌 C++ AirPlay 2 音频核心（`airplay2-sender-cpp` via NDK `arm64-v8a`），默认走 **AirPlay 2 Realtime Audio（`type=0x60`，默认 350ms 均衡档，支持 280/350/500ms 三档预设 + 弱网自适应升档至 500ms，弹性抖动缓冲与平滑淡变防爆音，ALAC 352 帧/包 + HAP Transient + 加密控制/事件通道）**，连接初始安全默认音量 `35%`。
- **双层音画同步（A/V Sync）与一键校准**：
  - 协议低延迟 + 352 帧（8ms）低缓冲管道 + 切视频 RTSP `FLUSH` 快速清尾音。
  - 伴侣 App 通过 `Settings.Global` + 动态广播 + 只读 `ContentProvider` 实时分发拆分延迟；视频 App 侧零阻塞补偿 `AudioTrack.getTimestamp()` / `AudioTrack.getLatency()` / `AudioManager.getOutputLatency()`。
  - 内置 **1Hz 闪光滴声打板测试器** 与 **一键麦克风声学自动校准**（互相关峰值测量端到端延迟），并支持 `-150ms ~ +300ms` 实时微调。
- **澎湃OS / MIUI 14 防冻结保活**：前台服务 + `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` + `MODE_STREAM` 零振幅静音保活 `AudioTrack`（避开小米墓碑机制 `LM FZ` 后台 3 秒冻结），切换应用、返回桌面或锁屏均不断流。

## 环境要求

- **设备与系统**：已 Root 的小米手机 / 平板，Android 13（API 33）及以上
  - 已实测验证：小米 15（HyperOS 4.0）、小米平板 6 Pro（MIUI 14）
- **Hook 框架**：KernelSU / Magisk + Zygisk Next + Vector（或兼容 Xposed API 82 的 LSPosed 框架）
- **音箱**：与设备处于同一局域网的开放免密 AirPlay 2 音箱（如 Sonos Five、HomePod 等支持 HAP Transient 的 AirPlay 2 接收端；不支持仅 AirPlay 1 设备或要求 HomeKit PIN 码配对的受限音箱）

## 架构概览

1. **伴侣 App（`com.hyperairplay`）**
   - 原生 UDP mDNS 客户端发现 `_airplay._tcp` / `_raop._tcp`，自动合并双服务记录并过滤不兼容设备。
   - `libhyperairplay.so`（C++ JNI）负责 HAP Transient 配对、RTSP 控制、ALAC 编码推流、RTT/重传遥测与 `FLUSH` 尾音清理。
   - 受 UID 校验的 AIDL 服务 `IAirPlayBridgeService` 与 `com.milink.service` 通信（仅放行 `com.milink.service` 与自身 UID）。
2. **`com.milink.service` 轻量 Hook（`MiLinkHook`）**
   - Hook `MiPlayAudioService` 注入在线 AirPlay 2 设备并维护投射态与音量同步。
   - 在特权进程内通过 `AudioPolicy` Loopback 捕获媒体/游戏 PCM 并写入本地匿名管道（`ParcelFileDescriptor.createPipe()`）。
   - 伴侣 App 异常退出或用户切回本机/蓝牙时，`Binder.DeathRecipient` 与互斥 Hook 立即注销 `AudioPolicy` 恢复本机音频。
3. **视频 App 音画同步 Hook（`AvSyncHook`）**
   - 仅按需勾选在视频 App 作用域内，通过内存 `@Volatile` 缓存零阻塞补偿音频播放时钟与输出延迟，并在检测到切视频/静音起播时触发 RTSP `FLUSH`。

## 构建与部署

### 1. 运行单元测试与构建 Debug APK

需要 JDK 17、Android SDK（API 36）、Android NDK `26.1.10909125` 与 CMake `3.22.1`。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

产物路径：`app\build\outputs\apk\debug\app-debug.apk`

### 2. 安装并配置 Vector / LSPosed 作用域

```powershell
# 安装 APK
adb install -r app\build\outputs\apk\debug\app-debug.apk

# 授予通知、麦克风校准与全局延迟同步权限
adb shell pm grant com.hyperairplay android.permission.POST_NOTIFICATIONS
adb shell pm grant com.hyperairplay android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant com.hyperairplay android.permission.RECORD_AUDIO

# 关键：设为「无限制」并放行后台自启，防止澎湃OS / MIUI 墓碑机制切后台冻结断流
adb shell dumpsys deviceidle whitelist +com.hyperairplay
adb shell cmd appops set com.hyperairplay RUN_ANY_IN_BACKGROUND allow
adb shell cmd appops set com.hyperairplay 10008 allow
# 同时在设备端：设置 → 应用管理 → HyperAirPlay → 省电策略 → 设为「无限制」（或点击 App 顶部引导）

# 通过 Vector CLI 启用模块并勾选作用域（必选 com.milink.service，按需勾选视频 App）
adb shell "su -c '/data/adb/lspd/cli modules enable com.hyperairplay'"
adb shell "su -c '/data/adb/lspd/cli scope add com.hyperairplay com.milink.service/0 com.hyperairplay/0 com.google.android.youtube/0 com.ss.android.ugc.trill/0 com.ss.android.ugc.aweme/0 tv.danmaku.bili/0'"

# 重启小米互联服务使妙播注入立即生效（无需重启整机）
adb shell "su -c 'am force-stop com.milink.service && am startservice -n com.milink.service/com.miui.miplay.audio.service.CoreService'"
```

*(勾选的视频 App 如 YouTube、TikTok、B站划掉后台重新打开即可加载 A/V Sync Hook。)*

## 使用与 A/V Sync 校准指南

1. 打开 **HyperAirPlay**，确认顶部显示「已激活：`com.milink.service` 妙播注入在线」，且下方列表出现你的 AirPlay 2 音箱。
2. 可先点击音箱右侧 **「测试播放」** 验证 440Hz 测试音连通性。
3. 下拉控制中心 → 点击媒体卡片 **小米妙播图标**（或按侧边音量键展开音量条妙播）→ 直接选择你的 AirPlay 2 音箱，即可将全系统音频无缝切至音箱播放，支持控制中心滑块与实体音量键控音。
4. **音画同步校准**：
   - 在推流状态下，点击主界面 **「一键麦克风自动校准」**，将设备靠近音箱即可自动测算延迟并填入补偿值；
   - 也可打开 **「内置音画打板测试」** 或在 YouTube 播放 `Audio Video Sync Test` 视频，配合主界面 `-5ms / 归零 / +5ms` 与微调滑块即时对齐，设置自动持久化保存。

## 回滚与卸载

```powershell
# 停用模块并重启 com.milink.service 即可 100% 恢复原厂状态
adb shell "su -c '/data/adb/lspd/cli modules disable com.hyperairplay && am force-stop com.milink.service'"
adb uninstall com.hyperairplay
```

## 开源许可与致谢

- 本项目以 [Apache License 2.0](LICENSE) 开源。
- 内嵌 AirPlay 2 C++ 核心基于 [akustikrausch/airplay2-sender-cpp](https://github.com/akustikrausch/airplay2-sender-cpp)（Apache-2.0），包含 Mbed TLS（Apache-2.0）与 orlp/ed25519（zlib）。
