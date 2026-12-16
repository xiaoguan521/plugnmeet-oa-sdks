import Foundation

/// Pure Foundation origin validator and JWT session key builder.
public enum PlugNmeetOriginGuard {

    /// Normalize a URL string into lowercase `scheme://host[:port]` (omitting default 80/443 ports).
    public static func normalizeOrigin(_ rawUrl: String?) -> String {
        guard let trimmed = rawUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return ""
        }
        if trimmed == "*" {
            return "*"
        }
        guard let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = comps.host?.lowercased(),
              !host.isEmpty else {
            return ""
        }
        if let port = comps.port {
            let isDefault = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            if !isDefault {
                return "\(scheme)://\(host):\(port)"
            }
        }
        return "\(scheme)://\(host)"
    }

    public static func isOriginAllowed(_ requestingUrl: String?, allowedOrigins: Set<String>) -> Bool {
        if allowedOrigins.isEmpty { return false }
        if allowedOrigins.contains("*") { return true }
        let origin = normalizeOrigin(requestingUrl)
        return !origin.isEmpty && allowedOrigins.contains(origin)
    }

    /// Build a stable deduplication key preferring JWT `(room_id, user_id/sub)`.
    public static func buildSessionKey(_ rawUrl: String?) -> String {
        guard let trimmed = rawUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
              !trimmed.isEmpty else {
            return ""
        }
        let origin = normalizeOrigin(trimmed)
        guard !origin.isEmpty, let comps = URLComponents(string: trimmed) else {
            return ""
        }
        let path = comps.path.isEmpty ? "/" : comps.path
        if let token = comps.queryItems?.first(where: { $0.name == "access_token" })?.value,
           !token.isEmpty {
            if let claims = decodeJwtPayload(token) {
                let roomId = (claims["room_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let rawUserId = (claims["user_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                let sub = (claims["sub"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                let userId = (rawUserId?.isEmpty == false ? rawUserId : sub) ?? ""
                if !roomId.isEmpty && !userId.isEmpty {
                    return "\(origin)\(path)#room=\(roomId)&user=\(userId)"
                }
            }
            return "\(origin)\(path)?access_token=\(token)"
        }
        let query = comps.percentEncodedQuery.map { "?\($0)" } ?? ""
        return "\(origin)\(path)\(query)"
    }

    public static func decodeJwtPayload(_ token: String) -> [String: Any]? {
        let parts = token.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, !parts[1].isEmpty else { return nil }
        var base64 = String(parts[1])
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let rem = base64.count % 4
        if rem != 0 {
            base64 += String(repeating: "=", count: 4 - rem)
        }
        guard let data = Data(base64Encoded: base64),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return json
    }

    /// Strip trailing slashes and accidental `/rtc` suffix before passing to LiveKit SDK.
    public static func normalizeLiveKitUrl(_ rawUrl: String) -> String {
        var cleaned = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        while cleaned.hasSuffix("/") {
            cleaned.removeLast()
        }
        if cleaned.lowercased().hasSuffix("/rtc") {
            cleaned.removeLast(4)
            while cleaned.hasSuffix("/") {
                cleaned.removeLast()
            }
        }
        return cleaned
    }

    /// Strip query string / tokens so URLs can be logged safely.
    public static func redactUrlForLog(_ rawUrl: String) -> String {
        if let idx = rawUrl.firstIndex(of: "?") {
            return String(rawUrl[..<idx])
        }
        return rawUrl
    }
}
