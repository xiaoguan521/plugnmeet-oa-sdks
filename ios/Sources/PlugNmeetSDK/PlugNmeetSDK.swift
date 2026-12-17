#if canImport(UIKit)
import Foundation
#if canImport(PlugNmeetCore)
import PlugNmeetCore
#endif
import UIKit

/// Main entry point for opening PlugNmeet Hybrid meetings in native iOS OA apps (Swift & Objective-C).
@objcMembers
public final class PlugNmeetSDK: NSObject {

    private static weak var activeController: PlugNmeetMeetingViewController?
    private static var activeSessionKey: String = ""

    /// Present the full-screen PlugNmeet meeting view controller from `presenter`.
    /// Deduplicates repeated opens for the same `(room_id, user_id)` session.
    @discardableResult
    public static func openMeeting(
        from presenter: UIViewController,
        joinUrl: String,
        options: PlugNmeetOptions = PlugNmeetOptions(),
        delegate: PlugNmeetMeetingDelegate? = nil
    ) -> PlugNmeetMeetingViewController? {
        guard !PlugNmeetOriginGuard.normalizeOrigin(joinUrl).isEmpty else {
            delegate?.plugNmeetDidFail?(message: "无效的会议地址", context: "openMeeting")
            return nil
        }

        let sessionKey = PlugNmeetOriginGuard.buildSessionKey(joinUrl)
        if !sessionKey.isEmpty,
           sessionKey == activeSessionKey,
           let existing = activeController,
           existing.viewIfLoaded?.window != nil {
            return existing
        }

        let vc = PlugNmeetMeetingViewController(joinUrl: joinUrl, options: options, delegate: delegate)
        activeController = vc
        activeSessionKey = sessionKey
        presenter.present(vc, animated: true)
        return vc
    }
}
#endif
