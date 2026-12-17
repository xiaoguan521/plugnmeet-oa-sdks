# plugnmeet-android-sdk

面向原生 Android OA 客户端（支持 **Kotlin / Java**，零 Jetpack Compose 依赖，Android 7.0+ / `minSdk 24`）的 **Hybrid 混合模式视频会议 SDK**：

- **WebView 渲染完整会场 UI**（后续会议界面改版由服务端热更新，OA App 无需发版）。
- **原生 LiveKit Android SDK 负责音视频推流与系统级屏幕共享**，使用 H.264 硬件编码、系统 `MediaProjection` 投屏和前台服务。
- **自动向下兼容**：OA 后端签发 `client_type = HYBRID_WEB (1)` 令牌时自动走原生推流；若签发普通 `WEB (0)` 令牌则自动降级走 WebView WebRTC，绝不报错。
- **开箱即用原生交互**：动态权限申请、防息屏、物理返回键联动会议内置「离开/结束会议」弹窗（点完自动关闭 Activity）、外链自动跳系统浏览器、相同会议去重不重复打开。

---

## 一、集成方式

### 方式 A：源码 Module 集成（推荐）
1. 将 `plugnmeet-oa-sdks/android/sdk` 复制到 OA Android 工程根目录并命名为 `plugnmeet-sdk`。
2. 在 OA 工程 `settings.gradle`（或 `settings.gradle.kts`）引入：
   ```kotlin
   include(":plugnmeet-sdk")
   ```
3. 在 OA 工程 `settings.gradle` 的 `repositories` 中确保包含 `google()`、`mavenCentral()` 与 `maven("https://jitpack.io")`。
4. 在 OA App 模块 `build.gradle` 添加依赖：
   ```kotlin
   implementation(project(":plugnmeet-sdk"))
   ```

### 方式 B：AAR 集成
若使用构建生成的 `sdk-release.aar`，将其放入 `app/libs/` 后在 `app/build.gradle` 添加：
```kotlin
implementation(files("libs/sdk-release.aar"))
implementation("io.livekit:livekit-android:2.27.0")
implementation("androidx.core:core-ktx:1.13.1")
implementation("androidx.appcompat:appcompat:1.7.0")
implementation("androidx.activity:activity-ktx:1.9.3")
implementation("androidx.webkit:webkit:1.11.0")
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
implementation("com.squareup.okhttp3:okhttp:4.12.0")
```

> 权限与组件（`PlugNmeetMeetingActivity`、`PlugNmeetKeepAliveService`、Android 14+ `foregroundServiceType`、ProGuard 混淆规则）均已内置在 SDK 的 `AndroidManifest.xml` 与 `consumer-rules.pro` 中，Gradle 会自动合并，OA 主工程无需重复配置。

---

## 二、快速调用（1 行代码）

### Kotlin 调用
```kotlin
import com.plugnmeet.sdk.PlugNmeetOptions
import com.plugnmeet.sdk.PlugNmeetSDK

PlugNmeetSDK.openMeeting(
    context = this,
    joinUrl = "https://meet.example.com/?access_token=YOUR_JWT_TOKEN",
    options = PlugNmeetOptions(
        title = "部门周会",
        keepScreenOn = true,
        enableBackgroundKeepAlive = true
    )
)
```

### Java 调用
```java
import com.plugnmeet.sdk.PlugNmeetOptions;
import com.plugnmeet.sdk.PlugNmeetSDK;

PlugNmeetOptions options = new PlugNmeetOptions.Builder()
        .setTitle("部门周会")
        .setKeepScreenOn(true)
        .setEnableBackgroundKeepAlive(true)
        .build();

PlugNmeetSDK.openMeeting(this, "https://meet.example.com/?access_token=YOUR_JWT_TOKEN", options);
```

### 可选生命周期监听
```kotlin
PlugNmeetSDK.setListener(object : PlugNmeetListener {
    override fun onMeetingOpened(joinUrl: String) { /* 会议打开 */ }
    override fun onMeetingClosed(reason: String) { /* 会议关闭 */ }
    override fun onMeetingError(message: String, context: String?) { /* 错误上报 */ }
})
```

---

## 三、OA 后端令牌配置（启用原生推流 & 屏幕共享）

OA 后端调用 `POST /ext/oa/meeting/create`（或 PlugNmeet `getJoinToken`）为 Android 端签发令牌时，在 `host` / `user_info` 中传：
```json
{
  "client_type": "HYBRID_WEB"
}
```
（也支持传数字 `1`；不传则默认 `0` 走标准 Web 模式，依然可正常音视频参会，但屏幕共享和后台保活需 `HYBRID_WEB`。）

### 锁屏时的原生心跳

先更新会议服务端和 Web 客户端，再集成新版 SDK。使用允许来源的 HTTPS 入会页，入会地址带 `access_token`，开启 `enableBackgroundKeepAlive`。反向代理需将同源 `POST /api/nativeHeartbeat` 转发到会议服务端，并保留 `Authorization`、`X-Pnm-Participant-Sid`、`X-Pnm-Renew` 请求头和 `X-Pnm-Token` 响应头。避免记录这些头的值。

原生 LiveKit 连接成功后，前台服务立即发送一次心跳，成功后每隔 15 秒发送一次，约每 3 分钟请求续期。凭据只保存在内存。接口返回 204 表示当次校验通过。网络错误、408、429 或 5xx 会重试。鉴权被拒、会话失效或旧服务端没有实现此接口时，停止该轮原生心跳。Web 信令仍独立运行。

离会、终止性断开或收到 `TEARDOWN` 后，SDK 会取消在途心跳并停止前台服务，服务销毁时释放唤醒锁。验收时请用另一台设备确认全程能听到共享音频，并在离会后检查通知和唤醒锁已消失。

---

## 四、本地编译与单测

```bash
cd plugnmeet-oa-sdks/android
./gradlew :sdk:testDebugUnitTest :sdk:assembleRelease
```
产物位于 `sdk/build/outputs/aar/sdk-release.aar`。
