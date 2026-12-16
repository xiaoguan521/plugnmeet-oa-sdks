/**
 * Configuration options for PlugNmeetMeetingView on HarmonyOS NEXT (API 12+).
 */
export interface PlugNmeetOptions {
  /** Meeting display title (optional). */
  title?: string;
  /** Explicit allowed meeting origins, e.g. ['https://meet.example.com']. Auto-derived from joinUrl if omitted. */
  allowedOrigins?: string[];
  /** Trigger in-meeting Leave/End confirmation modal on back press (default: true). */
  enableLeaveConfirm?: boolean;
  /** Keep screen awake while the meeting component is mounted (default: true). */
  keepScreenOn?: boolean;
  /** Start HarmonyOS VoIP continuous background task while in meeting (default: true). */
  enableBackgroundKeepAlive?: boolean;
  /** Open external http(s) links in system browser instead of inside ArkWeb (default: true). */
  openExternalLinks?: boolean;
  /** Enable ArkWeb remote DevTools debugging (default: false). */
  debugWebView?: boolean;
  /** Automatically apply status bar & navigation indicator safe-area padding in full-screen immersive windows (default: true). */
  respectSafeArea?: boolean;
}

/**
 * Optional lifecycle callbacks for host HarmonyOS OA pages.
 */
export interface PlugNmeetCallbacks {
  onMeetingOpened?: (joinUrl: string) => void;
  onMeetingClosed?: (reason: string) => void;
  onMeetingError?: (message: string, context?: string) => void;
  onMeetingLog?: (tag: string, message: string) => void;
}
