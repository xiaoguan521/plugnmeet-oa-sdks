# plugnmeet-electron-sdk

零外部依赖的 **Electron 22+** 视频会议窗口适配 SDK，用于在 OA 桌面端（Windows / macOS / 统信 UOS & 麒麟 Linux）内嵌弹窗打开 PlugNmeet 视频会议页面，一次性解决：

1. **屏幕 / 应用窗口共享选择器**：接管 Electron 22 的 `session.setDisplayMediaRequestHandler`，内置暗黑风「整个屏幕 / 应用窗口」缩略图弹窗（自动过滤选屏器自身，支持刷新、双击共享、Esc 取消）。
2. **跨平台系统声音兼容**：Windows 自动提供「同时共享电脑声音」开关（`audio: 'loopback'`）；macOS 与 Linux 自动跳过回环音频参数避免 `getDisplayMedia` 报错。
3. **跨平台权限自动放行（按域名白名单隔离）**：仅对配置的会议域名放行摄像头、麦克风、屏幕共享、剪贴板、通知与全屏权限，不影响 OA 其他业务页面安全。
4. **macOS 屏幕录制权限引导**：未授权时弹出清晰中文引导提示，避免共享出现空白桌面。
5. **原生窗口关闭与会议联动**：点击右上角 `×` 自动唤起会议内置的「结束会议 / 离开会议」弹窗（支持主持人选择结束全员会议或仅离开，优雅断开信令与媒体）；点击确认离开或结束会议后自动关闭弹窗。
6. **独立顶级窗口与智能防双开**：默认以完全独立的顶级窗口打开（拥有独立任务栏图标，与 OA 主窗口互不遮挡）；按 JWT 内 `(room_id, user_id)` 识别同一会议，即使重签了新 token 也会直接恢复并聚焦原窗口，不双开也不踢旧连接。
7. **防息屏与崩溃恢复**：会议进行中自动阻止屏幕休眠（所有会议窗口关闭后立即释放）；若渲染进程异常崩溃自动弹出中文「重新加载」恢复提示。

> 会议页面仍直接加载线上 URL，OA 桌面端只需接入发版一次，后续会议页面升级优化均由服务端热更新，**无需 OA 桌面端反复发版**。

---

## 一、安装与引入

本 SDK 无任何第三方 npm 依赖，以下任选一种方式集成到 OA 的 Electron 主进程项目：

- **方式 A（最简单）**：直接将 `plugnmeet-electron-sdk` 整个目录复制到 OA 项目的 `electron/libs/plugnmeet-electron-sdk/` 目录。
- **方式 B（本地 npm 依赖）**：在 OA 的 `package.json` 中添加 `"plugnmeet-electron-sdk": "file:./libs/plugnmeet-electron-sdk"` 并执行安装。

> 打包提示：本包使用 `loadFile(path.join(__dirname, 'picker.html'))` 与 `preload: path.join(__dirname, 'picker-preload.js')`，原生兼容 `asar` 打包，无需配置 `asarUnpack`。

---

## 二、快速接入（主进程 3 行代码）

### 方式 1：IPC 触发一键弹窗（最推荐）

在 OA 主进程收到渲染进程「发起会议 / 加入会议」IPC 后，直接调用 `openPlugNmeetWindow`（无需写死域名，SDK 会自动信任 `joinUrl` 及 302 跳转后的会议域名）：

```js
const { ipcMain } = require('electron');
const { openPlugNmeetWindow } = require('./libs/plugnmeet-electron-sdk');

ipcMain.handle('oa:open-meeting', (_event, { joinUrl, title }) => {
  openPlugNmeetWindow(joinUrl, {
    title: title || '视频会议',
    // 可选：使用独立 session 分区，与 OA 主窗口的权限/缓存完全隔离（推荐）
    partition: 'persist:plugnmeet',
  });
});
```

### 方式 2：拦截 OA 页面原本的 `window.open(joinUrl)` 弹窗

如果 OA 前端页面原本是直接 `window.open(joinUrl)` 打开会议（没有单独走 IPC），只需在 OA 主窗口的 `setWindowOpenHandler` 中识别会议链接并转交给 SDK：

```js
const { openPlugNmeetWindow } = require('./libs/plugnmeet-electron-sdk');

oaMainWindow.webContents.setWindowOpenHandler(({ url }) => {
  // 按实际会议域名或入会参数特征识别（以下示例支持域名或 ?access_token=）
  if (url.includes('access_token=')) {
    openPlugNmeetWindow(url, {
      partition: 'persist:plugnmeet',
    });
    return { action: 'deny' };
  }
  return { action: 'allow' };
});
```

### 方式 3：挂载到 OA 自己创建的 `BrowserWindow`

如果 OA 已经有现成的弹窗管理逻辑（自定义图标、位置、单实例管理等），只需在创建完 `meetWin` 后补调用一行 `attachPlugNmeetToWindow`：

```js
const { BrowserWindow } = require('electron');
const { attachPlugNmeetToWindow } = require('./libs/plugnmeet-electron-sdk');

function openMeeting(joinUrl) {
  const meetWin = new BrowserWindow({
    width: 1280,
    height: 800,
    backgroundColor: '#14161a',
    webPreferences: {
      partition: 'persist:plugnmeet', // 推荐与 OA 主窗口隔离 session
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  // 关键：在 loadURL 之前挂载 SDK（仅需这一行）
  attachPlugNmeetToWindow(meetWin, {
    meetingUrl: joinUrl,
  });

  meetWin.loadURL(joinUrl);
  return meetWin;
}
```

