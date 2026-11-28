# driveIn

**Turn a car head unit into a cast receiver.**

[English](README.md) · [简体中文](README.zh-CN.md)

driveIn is a pair of Android apps that lets you cast video from a phone to an in-car head unit — either as a standard DLNA/AirPlay target (nothing to install on the phone) or as a low-latency full-screen mirror with audio.

It is built for Chinese head units (e.g. BYD DiLink) that run an old Android build on modest hardware, where generic solutions like the Kodi app are heavy, slow to start and awkward to use on a touch screen.

---

## Features

| Capability | Mechanism | Phone app required |
|---|---|---|
| Cast from video apps (Tencent Video, iQIYI, Bilibili…) | AirPlay discovery + DLNA control | No |
| Full-screen mirroring with audio | H.264 video + AAC audio over TCP | Yes |
| Automatic device discovery | mDNS + subnet port scan | — |
| Playback control (play / pause / seek / volume) | UPnP AVTransport & RenderingControl | No |

## How it works

### 1. Casting from video apps — the two-protocol trick

The important finding from testing: **the cast list seen in Chinese video apps is not plain DLNA.**

Tencent Video, for example, uses two protocols at once:

```
Phase 1 — discovery (AirPlay / mDNS)
  receiver publishes _airplay._tcp with features=0x20F7
  → the device shows up in the app's cast list

Phase 2 — control (DLNA / UPnP)
  client fetches /scpd/avt.xml, then sends
  SetAVTransportURI / Play over SOAP
  → playback actually starts
```

Missing either phase fails:

- DLNA only → device is reachable but never appears in the list
- AirPlay only → device appears but pressing it does nothing

driveIn implements both, plus the SCPD service descriptions that clients fetch before casting.

### 2. Full-screen mirroring

For apps that have no DLNA path (Douyin, Quark browser, games…), driveIn falls back to screen mirroring:

```mermaid
graph LR
    subgraph Phone["Phone (com.drivein.sender)"]
        A[MediaProjection] --> B[H.264 encoder]
        C[AudioPlaybackCapture] --> D[AAC encoder]
    end
    subgraph Car["Head unit (com.drivein.receiver)"]
        E[TCP :9638 video] --> F[MediaCodec decoder]
        G[TCP :9640 audio] --> H[AudioTrack]
        F --> I[SurfaceView]
    end
    B -->|LAN| E
    D -->|LAN| G
```

Default encoding profile is tuned for weak hardware: H.264, 6 Mbps CBR, 24 fps, B-frames disabled, 1 s keyframe interval.

### 3. Device discovery

The phone app looks for the head unit through two parallel channels:

1. mDNS (`_drivein._tcp`) — fast when it works
2. Subnet port scan on 9638 — reliable fallback, since Android 14's `resolveService` frequently never calls back

## Requirements

| | Minimum | Recommended |
|---|---|---|
| Head unit | Android 8.0 (API 26), 720p | Android 9+, 1080p |
| Phone (mirroring only) | Android 10 (API 29) | Android 13+ |
| Network | Same LAN | 5 GHz Wi-Fi or USB tethering |

Audio capture uses `AudioPlaybackCapture`, which requires Android 10+. Apps that mark their content as non-capturable (some DRM-protected services) will stream video without sound — this is a platform restriction, not a bug.

## Build

Requirements: JDK 17+, Android SDK 34.

```bash
# head unit receiver
./gradlew :app:assembleRelease

# phone sender
./gradlew :sender:assembleRelease
```

Artifacts:

```
app/build/outputs/apk/release/app-release.apk
sender/build/outputs/apk/release/sender-release.apk
```

Both `debug` and `release` builds are signed with the project keystore, so a `debug` build can be installed over a `release` build without uninstalling.

## Project structure

```
driveIn/
├── app/        # head unit receiver — com.drivein.receiver
│   ├── discovery/    SSDP, device description, SCPD
│   ├── control/      SOAP (AVTransport / RenderingControl / ConnectionManager)
│   ├── event/        GENA subscriptions
│   ├── airplay/      AirPlay v1 endpoints + mDNS publisher
│   ├── media/        ExoPlayer wrapper
│   └── mirror/       TCP receiver + MediaCodec decoder
├── sender/     # phone sender — com.drivein.sender
│   ├── DeviceDiscovery.kt   mDNS + subnet scan
│   ├── MirrorSender.kt      screen capture + H.264 encoding
│   ├── AudioCapture.kt      playback capture + AAC encoding
│   └── MirrorService.kt     foreground service (Android 14 requirement)
├── keystore/   # signing certificate
└── docs/       # design document (Chinese)
```

Single Gradle build, two `com.android.application` modules. `./gradlew assembleRelease` builds both; use `:app:` or `:sender:` prefixes to build one.

## Tested on

- BYD Qin PLUS DM-i (DiLink, Android 9, 1280×800)
- Lenovo TB-J606F (Android 12, 1200×2000)
- Xiaomi / HyperOS (Android 14)

## Known limitations

| Limitation | Reason |
|---|---|
| Bilibili, Quark browser and other LeBo-based apps cannot be cast directly | Proprietary, encrypted protocol; mirroring is the workaround |
| DRM-protected content cannot be cast | Official SDKs validate the receiving device |
| 4K / high-bitrate mirroring | 2.4 GHz Wi-Fi sustains only 5–15 Mbps in practice |
| Audio requires Android 10+ on the phone | `AudioPlaybackCapture` API level |
| No Miracast sink | Requires system-level permissions unavailable to third-party apps |

## Troubleshooting

| Symptom | First thing to check |
|---|---|
| Device never appears in the cast list | Phone and head unit on the same subnet; router "AP isolation" disabled |
| Device appears but casting fails | Head unit log — long-press the idle screen in the receiver app |
| Mirroring connects but screen stays black | A previous connection may still hold the port; restart both apps |
| No audio | Phone app → "查看日志"; look for `audio recording started` |

Both apps keep an in-app log: the receiver shows it on long-press, the sender has a "查看日志" button. This is usually faster than attaching a debugger.

## License

MIT — see [LICENSE](LICENSE).
