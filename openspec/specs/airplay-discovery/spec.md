# airplay-discovery Specification

## Purpose

在局域网内自动发现支持 AirPlay 2 音频接收的音箱设备（如 Sonos 与 HomePod），解析其网络地址与协议能力，并持续维护准确的在线设备列表供上层展示与连接使用。

## Requirements

### Requirement: 局域网 AirPlay 2 设备发现与能力解析
系统 MUST 通过局域网 mDNS 扫描 `_airplay._tcp` 与 `_raop._tcp` 服务，解析每台设备的唯一标识、展示名称、IPv4 地址、服务端口及 TXT 能力字段（协议版本、特性标志位、加密方式与音频编码列表）。

#### Scenario: 发现开放接入的 Sonos AirPlay 2 音箱
- **WHEN** 局域网中存在广播 `_airplay._tcp` 且具备 AirPlay 2 音频特性位与免密访问标志（如 `acl=0`）的 Sonos 音箱
- **THEN** 系统将该设备解析为可连接音频目标并加入在线设备列表，保留其显示名称、主机地址、端口与音频能力元数据

#### Scenario: 合并同一设备的双服务记录
- **WHEN** 同一台物理音箱同时广播 `_airplay._tcp` 与 `_raop._tcp` 服务记录
- **THEN** 系统 MUST 基于设备唯一标识将两条记录去重合并为单个逻辑设备，而不是生成重复条目

### Requirement: 过滤不兼容或受限设备
系统 MUST 识别并过滤当前 MVP 不支持的接收端（如仅支持旧版 AirPlay 1 的接收端或强制要求未配对家庭密码/PIN 码的设备），避免在默认可用列表中呈现必然连接失败的目标。

#### Scenario: 过滤仅支持旧版 AirPlay 1 的接收端
- **WHEN** 扫描到仅声明旧版 AirPlay 1 协议且缺少 AirPlay 2 缓冲音频/PTP 特性位的接收端
- **THEN** 系统默认不将其暴露为可一键切换的 AirPlay 2 目标，并在诊断信息中记录过滤原因

#### Scenario: 识别需要密码或受限访问的设备
- **WHEN** 扫描到声明强制密码保护或受限家庭访问（非开放免密）的 AirPlay 设备
- **THEN** 系统标记该设备为受限状态，不在默认一键投射列表中误导用户直接连接

### Requirement: 在线状态维护与变更通知
系统 MUST 响应设备的上线、IP/名称变更、离线事件以及手机 Wi-Fi 网络切换，并及时向订阅者发布最新的在线设备快照。

#### Scenario: 音箱离线或 Wi-Fi 断开时清理列表
- **WHEN** 音箱停止广播或手机断开当前 Wi-Fi 网络
- **THEN** 系统从在线列表中移除对应设备（Wi-Fi 断开时清空全部局域网设备），并通知订阅者刷新设备列表

#### Scenario: 按需触发主动探测
- **WHEN** 上层通知开始设备扫描
- **THEN** 系统在局域网内主动发送 mDNS 查询以加速发现处于节能响应状态的音箱，并在收到停止扫描信号后降低后台轮询开销
