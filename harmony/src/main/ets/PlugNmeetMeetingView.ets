import { abilityAccessCtrl, common, Permissions, Want } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { webview } from '@kit.ArkWeb';
import { BusinessError } from '@kit.BasicServicesKit';
import { PlugNmeetCallbacks, PlugNmeetOptions } from './PlugNmeetOptions';
import { PlugNmeetOriginGuard } from './PlugNmeetOriginGuard';
import { PlugNmeetKeepAlive } from './PlugNmeetKeepAlive';
import { PlugNmeetController } from './PlugNmeetController';

/**
 * Named class instance required by HarmonyOS ArkWeb `javaScriptProxy` so prototype
 * methods are reliably exposed on `window.PnmNative`.
 */
class PnmNativeJsProxy {
  private readonly onClose: () => void;

  constructor(onClose: () => void) {
    this.onClose = onClose;
  }

  closeMeeting(): void {
    this.onClose();
  }
}

const INJECT_MARKER_JS: string = 'window.__PNM_MOBILE_SDK__ = true;';
const PROBE_CLOSE_JS: string =
  '(function(){try{if(window.__PNM_ALLOW_WINDOW_CLOSE__)return "allow-direct";var ev=new CustomEvent("pnm:request-close",{cancelable:true});return window.dispatchEvent(ev)?"unhandled":"handled";}catch(e){return "unhandled";}})()';

/**
 * Reusable HarmonyOS NEXT ArkTS meeting component backed by ArkWeb WebRTC +
 * native camera/mic permissions, VoIP background keep-alive, wake-lock,
 * graceful back-button exit, and external browser routing.
 */
@Component
export struct PlugNmeetMeetingView {
  @Prop joinUrl: string = '';
  options: PlugNmeetOptions = {};
  callbacks: PlugNmeetCallbacks = {};
  controller: PlugNmeetController = new PlugNmeetController();

  @State private validJoinUrl: string = '';
  @State private topSafeAreaVp: number = 0;
  @State private bottomSafeAreaVp: number = 0;
  private webController: webview.WebviewController = new webview.WebviewController();
  private activeWindow: window.Window | null = null;
  private avoidAreaListener: ((data: window.AvoidAreaOptions) => void) | null = null;
  private allowedOrigins: Set<string> = new Set<string>();
  private explicitAllowList: boolean = false;
  private hasCompletedInitialLoad: boolean = false;
  private isClosing: boolean = false;
  private closeProbeInFlight: boolean = false;
  private closeProbeTimerId: number = -1;
  private hostContext: common.UIAbilityContext | null = null;
  private nativeProxy: PnmNativeJsProxy = new PnmNativeJsProxy((): void => {
    this.finishMeeting('user-left');
  });

  aboutToAppear(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    this.hostContext = ctx;

    if (this.options.debugWebView === true) {
      webview.WebviewController.setWebDebuggingAccess(true);
    }

    const trimmedUrl = this.joinUrl.trim();
    if (PlugNmeetOriginGuard.normalizeOrigin(trimmedUrl).length === 0) {
      this.callbacks.onMeetingError?.('无效的会议地址', 'openMeeting');
      this.finishMeeting('invalid-url');
      return;
    }
    this.validJoinUrl = trimmedUrl;

    this.initAllowedOrigins();
    this.controller.bindGracefulClose((): void => {
      this.handleGracefulClose();
    });

    if (this.options.keepScreenOn !== false) {
      void PlugNmeetKeepAlive.setKeepScreenOn(ctx, true);
    }
    if (this.options.enableBackgroundKeepAlive !== false) {
      void PlugNmeetKeepAlive.startBackgroundAudio(ctx);
    }

    // Pre-request camera & microphone permissions so WebRTC joins without friction
    void this.requestHardwarePermissions(['ohos.permission.CAMERA', 'ohos.permission.MICROPHONE']);

    if (this.options.respectSafeArea !== false) {
      void this.initSafeAreaInsets(ctx);
    }

    this.callbacks.onMeetingLog?.('View', `OPEN ${PlugNmeetOriginGuard.normalizeOrigin(trimmedUrl)}`);
    this.callbacks.onMeetingOpened?.(trimmedUrl);
  }

