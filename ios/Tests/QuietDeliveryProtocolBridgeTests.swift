import CryptoKit
import Foundation
import NotiSyncProtocol

// After :protocol:assembleNotiSyncProtocolReleaseXCFramework, compile for an arm64 simulator with
// ProtocolModels.swift, ProtocolCodec.swift, SshAgentProtocol.swift, HotspotProtocol.swift and
// HotspotProtocolBridge.swift, PendingInboxItem.swift from NotiSyncKit and Runtime/InboxDismissal.swift.
// Run the executable with `xcrun simctl spawn booted`.

// The SSH adapter shares the codec; this is its only dependency on the full crypto stack.
nonisolated enum NSHash {
    static func sha256(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
}

@main
struct QuietDeliveryProtocolBridgeTests {
    static func main() throws {
        let local = CapturedNotification(sourceClientId: "phone", sourceKey: "k", packageName: "p",
                                         appLabel: "App", postTime: 1)
        precondition(!local.quietDelivery)

        // Same minimal CBOR fixture as ProtocolCodecTest: required labels 0, 1, 2, 3 and 16.
        let legacyWire = Data([0xa5, 0x00, 0x65, 0x70, 0x68, 0x6f, 0x6e, 0x65,
                               0x01, 0x61, 0x6b, 0x02, 0x61, 0x70, 0x03, 0x63,
                               0x41, 0x70, 0x70, 0x10, 0x01])
        let legacy = try ProtocolCodec.decodeCapturedNotification(legacyWire)
        precondition(!legacy.quietDelivery && legacy.sourceClientId == "phone")

        // Six-entry map, adding label 63 with both boolean values through the real KMP bridge.
        for quiet in [false, true] {
            let wire = Data([0xa6]) + legacyWire.dropFirst() + Data([0x18, 0x3f, quiet ? 0xf5 : 0xf4])
            let decoded = try ProtocolCodec.decodeCapturedNotification(wire)
            precondition(decoded.quietDelivery == quiet)
            precondition(!decoded.silentUpdate && decoded.sourceKey == "k" && decoded.postTime == 1)
        }
        // ANCS uses CALL for missed calls and voicemail too. A quiet live answer has an explicit
        // ONGOING type even when it carries neither an ongoing flag nor a non-clearable flag.
        let ancsCall = Data([0x0e, 0x64]) + Data("CALL".utf8)
            + Data([0x18, 0x24, 0x68]) + Data("IOS_ANCS".utf8) + Data([0x18, 0x3f, 0xf5])
        let missed = try ProtocolCodec.decodeCapturedNotification(Data([0xa8]) + legacyWire.dropFirst() + ancsCall)
        let answer = try ProtocolCodec.decodeCapturedNotification(
            Data([0xa9]) + legacyWire.dropFirst() + ancsCall + Data([0x18, 0x2e, 0x67]) + Data("ONGOING".utf8))
        let protected = try ProtocolCodec.decodeCapturedNotification(
            Data([0xa6]) + legacyWire.dropFirst() + Data([0x15, 0xf4]))
        precondition(answer.quietDelivery && !answer.isOngoing && answer.isClearable == false)
        precondition(missed.isClearable == true && protected.isClearable == false)

        for original in [legacy, missed, answer, protected] {
            let item = PendingInboxItem(from: original, messageId: "id", identifier: "row", deliveryMode: "APNs")
            let encoded = try JSONEncoder().encode(item)
            let restored = try JSONDecoder().decode(PendingInboxItem.self, from: encoded).capturedNotification
            precondition(restored.isClearable == original.isClearable)
            var source = InboxDismissal()
            source.include(postTime: .distantPast, isClearable: restored.isClearable)
            precondition(source.canSync(mirrorFlags: []) == (original.isClearable == true))

            var old = try JSONSerialization.jsonObject(with: encoded) as! [String: Any]
            old.removeValue(forKey: "isClearable")
            let oldItem = try JSONDecoder().decode(PendingInboxItem.self, from: JSONSerialization.data(withJSONObject: old))
            precondition(oldItem.capturedNotification.isClearable == nil)
        }
        print("Quiet delivery, KMP dismissal policy and Inbox handoff passed")
    }
}
