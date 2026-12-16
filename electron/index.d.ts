import type { BrowserWindow, BrowserWindowConstructorOptions, ProxyConfig, WebContents } from 'electron';

export interface AttachPlugNmeetOptions {
  /** Allowed meeting origins, e.g. ['https://meet.example.com']. Auto-populated from meetingUrl if omitted. */
  allowedOrigins?: string[];
  /** Optional initial meeting URL whose origin will automatically be allowed. */
  meetingUrl?: string;
  /** Allow showing the "Share computer audio" checkbox on Windows (default: true). Ignored on macOS/Linux. */
  allowAudioLoopback?: boolean;
  /** Intercept web page beforeunload and show a native leave-meeting confirmation dialog (default: true). */
  enableLeaveConfirm?: boolean;
  /** Open http(s) window.open links via shell.openExternal instead of blank Electron popups (default: true). */
  openExternalLinks?: boolean;
  /** Optional fallback handler for non-meeting origins' permission requests. */
  fallbackPermissionRequestHandler?: (
    webContents: WebContents,
    permission: string,
    callback: (permissionGranted: boolean) => void,
    details: unknown,
  ) => void;
  /** Optional fallback handler for non-meeting origins' permission checks. */
  fallbackPermissionCheckHandler?: (
    webContents: WebContents | null,
    permission: string,
    requestingOrigin: string,
    details: unknown,
  ) => boolean;
  /** Prevent display sleep while at least one meeting window is open (default: true). */
  preventDisplaySleep?: boolean;
  /** Prompt to reload when the meeting renderer process crashes unexpectedly (default: true). */
  enableCrashRecovery?: boolean;
  /** Optional proxy settings applied to the meeting session (e.g. { mode: 'direct' } to avoid Windows WPAD 10s stalls). */
  proxyConfig?: ProxyConfig;
  /** Optional callback invoked when the meeting window has been closed. */
  onClosed?: () => void;
  /** Optional error callback for diagnostics. */
  onError?: (err: unknown) => void;
}

export interface OpenPlugNmeetWindowOptions extends AttachPlugNmeetOptions {
  title?: string;
  /** Optional window icon path or NativeImage forwarded to BrowserWindow. */
  icon?: BrowserWindowConstructorOptions['icon'];
  width?: number;
  height?: number;
  minWidth?: number;
  minHeight?: number;
  parent?: BrowserWindow;
  /** Must be explicitly set to true to bind to `parent`; defaults to false so the meeting opens as an independent top-level window. */
  attachToParent?: boolean;
  /** Optional Electron session partition (e.g. 'persist:plugnmeet') to isolate meeting permissions from OA main window. */
  partition?: string;
  /** Reuse and focus an already open meeting window for the same (room_id, user_id) or token (default: true). */
  reuseExistingWindow?: boolean;
  /** Additional Electron BrowserWindow constructor options. */
  browserWindowOptions?: BrowserWindowConstructorOptions;
}

/**
 * Attach PlugNmeet Electron capabilities (screen/window picker, media permissions,
 * leave-meeting confirmation, external link handling) to an existing BrowserWindow.
 */
export function attachPlugNmeetToWindow(
  win: BrowserWindow,
  options?: AttachPlugNmeetOptions,
): BrowserWindow;

/**
 * Create a dedicated meeting BrowserWindow, attach all PlugNmeet Electron capabilities,
 * and navigate to the meeting join URL.
 */
export function openPlugNmeetWindow(
  joinUrl: string,
  options?: OpenPlugNmeetWindowOptions,
): BrowserWindow;

export interface WarmupPlugNmeetOptions {
  /** Session partition matching openPlugNmeetWindow (e.g. 'persist:plugnmeet'). */
  partition?: string;
  /** Optional proxy settings applied before warmup (e.g. { mode: 'direct' }). */
  proxyConfig?: ProxyConfig;
  /** Preload immutable JS/CSS bundles into Chromium disk cache via a hidden window (default: true). */
  preloadAssets?: boolean;
  /** Also call session.preconnect() ahead of time (default: false to avoid Chromium 108 socket pool contention). */
  preconnect?: boolean;
  /** Delay before starting warmup in milliseconds (default: 3000). */
  delayMs?: number;
  /** Settle wait after did-finish-load before destroying hidden window (default: 1500). */
  settleMs?: number;
  /** Hard timeout before destroying hidden window (default: 15000). */
  timeoutMs?: number;
}

/**
 * Silently preconnect and warm up the Chromium disk cache for the meeting origin
 * after OA client startup so the user's very first meeting opens instantly.
 */
export function warmupPlugNmeet(
  meetingOrigin: string,
  options?: WarmupPlugNmeetOptions,
): Promise<boolean>;

export function normalizeOrigin(rawUrl: string): string;
export function buildMeetingWindowKey(rawUrl: string): string;
export function isOriginAllowed(requestingUrl: string, allowedOrigins: Set<string>): boolean;
export function supportsLoopbackAudio(platform?: string): boolean;
