# plugnmeet-harmony-sdk

面向 **HarmonyOS NEXT（API 12+ / ArkTS Stage 模型）** 原生 OA 客户端的视频会议 HAR SDK：

- **基于 ArkWeb（Chromium 内核原生 WebRTC）+ 鸿蒙原生系统能力增强**：无需编译维护非官方 C++ LiveKit 移植库，零额外原生 `.so` 包体负担，后续会议 UI 优化由服务端直接热更新。
- **开箱即用原生体验**：
  - 自动动态申请 `CAMERA` / `MICROPHONE` 权限并按域名白名单响应 ArkWeb `onPermissionRequest`；
  - 自动关闭媒体播放手势限制（`mediaPlayGestureAccess(false)`），入会即听见远端声音；
  - 内置 `backgroundTaskManager` 后台音频录制长时任务保活（切后台不断麦）；
  - 自动开启屏幕常亮（`window.setWindowKeepScreenOn`），退会立即释放；
  - 支持侧滑/物理返回键通过 `PlugNmeetController.requestGracefulClose()` 呼出会议内置「离开/结束会议」弹窗，点完自动回调 `onMeetingClosed` 退出页面；
  - 外链自动跳转系统浏览器。

> **架构说明**：LiveKit 官方暂未发布 HarmonyOS NEXT 原生 ArkTS SDK，因此鸿蒙端接入时 OA 后端签发令牌**不需要**传 `client_type: "HYBRID_WEB"`，保持默认 `WEB (0)` 即可正常完成全部音视频、聊天、邀请、观看共享屏幕与录制功能。

---

## 一、集成方式（DevEco Studio 5.x）

1. 将 `plugnmeet-harmony-sdk` 整个目录复制到 OA 鸿蒙工程根目录下（如 `libs/plugnmeet-harmony-sdk`）。
2. 在 OA 主模块（如 `entry`）的 `oh-package.json5` 中添加本地依赖：
   ```json5
   {
     "dependencies": {
       "plugnmeet-harmony-sdk": "file:../libs/plugnmeet-harmony-sdk"
     }
   }
   ```
3. 在 DevEco Studio 点击 `Sync Now` 同步依赖。

---

## 二、主模块 `module.json5` 必配项

在 OA 主模块 `entry/src/main/module.json5` 中声明权限与后台音频长时任务：

```json5
{
  "module": {
    "abilities": [
      {
        "name": "EntryAbility",
        "backgroundModes": [
          "audioPlayback",
          "audioRecording"
        ]
      }
    ],
    "requestPermissions": [
      {
        "name": "ohos.permission.INTERNET"
      },
      {
        "name": "ohos.permission.CAMERA",
        "reason": "$string:meeting_camera_reason",
        "usedScene": {
          "abilities": ["EntryAbility"],
          "when": "inuse"
        }
      },
      {
        "name": "ohos.permission.MICROPHONE",
        "reason": "$string:meeting_mic_reason",
        "usedScene": {
          "abilities": ["EntryAbility"],
          "when": "inuse"
        }
      },
      {
        "name": "ohos.permission.KEEP_BACKGROUND_RUNNING"
      }
    ]
  }
}
```

---

## 三、快速接入示例（独立会议页面）

```ets
import { router } from '@kit.ArkUI';
import {
  PlugNmeetController,
  PlugNmeetMeetingView
} from 'plugnmeet-harmony-sdk';

interface MeetingPageParams {
  joinUrl: string;
  title?: string;
}

@Entry
@Component
struct MeetingPage {
  private meetingController: PlugNmeetController = new PlugNmeetController();
  private joinUrl: string = '';
  private title: string = '视频会议';

  aboutToAppear(): void {
    const params = router.getParams() as MeetingPageParams | undefined;
    this.joinUrl = params?.joinUrl ?? '';
    this.title = params?.title ?? '视频会议';
  }

  // 拦截系统返回手势，联动会议内置「离开/结束会议」弹窗
  onBackPress(): boolean {
    return this.meetingController.requestGracefulClose();
  }

  build() {
    Column() {
      PlugNmeetMeetingView({
        joinUrl: this.joinUrl,
        controller: this.meetingController,
        options: {
          title: this.title,
          keepScreenOn: true,
          enableBackgroundKeepAlive: true,
          enableLeaveConfirm: true
        },
        callbacks: {
          onMeetingClosed: (reason: string): void => {
            console.info(`Meeting closed: ${reason}`);
            router.back();
          },
          onMeetingError: (msg: string): void => {
            console.error(`Meeting error: ${msg}`);
          }
        }
      })
    }
    .width('100%')
    .height('100%')
    .backgroundColor('#14161A')
  }
}
```
