# plugnmeet-ios-sdk

面向原生 iOS OA 客户端（支持 **Swift / Objective-C**，支持 **SPM / CocoaPods**，iOS 14.0+）的 **Hybrid 混合模式视频会议 SDK**：

- **WKWebView 渲染完整会场 UI**（后续界面优化由服务端热更新，OA App 无需发版）。
- **LiveKit Swift SDK 负责原生推流与系统级投屏**：H.264 硬件编码、`AVAudioSession` 后台音频保活、ReplayKit 全系统屏幕共享。
- **开箱即用原生体验**：禁止 `<video>` 自动全屏劫持、免手势自动播放、动态摄像头/麦克风权限、防锁屏（`isIdleTimerDisabled`）、退会联动自动关闭页面、外链跳 Safari、相同会议去重。

---

## 一、集成方式

### 方式 A：Swift Package Manager（推荐）
1. 将 `plugnmeet-ios-sdk` 文件夹放入 OA iOS 工程目录（如 `Packages/plugnmeet-ios-sdk`）。
2. 在 Xcode 中选择 `File -> Add Package Dependencies... -> Add Local...`，选中 `plugnmeet-ios-sdk`，勾选 `PlugNmeetSDK`。

### 方式 B：CocoaPods
将 `plugnmeet-ios-sdk` 放入工程目录后，在 `Podfile` 中添加：
```ruby
pod 'PlugNmeetSDK', :path => './plugnmeet-ios-sdk'
```
然后执行 `pod install`。

---

## 二、快速调用（1 行代码）

### Swift 调用
```swift
import PlugNmeetSDK

let options = PlugNmeetOptions()
options.title = "部门周会"
options.keepScreenOn = true
options.enableBackgroundAudio = true
// 若配置了 ReplayKit 投屏扩展，填入其 Bundle ID
options.broadcastExtensionBundleId = "com.yourcompany.oa.BroadcastExtension"

PlugNmeetSDK.openMeeting(
    from: self,
    joinUrl: "https://meet.example.com/?access_token=YOUR_JWT_TOKEN",
    options: options,
    delegate: self
)
```

### Objective-C 调用
```objc
@import PlugNmeetSDK;

PlugNmeetOptions *options = [[PlugNmeetOptions alloc] init];
options.title = @"部门周会";
options.keepScreenOn = YES;
options.enableBackgroundAudio = YES;

[PlugNmeetSDK openMeetingFrom:self
                      joinUrl:@"https://meet.example.com/?access_token=YOUR_JWT_TOKEN"
                      options:options
                     delegate:self];
```

---

## 三、Xcode 必配项（Info.plist & 后台音频）

1. **主 App `Info.plist` 权限说明**：
   ```xml
   <key>NSCameraUsageDescription</key>
   <string>用于视频会议中开启摄像头画面</string>
   <key>NSMicrophoneUsageDescription</key>
   <string>用于视频会议中进行语音通话</string>
   ```
2. **后台音频保活**：在 Xcode 主 App Target -> `Signing & Capabilities` -> 添加 `Background Modes` -> 勾选 **`Audio, AirPlay, and Picture in Picture`** 与 **`Voice over IP`**。

---

## 四、iOS 全系统屏幕共享配置（ReplayKit Broadcast Upload Extension）

苹果系统要求跨 App 屏幕共享必须通过 Broadcast Upload Extension 完成，本 SDK 已提供开箱即用模板 `BroadcastExtensionTemplate/PlugNmeetBroadcastSampleHandler.swift`：

1. 在 Xcode 中 `File -> New -> Target... -> Broadcast Upload Extension`（取消勾选 Include UI Extension），命名例如 `BroadcastExtension`。
2. 同时为主 App 与 `BroadcastExtension` 添加 `App Groups` Capability，并勾选同一个 Group ID（例如 `group.com.yourcompany.oa`）。
3. 在主 App 的 `Info.plist` 新增两项，并在 **`BroadcastExtension` 的 `Info.plist` 中同样新增 `RTCAppGroupIdentifier`**（若扩展 Bundle ID 不是 `.broadcast` 后缀，扩展必须配置此项才能定位共享 Socket）：
   ```xml
   <key>RTCScreenSharingExtension</key>
   <string>com.yourcompany.oa.BroadcastExtension</string>
   <key>RTCAppGroupIdentifier</key>
   <string>group.com.yourcompany.oa</string>
   ```
4. 为 `BroadcastExtension` Target 添加 `LiveKit` 依赖，并用 `BroadcastExtensionTemplate/PlugNmeetBroadcastSampleHandler.swift` 覆盖其 `SampleHandler.swift`。

> 若暂不需要 iOS 端发起屏幕共享，可跳过第四步，只需设 `options.useBroadcastScreenShare = false` 即可（观看他人屏幕共享完全不受影响）。

---

## 五、OA 后端令牌配置

OA 后端调用 `POST /ext/oa/meeting/create`（或 `getJoinToken`）为 iOS 端签发令牌时，传 `"client_type": "HYBRID_WEB"`（或 `1`）即可启用原生推流模式；不传则自动兼容降级为标准 Web 模式。

---

## 六、原生会话心跳与锁屏验证

原生 LiveKit 连接成功后，SDK 向会议页同源的 `POST /api/nativeHeartbeat` 发送 HTTPS 心跳。成功后间隔 15 秒再次发送，约每 3 分钟请求令牌续期。请求使用会议 JWT 和当前原生参与者 SID，凭据只保存在内存。此流程独立于 WKWebView 的 JavaScript 计时器和桥接 PONG。

请先部署支持该接口的会议服务端，使用允许来源中带 `access_token` 的 HTTPS 入会地址，并签发 `HYBRID_WEB` 令牌。代理需保留 `Authorization`、`X-Pnm-Participant-Sid`、`X-Pnm-Renew` 请求头，以及 `X-Pnm-Token` 响应头。不要记录这些头的值或完整入会链接。

接口返回 204 后 SDK 才认定本次心跳成功。网络故障、408、429 和 5xx 会限速重试。鉴权拒绝、会话失效、HTTP 跳转及旧服务端返回的 HTML 会停止本轮心跳。请求不会跟随重定向。日志通过 `plugNmeetDidLog(tag:message:)` 输出，首次成功及故障恢复时可看到 `Heartbeat` 和 `Native heartbeat acknowledged`，正常的每次续期不重复输出日志。

原生重连期间取消当前请求，连接恢复后使用当前 SID，并在同一次入会内沿用已续期令牌。终止性断开、`TEARDOWN`、主动离会、宿主关闭页面和控制器销毁时停止请求并清除凭据，同时恢复 SDK 管理的屏幕常亮状态。新会议会等待旧连接清理完成，媒体操作会等待原生初始化完成。取消或旧连接事件不会覆盖 Web 页面已经显示的真实离会原因。

默认 `enableBackgroundAudio = true` 时，SDK 管理会议的音频会话并在结束时尝试恢复进入会议前的设置。OA 宿主如果手动管理音频会话，可将此项设为 `false`，并负责协调后台音频能力及其自身的其他音频业务。

原生心跳不能为已挂起或已终止的 App 获取后台执行时间。宿主仍需正确配置后台音频，并在真实会议中收发音频。请分别测试亮屏切后台和连续锁屏至少 10 分钟，由另一独立参会端确认共享音频连续、名单正确。另测静音、切换音源、来电打断、网络恢复和主持人移除，确认退出后不再发送请求，ReplayKit 与音频会话完成清理。

本地核心测试可执行以下命令，其中 10 分钟续期使用模拟时钟。

```sh
cd plugnmeet-oa-sdks/ios
swift test
```
