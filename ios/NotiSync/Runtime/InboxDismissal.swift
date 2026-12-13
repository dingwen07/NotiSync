import Foundation

/// An Inbox keeps history for a reusable source key. Use the most recent source version,
/// even when an older post arrives later. A visible ongoing mirror also vetoes dismissal.
struct InboxDismissal {
    private var latest: Date?
    private var clearable: Bool?

    mutating func include(postTime: Date, isClearable: Bool?) {
        if let latest, postTime < latest { return }
        if latest != postTime { clearable = nil }
        latest = postTime
        if clearable != false, let isClearable { clearable = isClearable }
    }

    func canSync(mirrorFlags: [Bool?]) -> Bool {
        // Older visible mirrors defaulted to clearable. With no mirror and no recorded flag,
        // a local read is insufficient evidence to cancel an original on another device.
        guard clearable == true || !mirrorFlags.isEmpty else { return false }
        return clearable != false && !mirrorFlags.contains(false)
    }
}