  aboutToDisappear(): void {
    if (this.activeWindow !== null && this.avoidAreaListener !== null) {
      try {
        this.activeWindow.off('avoidAreaChange', this.avoidAreaListener);
      } catch {
        // Ignore
      }
      this.avoidAreaListener = null;
      this.activeWindow = null;
    }
    if (this.closeProbeTimerId !== -1) {
      clearTimeout(this.closeProbeTimerId);
      this.closeProbeTimerId = -1;
    }
    this.controller.bindGracefulClose(null);
    if (this.hostContext !== null) {
      if (this.options.keepScreenOn !== false) {
        void PlugNmeetKeepAlive.setKeepScreenOn(this.hostContext, false);
      }
      void PlugNmeetKeepAlive.stopBackgroundAudio(this.hostContext);
    }
    if (!this.isClosing) {
      this.isClosing = true;
      this.callbacks.onMeetingClosed?.('component-disappeared');
    }
  }

  private async initSafeAreaInsets(ctx: common.UIAbilityContext): Promise<void> {
    try {
      const win = await window.getLastWindow(ctx);
      this.activeWindow = win;
      const sysArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
      const navArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR);
      this.topSafeAreaVp = px2vp(sysArea.topRect.height);
      this.bottomSafeAreaVp = px2vp(navArea.bottomRect.height);

      const listener = (data: window.AvoidAreaOptions): void => {
        if (data.type === window.AvoidAreaType.TYPE_SYSTEM) {
          this.topSafeAreaVp = px2vp(data.area.topRect.height);
        } else if (data.type === window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR) {
          this.bottomSafeAreaVp = px2vp(data.area.bottomRect.height);
        }
      };
      this.avoidAreaListener = listener;
      win.on('avoidAreaChange', listener);
    } catch {
      // Non-immersive window or preview environment; safe to keep 0
    }
  }

  private initAllowedOrigins(): void {
    this.allowedOrigins.clear();
    const list = this.options.allowedOrigins ?? [];
    this.explicitAllowList = list.length > 0;
    for (let i = 0; i < list.length; i++) {
      const norm = PlugNmeetOriginGuard.normalizeOrigin(list[i]);
      if (norm.length > 0) {
        this.allowedOrigins.add(norm);
      }
    }
    const initial = PlugNmeetOriginGuard.normalizeOrigin(this.joinUrl);
    if (initial.length > 0) {
      this.allowedOrigins.add(initial);
    }
  }

  private async requestHardwarePermissions(perms: Permissions[]): Promise<boolean> {
    if (this.hostContext === null || perms.length === 0) {
      return false;
    }
    try {
      const atManager = abilityAccessCtrl.createAtManager();
      const result = await atManager.requestPermissionsFromUser(this.hostContext, perms);
      for (let i = 0; i < result.authResults.length; i++) {
        if (result.authResults[i] !== 0) {
          return false;
        }
      }
      return true;
    } catch {
      return false;
    }
  }

  private handleGracefulClose(): void {
    if (this.isClosing || this.closeProbeInFlight) {
      return;
    }
    if (this.options.enableLeaveConfirm === false) {
      this.finishMeeting('back-pressed');
      return;
    }
    this.closeProbeInFlight = true;
    let settled = false;
    this.closeProbeTimerId = setTimeout((): void => {
      if (settled) {
        return;
      }
      settled = true;
      this.closeProbeInFlight = false;
      this.closeProbeTimerId = -1;
      this.showNativeFallbackDialog();
    }, 600);

    this.webController.runJavaScript(PROBE_CLOSE_JS)
      .then((raw: string) => {
        if (settled) {
          return;
        }
        settled = true;
        this.closeProbeInFlight = false;
        if (this.closeProbeTimerId !== -1) {
          clearTimeout(this.closeProbeTimerId);
          this.closeProbeTimerId = -1;
        }
        const cleaned = raw.trim().replace(/^"|"$/g, '');
        if (cleaned === 'handled') {
          return;
        }
        if (cleaned === 'allow-direct') {
          this.finishMeeting('user-left');
          return;
        }
        this.showNativeFallbackDialog();
      })
      .catch(() => {
        if (settled) {
          return;
        }
        settled = true;
        this.closeProbeInFlight = false;
        if (this.closeProbeTimerId !== -1) {
          clearTimeout(this.closeProbeTimerId);
          this.closeProbeTimerId = -1;
        }
        this.showNativeFallbackDialog();
      });
  }

  private showNativeFallbackDialog(): void {
    AlertDialog.show({
      title: '离开会议确认',
      message: '您当前仍在视频会议中，确认要退出吗？',
      autoCancel: true,
      primaryButton: {
        value: '留在会议',
        action: (): void => {}
      },
      secondaryButton: {
        value: '退出会议',
        fontColor: '#F54A45',
        action: (): void => {
          this.finishMeeting('native-fallback-leave');
        }
      }
    });
  }

  private finishMeeting(reason: string): void {
    if (this.isClosing) {
      return;
    }
    this.isClosing = true;
    if (this.hostContext !== null) {
      if (this.options.keepScreenOn !== false) {
        void PlugNmeetKeepAlive.setKeepScreenOn(this.hostContext, false);
      }
      void PlugNmeetKeepAlive.stopBackgroundAudio(this.hostContext);
    }
    this.callbacks.onMeetingClosed?.(reason);
  }

  private openExternalBrowser(targetUrl: string): void {
    if (this.hostContext === null) {
      return;
    }
    const want: Want = {
      action: 'ohos.want.action.viewData',
      entities: ['entity.system.browsable'],
      uri: targetUrl
    };
    this.hostContext.startAbility(want).catch((err: BusinessError) => {
      console.warn(`[PlugNmeetMeetingView] openExternalBrowser failed: ${err.code} ${err.message}`);
    });
  }

  build() {
    Column() {
      if (this.validJoinUrl.length > 0) {
        Web({ src: this.validJoinUrl, controller: this.webController })
          .width('100%')
          .height('100%')
          .backgroundColor('#14161A')
          .javaScriptAccess(true)
          .domStorageAccess(true)
          .mediaPlayGestureAccess(false)
          .mixedMode(MixedMode.Compatible)
          .onlineImageAccess(true)
          .javaScriptProxy({
            object: this.nativeProxy,
            name: 'PnmNative',
            methodList: ['closeMeeting'],
            controller: this.webController
          })
          .onPageEnd((event) => {
            if (!this.hasCompletedInitialLoad) {
              this.hasCompletedInitialLoad = true;
              if (event && !this.explicitAllowList) {
                const norm = PlugNmeetOriginGuard.normalizeOrigin(event.url);
                if (norm.length > 0) {
                  this.allowedOrigins.add(norm);
                }
              }
            }
            void this.webController.runJavaScript(INJECT_MARKER_JS).catch(() => {});
          })
          .onLoadIntercept((event) => {
            // Never intercept subframes / iframes
            if (!event.data.isMainFrame()) {
              return false;
            }
            const reqUrl = event.data.getRequestUrl();
            if (reqUrl.length === 0) {
              return false;
            }
            // Only auto-trust server redirects during initial OA relay handoff
            if (!this.explicitAllowList && (event.data.isRedirect() || !this.hasCompletedInitialLoad)) {
              const norm = PlugNmeetOriginGuard.normalizeOrigin(reqUrl);
              if (norm.length > 0) {
                this.allowedOrigins.add(norm);
              }
            }
            if (PlugNmeetOriginGuard.isOriginAllowed(reqUrl, this.allowedOrigins)) {
              return false;
            }
            if (this.options.openExternalLinks !== false &&
              (reqUrl.startsWith('http://') || reqUrl.startsWith('https://'))) {
              this.openExternalBrowser(reqUrl);
              return true;
            }
            return false;
          })
          .onPermissionRequest((event) => {
            if (!event) {
              return;
            }
            const origin = event.request.getOrigin();
            if (!PlugNmeetOriginGuard.isOriginAllowed(origin, this.allowedOrigins)) {
              event.request.deny();
              return;
            }
            const resources = event.request.getAccessibleResource();
            const perms: Permissions[] = [];
            for (let i = 0; i < resources.length; i++) {
              if (resources[i] === ProtectedResourceType.VIDEO_CAPTURE) {
                perms.push('ohos.permission.CAMERA');
              } else if (resources[i] === ProtectedResourceType.AUDIO_CAPTURE) {
                perms.push('ohos.permission.MICROPHONE');
              }
            }
            if (perms.length === 0) {
              event.request.grant(resources);
              return;
            }
            void this.requestHardwarePermissions(perms).then((granted: boolean) => {
              if (granted) {
                event.request.grant(resources);
              } else {
                event.request.deny();
                this.callbacks.onMeetingError?.('未授予摄像头或麦克风权限', 'onPermissionRequest');
              }
            });
          })
          .onErrorReceive((event) => {
            if (event && event.request.isMainFrame()) {
              const code = event.error.getErrorCode();
              const info = event.error.getErrorInfo();
              this.callbacks.onMeetingError?.(`会议页面加载失败 (${code}): ${info}`, 'onErrorReceive');
            }
          })
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor('#14161A')
    .padding({ top: this.topSafeAreaVp, bottom: this.bottomSafeAreaVp })
  }
}
