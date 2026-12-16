#if canImport(UIKit)
import Foundation
import UIKit

/// Delegate protocol for native iOS host apps (Swift & Objective-C compatible).
@objc public protocol PlugNmeetMeetingDelegate: AnyObject {
    @objc optional func plugNmeetDidOpen(joinUrl: String)
    @objc optional func plugNmeetDidClose(reason: String)
    @objc optional func plugNmeetDidFail(message: String, context: String?)
    @objc optional func plugNmeetDidLog(tag: String, message: String)
}

/// Configuration options for presenting a PlugNmeet meeting view controller.
/// Exposed to Objective-C via `@objcMembers`.
@objcMembers
public final class PlugNmeetOptions: NSObject {
    /// Optional meeting title shown if host embeds in a navigation controller.
    public var title: String = "视频会议"
    /// Explicit allowed meeting origins (e.g. ["https://meet.example.com"]). Auto-derived from joinUrl if empty.
    public var allowedOrigins: [String] = []
    /// Prompt in-page Leave/End modal before dismissing (default: true).
    public var enableLeaveConfirm: Bool = true
    /// Prevent screen auto-lock while the meeting view controller is active (default: true).
    public var keepScreenOn: Bool = true
    /// Configure AVAudioSession (.playAndRecord + .videoChat) for background audio continuity (default: true).
    public var enableBackgroundAudio: Bool = true
    /// Open external http(s) links in Safari instead of inside the meeting WebView (default: true).
    public var openExternalLinks: Bool = true
    /// Prefer ReplayKit Broadcast Extension (`LKSampleHandler`) for full-system iOS screen sharing (default: true).
    /// Requires the OA Xcode project to configure a Broadcast Upload Extension target + App Group.
    public var useBroadcastScreenShare: Bool = true
    /// Capture system/app audio alongside ReplayKit screen sharing (default: false to avoid echoing meeting WebView audio).
    public var enableScreenShareAppAudio: Bool = false
    /// Optional preferred Broadcast Upload Extension bundle identifier (used if host triggers RPSystemBroadcastPickerView).
    public var broadcastExtensionBundleId: String?

    public override init() {
        super.init()
    }
}
#endif
