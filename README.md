# plugnmeet-oa-sdks

面向企业 OA 客户端的 **PlugNmeet 全端视频会议接入 SDK 集合**（桌面端 Electron + 移动端原生 Android / iOS / 鸿蒙 HarmonyOS NEXT）。

会议主界面由服务端热更新，OA 客户端只需集成一次 SDK 发版，即可在多平台获得原生级音视频、屏幕共享、防息屏、后台保活与优雅退会联动能力。

---

## 一、全端目录与选型总览

| 目录 | 目标平台与技术栈 | 媒体架构 | OA 后端令牌 `client_type` | 接入文档 |
|---|---|---|---|---|
| [`electron/`](./electron) | Electron 22+（Windows / macOS / 统信 UOS & 麒麟 Linux） | Chromium WebRTC + 原生选屏弹窗与系统声音回环 | 默认 `0`（`WEB`） | [electron/README.md](./electron/README.md) |
| [`android/`](./android) | 原生 Android（Kotlin / Java，minSdk 24，零 Compose 依赖） | Hybrid WebView + LiveKit Android SDK 原生推流 & `MediaProjection` 投屏 | 推荐 `"HYBRID_WEB"`（`1`），自动兼容 `0` 降级 | [android/README.md](./android/README.md) |
| [`ios/`](./ios) | 原生 iOS（Swift / Objective-C，iOS 14+，SPM & CocoaPods） | Hybrid `WKWebView` + LiveKit Swift SDK 原生推流 & ReplayKit 投屏 | 推荐 `"HYBRID_WEB"`（`1`），自动兼容 `0` 降级 | [ios/README.md](./ios/README.md) |
| [`harmony/`](./harmony) | 原生鸿蒙 HarmonyOS NEXT（API 12+，ArkTS HAR） | ArkWeb WebRTC + 鸿蒙动态权限 & `backgroundTaskManager` 保活 | 默认 `0`（`WEB`） | [harmony/README.md](./harmony/README.md) |

---

## 二、核心共用能力

- **全端防双开与无缝重进**：内置按 JWT `(room_id, user_id)` 提取会话键去重，配合 `plugnmeet-oa-ext` 的主持人异常重进机制，在线点击直接聚焦原会议，不双开也不踢旧连接。
- **优雅退会联动**：三端均与 `plugNmeet-client` 的 `pnm:request-close` / `__PNM_ALLOW_WINDOW_CLOSE__` 协议打通，点击关闭按钮或返回键直接唤起会议内置「离开还是结束会议？」暗黑弹窗，确认离开/结束后自动关闭原生窗口/页面。
- **安全与体验加固**：按会议域名白名单隔离摄像头/麦克风/录屏权限；主帧外链自动交由系统默认浏览器打开（不影响会议进程与 iframe）；会议期间自动防息屏，关闭后立即释放。

---

## 三、快速验证命令

```bash
# Electron SDK 单元测试（17 项）
cd electron && npm test

# Android SDK 单元测试与 Release AAR 构建
cd android && ./gradlew :sdk:testDebugUnitTest :sdk:assembleRelease

# iOS SDK 核心协议单元测试（macOS / Xcode）
cd ios && swift test --filter PlugNmeetCoreTests
```

---

## 四、发行包下载

各平台开箱即用的压缩包（含 Android 预编译 `.aar`）均可在 GitHub [Releases](../../releases) 页面直接下载。
