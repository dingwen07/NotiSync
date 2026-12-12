import Foundation

// swiftc ios/NotiSync/Runtime/InboxDismissal.swift ios/Tests/InboxDismissalTests.swift -o /tmp/inbox-dismissal
@main
struct InboxDismissalTests {
    static func main() {
        var source = InboxDismissal()
        let first = Date(timeIntervalSince1970: 1)
        let second = Date(timeIntervalSince1970: 2)
        source.include(postTime: first, isClearable: nil)
        precondition(!source.canSync(mirrorFlags: []))
        precondition(source.canSync(mirrorFlags: [nil]))
        precondition(!source.canSync(mirrorFlags: [false]))
        source.include(postTime: second, isClearable: false)
        precondition(!source.canSync(mirrorFlags: []))
        source.include(postTime: first, isClearable: true)
        source.include(postTime: second, isClearable: true)
        precondition(!source.canSync(mirrorFlags: [true]))
        source.include(postTime: Date(timeIntervalSince1970: 3), isClearable: true)
        precondition(source.canSync(mirrorFlags: []))
        precondition(!source.canSync(mirrorFlags: [true, false]))
        print("Inbox dismissal rules passed")
    }
}
