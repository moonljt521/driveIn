# driveIn

**把车机变成一台投屏接收器。**

[English](README.md) · [简体中文](README.zh-CN.md)

driveIn 是一对 Android 应用，可以把手机上的内容投到车机屏上：既能让视频 App 像投电视一样直接投屏（手机端零安装），也能做低延迟的整屏镜像（含声音）。

它专为国内车机（如比亚迪 DiLink）设计 —— 这类设备往往跑着较老的 Android、性能有限，而 Kodi 之类的通用方案太重、启动慢，在触摸屏上也并不好用。

---

## 功能

| 能力 | 实现方式 | 手机端是否需要装 App |
|---|---|---|
| 视频 App 投屏（腾讯视频、爱奇艺、B站…） | AirPlay 发现 + DLNA 控制 | 不需要 |
| 整屏镜像（画面 + 声音） | H.264 视频 + AAC 音频，走 TCP | 需要 |
| 自动发现车机 | mDNS + 网段端口扫描 | — |
| 播放控制（播放/暂停/进度/音量） | UPnP AVTransport 与 RenderingControl | 不需要 |

## 工作原理

### 一、视频 App 投屏：双协议组合

实测得到的关键结论：**国内视频 App 的投屏列表并不是纯 DLNA。**

以腾讯视频为例，它同时用两套协议：

```
阶段一 — 发现（AirPlay / mDNS）
  接收端广播 _airplay._tcp，TXT 带 features=0x20F7
  → 设备出现在 App 的投屏列表里

阶段二 — 控制（DLNA / UPnP）
  客户端先拉 /scpd/avt.xml，再发 SOAP 的
  SetAVTransportURI / Play
  → 画面真正开始播放
```

缺哪一个都不行：

- 只做 DLNA → 设备可达，但列表里不出现
- 只做 AirPlay → 列表里能看到，但点了没反应

driveIn 两套都实现了，并且补齐了客户端投屏前必拉的 SCPD 服务描述文档。

### 二、整屏镜像

对于没有 DLNA 入口的 App（抖音、夸克浏览器、游戏……），driveIn 走镜像通道：

```mermaid
graph LR
    subgraph Phone["手机端 com.drivein.sender"]
        A[MediaProjection 录屏] --> B[H.264 编码]
        C[AudioPlaybackCapture] --> D[AAC 编码]
    end
    subgraph Car["车机端 com.drivein.receiver"]
        E[TCP :9638 视频] --> F[MediaCodec 解码]
        G[TCP :9640 音频] --> H[AudioTrack]
        F --> I[SurfaceView]
    end
    B -->|局域网| E
    D -->|局域网| G
```

默认编码参数按低配硬件调优：H.264、6 Mbps CBR、24 fps、关闭 B 帧、关键帧间隔 1 秒。

### 三、设备发现

手机端用两条并行通道找车机：

1. mDNS（`_drivein._tcp`）—— 通的时候很快
2. 网段 9638 端口扫描 —— 兜底方案，因为 Android 14 的 `resolveService` 经常不回调

## 环境要求

| | 最低 | 推荐 |
|---|---|---|
| 车机 | Android 8.0 (API 26)，720p | Android 9+，1080p |
| 手机（仅镜像需要） | Android 10 (API 29) | Android 13+ |
| 网络 | 同一局域网 | 5GHz Wi-Fi 或 USB 网络共享 |

音频采集依赖 `AudioPlaybackCapture`，需要 Android 10+。若某个 App 声明了"不允许被录制"（部分版权内容），镜像会只有画面没有声音 —— 这是系统限制，不是缺陷。

## 构建

需要 JDK 17+ 与 Android SDK 34。

```bash
# 车机端
./gradlew :app:assembleRelease

# 手机端
./gradlew :sender:assembleRelease
```

产物：

```
app/build/outputs/apk/release/app-release.apk
sender/build/outputs/apk/release/sender-release.apk
```

`debug` 与 `release` 均使用项目正式证书签名，因此 debug 包可以直接覆盖安装 release 包，无需先卸载。

## 项目结构

```
driveIn/
├── app/        # 车机端 — com.drivein.receiver
│   ├── discovery/    SSDP、设备描述、SCPD
│   ├── control/      SOAP（AVTransport / RenderingControl / ConnectionManager）
│   ├── event/        GENA 事件订阅
│   ├── airplay/      AirPlay v1 端点 + mDNS 广播
│   ├── media/        ExoPlayer 封装
│   └── mirror/       TCP 接收 + MediaCodec 解码
├── sender/     # 手机端 — com.drivein.sender
│   ├── DeviceDiscovery.kt   mDNS + 网段扫描
│   ├── MirrorSender.kt      录屏 + H.264 编码
│   ├── AudioCapture.kt      音频旁路采集 + AAC 编码
│   └── MirrorService.kt     前台服务（Android 14 强制要求）
├── keystore/   # 签名证书
└── docs/       # 设计文档
```

单个 Gradle 构建，两个 `com.android.application` 模块。`./gradlew assembleRelease` 会同时构建两端；只构建一端时加 `:app:` 或 `:sender:` 前缀。

## 已验证设备

- 比亚迪 秦PLUS DM-i（DiLink，Android 9，1280×800）
- 联想 TB-J606F（Android 12，1200×2000）
- 小米 / HyperOS（Android 14）

## 已知限制

| 限制 | 原因 |
|---|---|
| B站、夸克浏览器等乐播系 App 无法直接投屏 | 协议私有且加密，只能改用镜像 |
| DRM 保护内容无法投屏 | 官方 SDK 会校验接收设备 |
| 4K / 高码率镜像 | 2.4GHz Wi-Fi 实测吞吐只有 5~15 Mbps |
| 音频要求手机 Android 10+ | `AudioPlaybackCapture` 的 API 限制 |
| 不支持 Miracast 接收 | 需要系统级权限，第三方 App 无法获取 |

## 排障

| 现象 | 先查什么 |
|---|---|
| 投屏列表里看不到设备 | 手机与车机是否同一网段；路由器是否开了"AP 隔离" |
| 能看到设备但投不上 | 车机端日志 —— 在接收端界面长按空白处 |
| 镜像连上了但黑屏 | 上一次连接可能还占着端口，两端 App 都重启一次 |
| 没有声音 | 手机端「查看日志」，看有没有 `audio recording started` |

两端都内置了日志：车机端长按屏幕查看，手机端有「查看日志」按钮。通常比接调试器更快。

## License

MIT —— 见 [LICENSE](LICENSE)。
