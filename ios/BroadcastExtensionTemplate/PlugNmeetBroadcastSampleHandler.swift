// =============================================================================
// PlugNmeet iOS ReplayKit Broadcast Upload Extension Template
// =============================================================================
// 使用方法：
// 1. 在 OA iOS 工程 Xcode 中新建 Target -> Broadcast Upload Extension（例如命名 BroadcastExtension）。
// 2. 同时为主 App Target 与 BroadcastExtension Target 开启 Capabilities -> App Groups，
//    并勾选同一个 App Group（如 group.<你的主AppBundleID>）。
// 3. 在主 App 的 Info.plist 中配置：
//    - RTCScreenSharingExtension = <BroadcastExtension 的 Bundle ID>
//    - RTCAppGroupIdentifier     = group.<你的主AppBundleID>
//    同时必须在 BroadcastExtension 的 Info.plist 中也配置：
//    - RTCAppGroupIdentifier     = group.<你的主AppBundleID>
//    （若扩展 Bundle ID 非 .broadcast 后缀，扩展未配此项会导致投屏无画面）
// 4. 在 BroadcastExtension 的依赖中引入 LiveKit（与主 App 同版本），将本文件内容覆盖 SampleHandler.swift 即可。
// =============================================================================

import ReplayKit
#if canImport(LiveKit)
import LiveKit

@available(iOS 14.0, *)
class SampleHandler: LKSampleHandler {
    override var enableLogging: Bool {
        #if DEBUG
        return true
        #else
        return false
        #endif
    }
}
#endif