> **强烈建议设置 `partition: 'persist:plugnmeet'`**：这样会议窗口拥有独立的持久化 Electron `Session`，不会与 OA 主窗口已有的权限处理器冲突，且静态资源会持久缓存到磁盘，二次进会秒开。

### 方式 4（强烈推荐 · 消灭首次进会等待）：OA 启动后后台静默预热

在 OA 桌面端启动完成后调用 1 行 `warmupPlugNmeet`，SDK 会在空闲 3 秒后悄悄建立 TLS 预连接并将会议页面的 JS/CSS 强缓存资源刷入 `persist:plugnmeet` 磁盘缓存，完成后立即销毁隐藏窗口（零内存常驻、不触发建房或权限弹窗）。用户**人生第一次**点开会议即可像二次打开一样秒进：

```js
const { app } = require('electron');
const { warmupPlugNmeet } = require('./libs/plugnmeet-electron-sdk');

app.whenReady().then(() => {
  // 填入实际会议域名（测试/生产按环境配置传入），与 openPlugNmeetWindow 保持同一个 partition
  warmupPlugNmeet('https://meet.example.com', {
    partition: 'persist:plugnmeet',
  });
});
```

---

## 三、API 参数说明

### `openPlugNmeetWindow(joinUrl, options)`

| 参数 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `joinUrl` | `string` | 必填 | 完整入会地址（如 `https://meet.example.com/?access_token=...`） |
| `options.title` | `string` | `'视频会议'` | 窗口标题 |
| `options.icon` | `string \| NativeImage` | — | 窗口图标路径或 `NativeImage`（等价于 `browserWindowOptions.icon`） |
| `options.width` / `height` | `number` | `1280` / `800` | 初始宽高 |
| `options.minWidth` / `minHeight` | `number` | `960` / `640` | 最小宽高 |
| `options.partition` | `string` | 默认 session | 推荐传 `'persist:plugnmeet'` 实现权限与会话隔离 |
| `options.allowedOrigins` | `string[]` | 自动取 `joinUrl` origin | 额外允许的会议域名白名单 |
| `options.allowAudioLoopback` | `boolean` | `true` | Windows 选屏弹窗是否显示「同时共享电脑声音」勾选框 |
| `options.enableLeaveConfirm` | `boolean` | `true` | 点击右上角 `×` 时联动会议内置「离开/结束会议」弹窗，离开后自动关窗 |
| `options.preventDisplaySleep` | `boolean` | `true` | 会议窗口打开期间自动防止系统息屏，所有会议窗口关闭后自动释放 |
| `options.enableCrashRecovery` | `boolean` | `true` | 渲染进程异常崩溃时弹出中文「重新加载」恢复确认框 |
| `options.attachToParent` | `boolean` | `false` | 默认 `false`（强制独立顶级窗口，忽略 `parent`）；仅显式设 `true` 时绑定父窗口 |
| `options.reuseExistingWindow` | `boolean` | `true` | 默认 `true`：同一 `(room_id, user_id)`（或相同 `access_token`）重复打开时直接恢复并聚焦已有窗口，不重复新建 |
| `options.proxyConfig` | `ProxyConfig` | — | 可选代理配置；若部分 Windows 终端因系统 WPAD 代理自动探测导致首屏卡顿或 `ws` 挂起，可传 `{ mode: 'direct' }` 直连 |
| `options.onClosed` | `() => void` | — | 会议窗口关闭时的生命周期回调 |
| `options.openExternalLinks` | `boolean` | `true` | 拦截 `window.open` 外链/附件下载并转交系统默认浏览器打开 |
| `options.browserWindowOptions` | `object` | `{}` | 透传给 Electron `BrowserWindow` 的额外参数 |

### `attachPlugNmeetToWindow(win, options)`
支持除窗口尺寸外上述全部配置项；如与 OA 共用默认 `session`，可通过 `fallbackPermissionRequestHandler` / `fallbackPermissionCheckHandler` 保留 OA 自身其他域名的权限策略。

---

## 四、多平台联调与打包注意事项

### 1. Windows（Win10 / Win11）
- 开箱即用，支持选择整个屏幕 / 单个应用窗口，默认勾选「同时共享电脑声音」（`audio: 'loopback'`）。
- 如部分老旧电脑声卡驱动不支持回环音频，用户取消勾选或由会议 Web 端自动降级仅共享画面。

### 2. macOS
- Electron 打包 `Info.plist` 必须声明摄像头与麦克风用途描述，否则系统会直接拒绝权限：
  - `NSCameraUsageDescription`
  - `NSMicrophoneUsageDescription`
- **屏幕录制权限**：macOS 要求用户在「系统设置 → 隐私与安全性 → 屏幕与系统音频录制」中手动勾选 OA 桌面端并重启应用。本 SDK 会在未授权时自动弹出中文引导提示。
- Electron 22 在 macOS 上不支持系统音频回环，弹窗已自动仅共享画面，避免报错。

### 3. 国产信创 Linux（统信 UOS / 银河麒麟 V10）
- **X11 桌面环境（绝大多数 UOS / 麒麟默认）**：开箱即用，直接列出所有屏幕与应用窗口。
- **Wayland 桌面环境**：需在主进程 `app.whenReady()` 之前添加启用 PipeWire 屏幕采集开关：
  ```js
  if (process.platform === 'linux') {
    app.commandLine.appendSwitch('enable-features', 'WebRTCPipeWireCapturer');
  }
  ```
- Linux 下 Electron 22 同样自动仅共享画面（不含系统回环音频）。

---

## 五、运行单元测试

```bash
cd plugnmeet-electron-sdk
npm test
```
